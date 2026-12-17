package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.data.download.isHtmlContentFileName
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import mihon.core.archive.ArchiveReader
import tachiyomi.core.common.util.system.ImageUtil

/**
 * Loader used to load a chapter from an archive file.
 */
internal class ArchivePageLoader(
    private val reader: ArchiveReader,
    private val defaultContentType: String? = null,
) : PageLoader() {
    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> = reader.useEntries { entries ->
        val files = entries.filter { it.isFile }.toList()
        val sidecarCount = files.count { it.name == ChapterPolicySidecar.FILE_NAME }
        require(sidecarCount <= 1) { "Duplicate offline chapter policy" }
        val policies = if (sidecarCount == 1) {
            checkNotNull(reader.getInputStream(ChapterPolicySidecar.FILE_NAME)) { "Unreadable offline chapter policy" }
                .use { ChapterPolicySidecar.decode(it.bufferedReader().readText()) }
        } else {
            null
        }
        val htmlFiles = files.filter { it.name.isHtmlContentFileName() }
        require(policies == null || policies.keys == htmlFiles.map { it.name }.toSet()) {
            "Offline chapter policy does not match archive pages"
        }
        val contentFiles = htmlFiles.ifEmpty {
            files.filter { entry ->
                ImageUtil.isImage(entry.name) { reader.getInputStream(entry.name)!! }
            }
        }
        contentFiles
            .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
            .mapIndexed { i, entry ->
                val isHtml = entry.name.isHtmlContentFileName()
                val textContent = if (isHtml) {
                    reader.getInputStream(entry.name)?.use { it.bufferedReader().readText() }
                } else {
                    null
                }

                ReaderPage(i).apply {
                    if (textContent != null) {
                        chapterContent = ChapterPolicySidecar.content(
                            entry.name,
                            textContent,
                            policies,
                            defaultContentType,
                        )
                    }
                    stream = { reader.getInputStream(entry.name)!! }
                    status = Page.State.Ready
                }
            }
            .toList()
    }

    override suspend fun getPageDataStream(url: String): java.io.InputStream? {
        return reader.getInputStream(url)?.use { it.readBytes() }?.let { java.io.ByteArrayInputStream(it) }
    }

    override suspend fun loadPage(page: ReaderPage) {
        check(!isRecycled)
    }

    override fun recycle() {
        super.recycle()
        reader.close()
    }
}
