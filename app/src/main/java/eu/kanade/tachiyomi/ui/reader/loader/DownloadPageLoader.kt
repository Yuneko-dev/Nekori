package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.isHtmlContentFileName
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import mihon.core.archive.archiveReader
import mihon.core.archive.rewriteResolvedAssetRefs
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val source: Source,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val context: Context? = null,
) : PageLoader() {

    private val appContext: Context
        get() = checkNotNull(context) { "DownloadPageLoader requires a Context" }

    private var archivePageLoader: ArchivePageLoader? = null

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val dbChapter = chapter.chapter
        logcat { "DownloadPageLoader.getPages: chapter=${dbChapter.name}, url=${dbChapter.url}" }

        val chapterPath = findChapterPath()
        logcat {
            "DownloadPageLoader.getPages: chapterPath=$chapterPath, exists=${chapterPath?.exists()}, isFile=${chapterPath?.isFile}"
        }

        return if (chapterPath?.isFile == true) {
            logcat { "DownloadPageLoader.getPages: Loading from archive" }
            getPagesFromArchive(chapterPath)
        } else {
            logcat { "DownloadPageLoader.getPages: Loading from directory" }
            getPagesFromDirectory(chapterPath)
        }
    }

    override fun recycle() {
        super.recycle()
        archivePageLoader?.recycle()
    }

    private suspend fun getPagesFromArchive(file: UniFile): List<ReaderPage> {
        // One reader for both passes: useEntries only opens and closes an ArchiveInputStream over the
        // reader's existing mapping, so the loader can still take ownership and close it on recycle.
        // Until that handover the reader owns an mmap nothing else will release, so a truncated or
        // corrupt archive failing enumeration has to close it here.
        val reader = file.archiveReader(appContext)
        val entryNames = try {
            reader.useEntries { entries ->
                entries.filter { it.isFile }.map { it.name.substringAfterLast('/') }.toSet()
            }
        } catch (e: Throwable) {
            reader.close()
            throw e
        }
        val defaultContentType = ContentTypeCapabilities.resolveWorkContentType(source, manga.memo)
        val loader = ArchivePageLoader(reader, defaultContentType = defaultContentType).also { archivePageLoader = it }
        return loader.getPages().onEach { page ->
            page.text = page.text?.let { rewriteAssetRefs(it, entryNames::contains) }
        }
    }

    private suspend fun getPagesFromDirectory(chapterDir: UniFile?): List<ReaderPage> {
        logcat { "DownloadPageLoader.getPagesFromDirectory: Starting" }
        val files = chapterDir?.listFiles()?.toList().orEmpty()
        val names = files.mapNotNull { it.name }.toSet()
        val filesByUri = files.associateBy { it.uri }
        val policies = ChapterPolicySidecar.read(files)
        require(
            policies == null || policies.keys == files.filter { it.isFile && it.name.isHtmlContentFileName() }
                .mapNotNull { it.name }.toSet(),
        ) { "Offline chapter policy does not match directory pages" }
        val pages = downloadManager.buildPageList(source, manga, chapter.chapter, files)
        val defaultContentType = ContentTypeCapabilities.resolveWorkContentType(source, manga.memo)
        logcat { "DownloadPageLoader.getPagesFromDirectory: Got ${pages.size} pages from buildPageList" }

        return pages.map { page ->
            // SAF document IDs are opaque. Use the same display name for page selection and policy lookup.
            val file = filesByUri[page.uri]
            val name = file?.name
            ReaderPage(page.index, page.url, page.imageUrl) {
                appContext.contentResolver.openInputStream(page.uri ?: Uri.EMPTY)!!
            }.apply {
                if (file != null && name != null && name.isHtmlContentFileName()) {
                    val html = file.openInputStream().bufferedReader().use { it.readText() }
                    chapterContent = ChapterPolicySidecar.content(
                        name,
                        rewriteAssetRefs(html, names::contains),
                        policies,
                        defaultContentType,
                    )
                }
                status = Page.State.Ready
            }
        }
    }

    override suspend fun getPageDataStream(url: String): java.io.InputStream? {
        // 1. Try archive (for normal downloaded CBZ)
        archivePageLoader?.getPageDataStream(url)?.let { return it }

        // 2. Try directory (for normal downloaded directories)
        val dbChapter = chapter.chapter
        val chapterPath = findChapterPath()
        if (chapterPath?.isDirectory == true) {
            val file = chapterPath.findFile(url)
            if (file != null && file.exists()) {
                appContext.contentResolver.openInputStream(file.uri)?.let { return it }
            }
        }

        // 3. Fallback to source (critical for edited EPUB chapters where the custom `.cbz` only contains 001.html)
        return (source as? tachiyomi.source.local.LocalNovelSource)?.getChapterImage(dbChapter.toSChapter(), url)
    }

    internal fun findDownloadedFile(fileName: String): UniFile? =
        findChapterPath()
            ?.takeIf(UniFile::isDirectory)
            ?.findFile(fileName)
            ?.takeIf(UniFile::isFile)

    private fun findChapterPath(): UniFile? {
        val dbChapter = chapter.chapter
        return downloadProvider.findChapterDir(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            source,
        )
    }

    override suspend fun loadPage(page: ReaderPage) {
        archivePageLoader?.loadPage(page)
    }

    private fun rewriteAssetRefs(text: String, fileExists: (String) -> Boolean): String =
        rewriteResolvedAssetRefs(text, fileExists)
}
