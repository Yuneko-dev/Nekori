@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader

import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.discord.SensitiveContentPolicy
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.mockk.coVerify
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReaderPageProgressTest {

    @Test
    fun `selecting the single text page does not overwrite saved novel scroll percentage`() = runTest {
        for (savedProgress in listOf(60, 73, 96)) {
            ReaderViewModelTestFixture(
                testScheduler,
                initialPosition = if (savedProgress == 96) 0.96f else null,
            ).use { fixture ->
                val (model, page) = singleTextPage(fixture, savedProgress)

                selectAndAwaitIo(fixture, model, page)

                assertEquals(savedProgress, fixture.chapter.chapter.lastPageRead)
                assertFalse(fixture.chapter.chapter.read)
                assertEquals(0, fixture.chapter.requestedPage)
                assertEquals(1, model.state.value.currentPage)
                coVerify(exactly = 0) { fixture.updateChapter.await(any()) }
                verify(exactly = 1) { model["maybeTriggerSyncOnChapterOpen"]() }
                verify(exactly = 0) { model["maybeTriggerSyncOnChapterRead"]() }
                if (savedProgress == 96) assertTrue(model.isSearchJumpGuarded(1))
            }
        }
    }

    @Test
    fun `error checkpoint and private page selection keep bookkeeping without saving or syncing`() = runTest {
        for (mode in listOf("error", "checkpoint", "incognito")) {
            ReaderViewModelTestFixture(testScheduler).use { fixture ->
                val (model, page) = singleTextPage(fixture, 73)
                if (mode == "error") page.status = Page.State.Error(IllegalStateException("test load failure"))
                if (mode == "checkpoint") fixture.chapter.isCheckpoint = true

                selectAndAwaitIo(fixture, model, page, blocked = mode == "incognito")

                assertEquals(73, fixture.chapter.chapter.lastPageRead)
                assertFalse(fixture.chapter.chapter.read)
                assertEquals(0, fixture.chapter.requestedPage)
                assertEquals(1, model.state.value.currentPage)
                coVerify(exactly = 0) { fixture.updateChapter.await(any()) }
                verify(exactly = 0) { model["maybeTriggerSyncOnChapterOpen"]() }
            }
        }
    }

    private fun TestScope.singleTextPage(
        fixture: ReaderViewModelTestFixture,
        progress: Int,
    ): Pair<ReaderViewModel, ReaderPage> {
        fixture.chapter.chapter = fixture.chapter.chapter.copy(lastPageRead = progress)
        val page = ReaderPage(0).also { it.chapter = fixture.chapter }
        fixture.chapter.state = ReaderChapter.State.Loaded(listOf(page))
        fixture.installChapter()
        runCurrent() // Initialize the SavedState collector before the selection under test.
        fixture.chapter.requestedPage = 17 // Positive evidence that selection bookkeeping actually ran.
        val spy = spyk(fixture.model, recordPrivateCalls = true)
        every { spy["maybeTriggerSyncOnChapterOpen"]() } returns Unit
        every { spy["maybeTriggerSyncOnChapterRead"]() } returns Unit
        // Keep a guard-removal mutation on the assertion path, not an unrelated tracker/DI failure.
        every { spy["updateTrackChapterRead"](any<ReaderChapter>()) } returns Unit
        every { spy["deleteChapterIfNeeded"](any<ReaderChapter>()) } returns Unit
        return spy to page
    }

    private suspend fun TestScope.selectAndAwaitIo(
        fixture: ReaderViewModelTestFixture,
        model: ReaderViewModel,
        page: ReaderPage,
        blocked: Boolean = false,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val scopeJob = checkNotNull(model.viewModelScope.coroutineContext[Job])
        val initialJobs = scopeJob.children.toSet()
        every {
            fixture.policy.isBlocked(SensitiveContentPolicy.Action.READING_PROGRESS, any())
        } answers {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "Selection gate was not released" }
            blocked
        }
        try {
            model.onPageSelected(page)
            fixture.awaitIo(entered) // The actual IO helper has started and is held at its policy check.
            val selection = scopeJob.children.single { it !in initialJobs }
            val completed = CompletableDeferred<Throwable?>()
            selection.invokeOnCompletion { completed.complete(it) }
            release.countDown()

            // IO is outside the test scheduler. Pump Main continuations, but require this exact
            // real-IO job's positive completion before asserting that nothing was persisted.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!completed.isCompleted) {
                check(System.nanoTime() < deadline) { "Page selection did not complete" }
                runCurrent()
                withContext(Dispatchers.Default) { Thread.yield() }
            }
            assertNull(fixture.awaitIo(completed))
            assertTrue(selection.isCompleted)
        } finally {
            release.countDown()
        }
    }
}
