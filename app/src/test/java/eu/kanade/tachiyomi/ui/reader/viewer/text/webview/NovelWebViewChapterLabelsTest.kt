package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.data.database.models.ChapterImpl
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.util.chapter.ChapterLabelTestContext
import eu.kanade.tachiyomi.util.chapter.chapterTitleOrNumber
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelWebViewChapterLabelsTest {

    @Test
    fun `quote context getter retains the raw blank chapter name`() {
        val chapter = ReaderChapter(
            ChapterImpl().apply {
                id = 7L
                name = " \t\r\n"
                url = "chapter//raw#path"
                chapter_number = 2.5f
            },
        )
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) }
        val viewer = mockk<NovelWebViewViewer>()
        NovelWebViewViewer::class.java.getDeclaredField("chapterQueue").apply { isAccessible = true }.set(viewer, queue)
        every { viewer getProperty "loadedChapters" } answers { callOriginal() }
        every { viewer getProperty "currentChapterIndex" } returns 0
        every { viewer.getCurrentChapterName() } answers { callOriginal() }

        assertEquals(" \t\r\n", viewer.getCurrentChapterName())
        assertEquals("chapter//raw#path", chapter.chapter.url)
    }

    @Test
    fun `live configure next command keeps an unnamed next chapter distinct from no next`() {
        ChapterLabelTestContext("vi").use { fixture ->
            val commands = mutableListOf<ReaderCommand>()
            // Bypass unrelated background/storage setup; run the real command-producing method.
            val styler = mockk<NovelWebViewStyler>()
            val executeCommand: (ReaderCommand) -> Unit = { commands.add(it) }
            for ((name, value) in mapOf("context" to fixture.context, "executeCommand" to executeCommand)) {
                NovelWebViewStyler::class.java.getDeclaredField(name).apply { isAccessible = true }.set(styler, value)
            }
            every { styler.injectNextChapterButton(any(), any()) } answers { callOriginal() }
            every { styler.injectNextChapterButton(any(), null) } answers { callOriginal() }
            val currentLabel = fixture.context.chapterTitleOrNumber("", 0.0)
            val nextLabel = fixture.context.chapterTitleOrNumber(" \n", 2.5)

            styler.injectNextChapterButton(currentLabel, nextLabel)

            val withNext = commands.single()
            assertEquals("ui.configureNextChapter", withNext.method)
            assertEquals(JsonPrimitive(true), withNext.payload["hasNext"])
            assertEquals(JsonPrimitive("Finished: Chương 0"), withNext.payload["finishedText"])
            assertEquals(JsonPrimitive("Next: Chương 2.5"), withNext.payload["nextText"])

            styler.injectNextChapterButton(currentLabel, null)

            val withoutNext = commands.last()
            assertEquals(JsonPrimitive(false), withoutNext.payload["hasNext"])
            assertEquals(JsonPrimitive("No next chapter"), withoutNext.payload["noNextText"])
        }
    }
}
