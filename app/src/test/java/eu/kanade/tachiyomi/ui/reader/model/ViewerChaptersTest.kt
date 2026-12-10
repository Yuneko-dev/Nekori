package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.data.database.models.ChapterImpl
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ViewerChaptersTest {
    @Test
    fun `moving forward retains shared chapters until the new window is released`() {
        val first = loadedChapter()
        val second = loadedChapter()
        val third = loadedChapter()
        val oldWindow = ViewerChapters(currChapter = second, prevChapter = first, nextChapter = third)
        val newWindow = ViewerChapters(currChapter = third, prevChapter = second, nextChapter = null)

        oldWindow.ref()
        newWindow.ref()
        oldWindow.unref()

        first.state shouldBe ReaderChapter.State.Wait
        second.state shouldBe ReaderChapter.State.Loaded(emptyList())
        third.state shouldBe ReaderChapter.State.Loaded(emptyList())

        newWindow.unref()

        second.state shouldBe ReaderChapter.State.Wait
        third.state shouldBe ReaderChapter.State.Wait
    }

    private fun loadedChapter() = ReaderChapter(ChapterImpl()).apply {
        state = ReaderChapter.State.Loaded(emptyList())
    }
}
