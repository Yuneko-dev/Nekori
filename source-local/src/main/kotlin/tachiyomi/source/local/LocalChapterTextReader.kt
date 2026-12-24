package tachiyomi.source.local

import com.hippo.unifile.UniFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.source.local.io.Archive
import java.io.Closeable

/**
 * A single local text scan. Callers must join their workers before leaving `.use`.
 *
 * Only repeatedly used EPUB paths can retain a reader, and admission stops at
 * [MAX_CACHED_EPUB_READERS]. Other EPUBs open and close per read; readers are never evicted.
 * Only admitted shared readers request a ZIP entry index; temporary readers keep ordinary lookups.
 */
class LocalChapterTextReader internal constructor(
    chapterUrls: List<String>,
    private val resolveFile: (String) -> UniFile?,
    private val openEpub: (UniFile, Boolean) -> EpubReader,
    private val openArchive: (UniFile) -> ArchiveReader,
    private val chapterNotFound: () -> String,
) : Closeable {

    private val lock = Any()
    private val suppliedFilePaths = chapterUrls.map { it.substringBefore('#') }.toSet()
    private val sharedEpubPaths = chapterUrls.asSequence()
        .filter { '#' in it }
        .map { it.substringBefore('#') }
        .groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys
    private val resolvedFiles = mutableMapOf<String, UniFile?>()
    private val cachedEpubs = linkedMapOf<String, EpubReader>()
    private var activeReads = 0
    private var closeRequested = false
    private var cleanedUp = false

    suspend fun read(url: String): String {
        synchronized(lock) {
            check(!closeRequested) { "Chapter text reader is closed" }
            activeReads++
        }
        var failure: Throwable? = null
        try {
            return withIOContext { readChapter(url) }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            val readers = synchronized(lock) {
                activeReads--
                takeReadersToClose()
            }
            closeReaders(readers, failure)
        }
    }

    /** Rejects new reads after close is requested; in-flight reads keep their readers until they return. */
    override fun close() {
        val readers = synchronized(lock) {
            closeRequested = true
            takeReadersToClose()
        }
        closeReaders(readers, null)
    }

    private fun takeReadersToClose(): List<EpubReader> {
        if (!closeRequested || activeReads != 0 || cleanedUp) return emptyList()
        cleanedUp = true
        return cachedEpubs.values.toList().also {
            cachedEpubs.clear()
            resolvedFiles.clear()
        }
    }

    private fun closeReaders(readers: List<EpubReader>, primary: Throwable?) {
        var failure = primary
        readers.forEach { reader ->
            try {
                reader.close()
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) {
                    failure = error
                } else if (previous !== error) {
                    previous.addSuppressed(error)
                }
            }
        }
        if (primary == null) failure?.let { throw it }
    }

    private fun chapterFile(filePath: String): UniFile? {
        // Cache only the supplied raw paths, including misses. Unexpected reads cannot grow it.
        if (filePath !in suppliedFilePaths) return resolveFile(filePath)
        return synchronized(lock) {
            if (resolvedFiles.containsKey(filePath)) {
                resolvedFiles[filePath]
            } else {
                resolveFile(filePath).also { resolvedFiles[filePath] = it }
            }
        }
    }

    private suspend fun readChapter(url: String): String {
        val context = currentCoroutineContext()
        val urlParts = url.split("#", limit = 2)
        val filePath = urlParts[0]
        val chapterFragment = urlParts.getOrNull(1)
        val chapterFile = chapterFile(filePath) ?: throw Exception(chapterNotFound())

        return when {
            chapterFile.isDirectory -> {
                val textFiles = chapterFile.listFiles()
                    ?.filter { isTextFile(it) }
                    ?.sortedBy { it.name }
                    .orEmpty()
                if (textFiles.isEmpty()) throw Exception("No text files found in chapter directory")

                textFiles.joinToString("\n\n") { file ->
                    val text = file.openInputStream().bufferedReader().use {
                        it.readText().also { context.ensureActive() }
                    }
                    NovelAssetRewriter.rewrite(text, file.extension.orEmpty(), NovelAssetRewriter::relativeScheme)
                }
            }
            chapterFile.extension.equals("epub", true) -> {
                val cached = synchronized(lock) {
                    cachedEpubs[filePath] ?: if (
                        filePath in sharedEpubPaths && cachedEpubs.size < MAX_CACHED_EPUB_READERS
                    ) {
                        openEpub(chapterFile, true).also { cachedEpubs[filePath] = it }
                    } else {
                        null
                    }
                }
                if (cached != null) {
                    readEpub(cached, chapterFragment)
                } else {
                    openEpub(chapterFile, false).use {
                        // Cancellation during a blocking native read must be primary if close also fails.
                        readEpub(it, chapterFragment).also { context.ensureActive() }
                    }
                }
            }
            Archive.isSupported(chapterFile) -> {
                openArchive(chapterFile).use { reader ->
                    val textEntries = reader.useEntries { entries ->
                        entries.filter { it.isFile && isTextFileName(it.name) }
                            .sortedBy { it.name }
                            .toList()
                    }
                    textEntries.joinToString("\n\n") { entry ->
                        val text = reader.getInputStream(entry.name)?.bufferedReader()?.use {
                            it.readText().also { context.ensureActive() }
                        }.orEmpty()
                        val baseDir = entry.name.substringBeforeLast('/', "")
                        val ext = entry.name.substringAfterLast('.', "")
                        NovelAssetRewriter.rewrite(text, ext) { NovelAssetRewriter.archiveScheme(baseDir, it) }
                    }.also { context.ensureActive() }
                }
            }
            isTextFile(chapterFile) -> {
                val raw = chapterFile.openInputStream().bufferedReader().use {
                    it.readText().also { context.ensureActive() }
                }
                NovelAssetRewriter.rewrite(raw, chapterFile.extension.orEmpty(), NovelAssetRewriter::relativeScheme)
            }
            else -> throw Exception("Unsupported chapter format: ${chapterFile.extension}")
        }.also { context.ensureActive() }
    }

    private fun readEpub(epub: EpubReader, chapterFragment: String?): String = if (chapterFragment != null) {
        NovelAssetRewriter.rewriteEpubChapterLinks(epub.getChapterContent(chapterFragment), chapterFragment)
    } else {
        epub.getTextContent()
    }

    private fun isTextFile(file: UniFile): Boolean = file.extension?.lowercase() in TEXT_EXTENSIONS

    private fun isTextFileName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

    internal companion object {
        const val MAX_CACHED_EPUB_READERS = 2
        private val TEXT_EXTENSIONS = setOf("txt", "text", "md", "markdown", "html", "htm", "xhtml")
    }
}
