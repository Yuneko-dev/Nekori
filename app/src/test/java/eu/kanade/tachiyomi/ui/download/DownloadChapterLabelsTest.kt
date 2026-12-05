package eu.kanade.tachiyomi.ui.download

import eu.kanade.tachiyomi.data.download.downloadProgressChapterLabel
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.util.chapter.ChapterLabelTestContext
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DownloadChapterLabelsTest {

    @Test
    fun `queue current chapter uses fallback once without its ordinary name wrapper`() {
        ChapterLabelTestContext("vi").use { fixture ->
            assertEquals("Chương 2.5", fixture.context.downloadQueueChapterLabel(" \n", 2.5))
            assertEquals("Chương", fixture.context.downloadQueueChapterLabel("", Double.POSITIVE_INFINITY))
            assertEquals("Chương: Source title", fixture.context.downloadQueueChapterLabel("Source title", 2.5))
        }
    }

    @Test
    fun `notification prefix stripping cannot leave a blank chapter label`() {
        ChapterLabelTestContext().use { fixture ->
            val context = fixture.context
            assertEquals("Chapter 0", context.downloadProgressChapterLabel(" \t", 0.0, "Novel"))
            assertEquals("Chapter", context.downloadProgressChapterLabel("", Double.NaN, "Novel"))
            assertEquals("Novel", context.downloadProgressChapterLabel("Novel", 2.5, "Novel"))
            assertEquals("Chapter 5", context.downloadProgressChapterLabel("Novel [A] - Chapter 5", 5.0, "Novel [A]"))
        }
    }

    @Test
    fun `error rows and copied report format only presentation not the download identity`() {
        ChapterLabelTestContext("vi").use { fixture ->
            val blank = download(" \n", 2.5, "path//chapter#raw", "Failed\nDetails")
            val unknown = download("", -1.0, "/next/", null)
            val named = download(" Source title ", Double.NaN, "third", "Reason")
            val queued = download("Ignored", 4.0, "four", "Not an error").apply { status = Download.State.QUEUE }
            val item = NovelDownloadItem(1L, "Novel", "Source", listOf(blank, unknown, named, queued), 4)

            assertEquals(
                listOf("Chương 2.5" to "Failed", "Chương" to "Unknown error", " Source title " to "Reason"),
                item.errorDetails(fixture.context),
            )
            assertEquals(
                "Chương 2.5\nFailed\nDetails\n\nChương\nUnknown error\n\n Source title \nReason",
                item.fullErrorReport(fixture.context),
            )
            assertEquals(" \n", blank.chapterName)
            assertEquals("path//chapter#raw", blank.chapterUrl)
            assertEquals("", unknown.chapterName)
            assertEquals("/next/", unknown.chapterUrl)
        }
    }

    private fun download(name: String, number: Double, path: String, error: String?) = Download(
        source = mockk(),
        mangaId = 1L,
        mangaTitle = "Novel",
        chapterId = path.hashCode().toLong(),
        chapterName = name,
        chapterUrl = path,
        chapterScanlator = null,
        chapterDateUpload = 0,
        chapterNumber = number,
    ).apply {
        status = Download.State.ERROR
        this.error = error
    }
}
