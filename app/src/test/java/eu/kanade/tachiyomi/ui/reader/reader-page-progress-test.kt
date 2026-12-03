@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReaderPageProgressTest {

    @Test
    fun `selecting the single text page does not overwrite saved novel scroll percentage`() = runTest {
        ReaderViewModelTestFixture(testScheduler).use { fixture ->
            fixture.chapter.chapter.last_page_read = 73
            val page = ReaderPage(0).apply { chapter = fixture.chapter }
            fixture.chapter.state = ReaderChapter.State.Loaded(listOf(page))
            fixture.installChapter()
            val model = spyk(fixture.model, recordPrivateCalls = true)
            every { model["maybeTriggerSyncOnChapterOpen"]() } returns Unit

            model.onPageSelected(page)
            runCurrent()

            assertEquals(73, fixture.chapter.chapter.last_page_read)
            io.mockk.coVerify(exactly = 0) { fixture.updateChapter.await(any()) }
        }
    }
}
