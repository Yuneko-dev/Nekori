package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import logcat.LogPriority
import mihon.core.archive.ArchiveReader
import mihon.core.archive.HtmlAssetRewriter
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import mihon.core.archive.archiveReader
import mihon.core.archive.novelImageUrl
import mihon.core.archive.rewriteResolvedAssetRefs
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalNovelSource
import java.io.Closeable
import java.io.InputStream

/**
 * Shared utility for reading text content (HTML / TXT) from downloaded chapters.
 *
 * Both [eu.kanade.tachiyomi.data.translation.TranslationService] and
 * [eu.kanade.tachiyomi.data.epub.EpubExportJob] previously had their own
 * copy of this logic.  This class is the single source of truth.
 *
 * It supports:
 * - Plain directories containing `.html` / `.txt` files
 * - CBZ archives (read via libarchive's [ArchiveReader])
 * - Fallback CBZ lookup in the manga directory when the chapter directory
 *   itself is not found
 */
@Inject
class ChapterContentReader(
    private val context: Context,
    private val downloadProvider: DownloadProvider,
) {

    /**
     * Content and assets needed to write one downloaded chapter into an EPUB.
     *
     * The content has already had resolvable relative assets rewritten to the
     * reader image scheme, so [images] is only populated when the content can
     * reference it.
     */
    data class ExportContent(
        val content: String,
        val images: Map<String, ByteArray>,
        val policy: ChapterContentPolicy = ChapterContentPolicy(),
    )

    // ── Public API ──────────────────────────────────────────────────

    /**
     * Opens one text scan. Keep `.use` outside the structured worker scope so
     * every read has completed before cleanup. A missing downloaded ID stays unreadable.
     */
    fun openChapterTextReader(manga: Manga, chapters: List<Chapter>, source: Source): ChapterTextReader {
        if (source is LocalNovelSource) {
            val local = source.openChapterTextReader(chapters.map { it.url })
            return ChapterTextReader(readChapter = { local.read(it.url) }, onClose = local::close)
        }
        val files = findChapterFiles(manga, chapters, source)
        return ChapterTextReader(readChapter = { chapter -> files[chapter.id]?.let(::readDownloadedContent) })
    }

    class ChapterTextReader internal constructor(
        private val readChapter: suspend (Chapter) -> String?,
        private val onClose: () -> Unit = {},
    ) : Closeable {

        private val lock = Any()
        private var activeReads = 0
        private var closeRequested = false
        private var cleanedUp = false

        suspend fun read(chapter: Chapter): String? {
            synchronized(lock) {
                check(!closeRequested) { "Chapter text reader is closed" }
                activeReads++
            }
            var failure: Throwable? = null
            try {
                return withIOContext { readChapter(chapter) }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                val close = synchronized(lock) {
                    activeReads--
                    takeClose()
                }
                if (close) closePreserving(failure)
            }
        }

        override fun close() {
            val close = synchronized(lock) {
                closeRequested = true
                takeClose()
            }
            if (close) closePreserving(null)
        }

        private fun takeClose(): Boolean {
            if (!closeRequested || activeReads != 0 || cleanedUp) return false
            cleanedUp = true
            return true
        }

        private fun closePreserving(primary: Throwable?) {
            try {
                onClose()
            } catch (error: Throwable) {
                if (primary == null) throw error
                if (primary !== error) primary.addSuppressed(error)
            }
        }
    }

    fun findChapterFiles(
        manga: Manga,
        chapters: List<Chapter>,
        source: eu.kanade.tachiyomi.source.Source,
    ): Map<Long, UniFile> =
        try {
            downloadProvider.findChapterDirs(chapters, manga, source).second
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to list downloaded chapters" }
            emptyMap()
        }

    /**
     * Read the text content for [chapter] from its downloaded files.
     *
     * @return the concatenated content, or `null` if nothing was found.
     */
    fun readDownloadedContent(
        manga: Manga,
        chapter: Chapter,
        source: eu.kanade.tachiyomi.source.Source,
    ): String? {
        return try {
            readFromChapterDir(manga, chapter, source)
                ?: readFromMangaDirCbz(manga, chapter, source)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read downloaded chapter: ${chapter.name}" }
            null
        }
    }

    /**
     * Non-executing typed text read for persistent translation admission. A recognized invalid sidecar
     * throws rather than silently downgrading to legacy HTML or discarding no-cache policy.
     */
    fun readDownloadedChapterContent(manga: Manga, chapter: Chapter, source: Source): ChapterContent? {
        val defaultContentType = ContentTypeCapabilities.resolveWorkContentType(source, manga.memo)
        val file = downloadProvider.findChapterDir(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            source,
        ) ?: findMangaDirCbz(manga, chapter, source) ?: return null
        val result = if (file.isFile && file.name.isArchiveFile()) {
            val descriptor = context.contentResolver.openFileDescriptor(file.uri, "r") ?: return null
            descriptor.use {
                ArchiveReader(it).use { archive ->
                    readExportContentFromArchive(
                        archive,
                        includeImages = false,
                        forExport = false,
                        defaultContentType = defaultContentType,
                    )
                }
            }
        } else {
            readExportContentFromDirectory(
                file,
                includeImages = false,
                forExport = false,
                defaultContentType = defaultContentType,
            )
        } ?: return null
        return result.policy.withHtml(result.content)
    }

    /** Only for a queued download found on disk after a restart, never for a library-wide scan. */
    internal fun requireReadableDownload(file: UniFile) {
        if (file.isFile) {
            file.archiveReader(context).use { archive ->
                val names = mutableListOf<String>()
                archive.forEachEntry { entry, input ->
                    if (entry.isFile && readableEntry(entry.name, input)) names += entry.name
                }
                val html = readExportContentFromArchive(archive, includeImages = false, forExport = false)?.content
                requireReadablePages(html, names) { name -> archive.getInputStream(name) }
            }
        } else {
            val files = checkNotNull(file.listFiles()).filter { child ->
                child.isFile && child.openInputStream().use { readableEntry(checkNotNull(child.name), it) }
            }
            val byName = files.associateBy { checkNotNull(it.name) }
            val html = readTypedContentFromFiles(files, byName::containsKey)?.html
            requireReadablePages(html, byName.keys) { name -> byName.getValue(name).openInputStream() }
        }
    }

    private fun readableEntry(name: String, input: InputStream): Boolean {
        if (input.read() != -1) return true
        check(!name.lowercase().isContentFile() && name != ChapterPolicySidecar.FILE_NAME) {
            "Empty downloaded chapter page or policy"
        }
        return false
    }

    private fun requireReadablePages(html: String?, names: Collection<String>, open: (String) -> InputStream?) {
        if (html == null) {
            // Legacy image-only downloads have no HTML or sidecar. A broken typed chapter cannot use this path.
            check(
                ChapterPolicySidecar.FILE_NAME !in names && names.none { it.lowercase().isContentFile() } &&
                    names.any { name ->
                        name.isImageFile() || open(name)?.use { ImageUtil.findImageType(it) } != null
                    },
            ) { "Unreadable downloaded chapter" }
        } else if (NOVEL_IMAGE_SCHEME in html) {
            val assets = names.mapTo(hashSetOf(), ::novelImageUrl)
            check(
                HtmlAssetRewriter.extractImageUrls(html).none {
                    it.startsWith(NOVEL_IMAGE_SCHEME) && it !in assets
                },
            ) {
                "Missing embedded chapter image"
            }
        }
    }

    /** Read a location from [DownloadProvider.findChapterDirs] without repeating SAF lookups. */
    fun readDownloadedContent(resolvedFile: UniFile): String? = try {
        if (resolvedFile.name.isArchiveFile() && resolvedFile.isFile) {
            readContentFromCbz(resolvedFile)
        } else {
            readContentFromDirectory(resolvedFile)
        }
    } catch (e: Exception) {
        logcat(LogPriority.ERROR, e) { "Failed to read downloaded chapter: ${resolvedFile.name}" }
        null
    }

    /**
     * Reads export content from a chapter location resolved by
     * [DownloadProvider.findChapterDirs]. Directories are listed once and CBZ
     * archives are enumerated once, avoiding the separate content/image scans
     * used by the legacy APIs.
     */
    fun readExportContent(resolvedFile: UniFile, defaultContentType: String? = null): ExportContent? {
        return try {
            if (resolvedFile.isFile && resolvedFile.name.isArchiveFile()) {
                readExportContentFromArchive(resolvedFile, defaultContentType = defaultContentType)
            } else {
                readExportContentFromDirectory(resolvedFile, defaultContentType = defaultContentType)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read export content from ${resolvedFile.name}" }
            null
        }
    }

    // ── Internals ───────────────────────────────────────────────────

    private fun readFromChapterDir(
        manga: Manga,
        chapter: Chapter,
        source: eu.kanade.tachiyomi.source.Source,
    ): String? {
        val chapterDirOrCbz = downloadProvider.findChapterDir(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            source,
        ) ?: return null

        return readDownloadedContent(chapterDirOrCbz)
    }

    /**
     * When `findChapterDir` returns null, fall back to scanning the manga directory
     * for a CBZ whose base name matches the chapter.
     */
    private fun findMangaDirCbz(
        manga: Manga,
        chapter: Chapter,
        source: eu.kanade.tachiyomi.source.Source,
    ): UniFile? {
        val mangaDir = downloadProvider.findMangaDir(manga.title, source) ?: return null
        val cbzFiles = mangaDir.listFiles()?.filter {
            it.isFile && it.name.isArchiveFile()
        } ?: return null

        val validNames = downloadProvider.getChapterBaseNames(
            chapter.name,
            chapter.scanlator,
            chapter.url,
        )

        return cbzFiles.find { cbz ->
            val base = cbz.name?.substringBeforeLast(".") ?: ""
            validNames.any { it == base }
        }
    }

    private fun readFromMangaDirCbz(
        manga: Manga,
        chapter: Chapter,
        source: eu.kanade.tachiyomi.source.Source,
    ): String? {
        val matchingCbz = findMangaDirCbz(manga, chapter, source) ?: return null
        return readContentFromCbz(matchingCbz)
    }

    // ── Image reading ───────────────────────────────────────────────

    private fun readExportContentFromDirectory(
        dir: UniFile,
        includeImages: Boolean = true,
        forExport: Boolean = true,
        defaultContentType: String? = null,
    ): ExportContent? {
        val allFiles = dir.listFiles()?.toList() ?: return null
        val fileNames = allFiles.mapNotNull { it.name }.toSet()
        val content = readTypedContentFromFiles(allFiles, fileNames::contains, defaultContentType) ?: return null
        if (forExport) content.requireDownloadable()
        val images = if (includeImages && content.html.contains(NOVEL_IMAGE_SCHEME)) {
            readImagesFromFiles(allFiles)
        } else {
            emptyMap()
        }
        return ExportContent(content.html, images, content.policy)
    }

    private fun readExportContentFromArchive(
        cbzFile: UniFile,
        defaultContentType: String? = null,
    ): ExportContent? {
        val descriptor = context.contentResolver.openFileDescriptor(cbzFile.uri, "r") ?: return null
        return descriptor.use {
            ArchiveReader(it).use { reader ->
                readExportContentFromArchive(reader, defaultContentType = defaultContentType)
            }
        }
    }

    internal fun readExportContentFromArchive(
        reader: ArchiveReader,
        includeImages: Boolean = true,
        forExport: Boolean = true,
        defaultContentType: String? = null,
    ): ExportContent? {
        val contentEntries = mutableListOf<Pair<String, String>>()
        val images = linkedMapOf<String, ByteArray>()
        val entryBaseNames = mutableSetOf<String>()
        var policyText: String? = null

        reader.forEachEntry { entry, input ->
            if (!entry.isFile) return@forEachEntry

            val baseName = entry.name.substringAfterLast('/')
            entryBaseNames += baseName
            if (entry.name == ChapterPolicySidecar.FILE_NAME) {
                require(policyText == null) { "Duplicate offline chapter policy" }
                policyText = input.bufferedReader().readText()
                return@forEachEntry
            }
            try {
                when {
                    entry.name.lowercase().isContentFile() -> {
                        contentEntries += entry.name to input.bufferedReader().readText()
                    }
                    includeImages && baseName.isImageFile() -> images[baseName] = input.readBytes()
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to read archive entry ${entry.name}" }
            }
        }

        val policies = policyText?.let(ChapterPolicySidecar::decode)
        require(policies == null || policies.keys == contentEntries.map { it.first }.toSet()) {
            "Offline chapter policy does not match archive pages"
        }
        val chapters = contentEntries
            .sortedBy { it.first }
            .map { (file, html) -> ChapterPolicySidecar.content(file, html, policies, defaultContentType) }
        val content = combineTextContent(chapters) ?: return null
        if (forExport) content.requireDownloadable()
        val html = rewriteResolvedAssetRefs(content.html, entryBaseNames::contains)

        return ExportContent(
            content = html,
            images = images.takeIf { html.contains(NOVEL_IMAGE_SCHEME) }.orEmpty(),
            policy = content.policy,
        )
    }

    companion object {
        private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif")
    }

    // ── File-type readers ───────────────────────────────────────────

    /**
     * Read `.html` / `.txt` files from a plain directory, sorted by name.
     */
    private fun readContentFromDirectory(dir: UniFile): String? {
        val allFiles = dir.listFiles() ?: return null
        val fileNames = allFiles.mapNotNull { it.name }.toSet()
        return readTypedContentFromFiles(allFiles.asList(), fileNames::contains)?.html
    }

    /**
     * Read `.html` / `.htm` / `.xhtml` / `.txt` entries from a CBZ archive.
     *
     * Uses libarchive's [ArchiveReader] for compatibility with archives
     * created by the download system's ZipWriter.
     */
    private fun readContentFromCbz(cbzFile: UniFile): String? {
        val uri = cbzFile.uri
        logcat(LogPriority.DEBUG) { "CBZ: reading from $uri" }
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            pfd.use { descriptor ->
                ArchiveReader(descriptor).use { reader ->
                    readExportContentFromArchive(reader, includeImages = false, forExport = false)?.content
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "CBZ: failed to read archive $uri" }
            null
        }
    }

    private fun readTypedContentFromFiles(
        allFiles: List<UniFile>,
        fileExists: (String) -> Boolean,
        defaultContentType: String? = null,
    ): ChapterContent? {
        val htmlFiles = allFiles.filter {
            it.isFile && it.name?.lowercase()?.let { name ->
                name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".xhtml")
            } == true
        }.sortedBy { it.name }
        val txtFiles = allFiles.filter { it.isFile && it.name?.endsWith(".txt", true) == true }.sortedBy { it.name }
        val files = htmlFiles.ifEmpty { txtFiles }
        val policies = ChapterPolicySidecar.read(allFiles)
        require(policies == null || policies.keys == files.mapNotNull { it.name }.toSet()) {
            "Offline chapter policy does not match directory pages"
        }
        if (files.isEmpty()) return null

        val content = files.map { file ->
            val html = context.contentResolver.openInputStream(file.uri)?.use {
                it.bufferedReader().readText()
            }.orEmpty()
            ChapterPolicySidecar.content(requireNotNull(file.name), html, policies, defaultContentType)
        }
        return combineTextContent(content)?.let { it.copy(html = rewriteResolvedAssetRefs(it.html, fileExists)) }
    }

    /** Multiple pages are combined for text tools only, never as an executable reader document. */
    private fun combineTextContent(pages: List<ChapterContent>): ChapterContent? {
        if (pages.isEmpty()) return null
        val html = pages.joinToString("\n\n") { it.html }.takeIf(String::isNotBlank) ?: return null
        val checkpoint = pages.firstOrNull { it.isCheckpoint }
        return pages.first().copy(
            html = html,
            state = if (checkpoint == null) "ready" else "checkpoint",
            type = pages.map { it.type }.distinct().singleOrNull() ?: "mixed",
            noCache = pages.any { it.noCache },
            noPrefetch = pages.any { it.noPrefetch },
            checkpointMessage = checkpoint?.checkpointMessage,
            origin = pages.map { it.origin }.distinct().singleOrNull(),
            injectDocumentStartJavaScript = pages.singleOrNull()?.injectDocumentStartJavaScript,
        )
    }

    private fun readImagesFromFiles(allFiles: List<UniFile>): Map<String, ByteArray> {
        return allFiles.asSequence()
            .filter { it.isFile && it.name.isImageFile() }
            .mapNotNull { file ->
                val name = file.name ?: return@mapNotNull null
                context.contentResolver.openInputStream(file.uri)?.use { name to it.readBytes() }
            }
            .toMap()
    }

    private fun String?.isArchiveFile(): Boolean =
        this != null && chapterArchiveSuffixes.any { endsWith(it, ignoreCase = true) }

    private fun String?.isImageFile(): Boolean =
        this?.lowercase()?.let { name -> IMAGE_EXTENSIONS.any(name::endsWith) } == true

    private fun String.isContentFile(): Boolean =
        endsWith(".html") || endsWith(".htm") || endsWith(".xhtml") || endsWith(".txt")
}
