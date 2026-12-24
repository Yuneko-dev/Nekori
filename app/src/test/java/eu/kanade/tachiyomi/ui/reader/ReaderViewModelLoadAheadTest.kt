package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** The next chapter can be loaded ahead and opened at the same time, but the source is asked once. */
class ReaderViewModelLoadAheadTest {

    @Test
    fun `opening a chapter that is being loaded ahead waits for that load`() = test { ahead, open ->
        val loading = ahead()
        until { calls.get() == 1 }
        val secondPreparation = ahead()
        val opening = open()
        letOthersRun()
        secondPreparation.isCompleted shouldBe false
        opening.isCompleted shouldBe false

        answer.complete(Unit)
        finish(loading, secondPreparation, opening)
        calls.get() shouldBe 1
        openedText() shouldBe "two"
    }

    @Test
    fun `both starting at once ask the source once`() = test { ahead, open ->
        answer.complete(Unit)
        for (startBoth in listOf({ listOf(ahead(), open()) }, { listOf(open(), ahead()) })) {
            // Both have looked at the chapter and found it not loaded before either may load it.
            next.pageLoadMutex.lock()
            val jobs = startBoth()
            letOthersRun()
            calls.get() shouldBe 0
            next.pageLoadMutex.unlock()
            finish(*jobs.toTypedArray())
            calls.getAndSet(0) shouldBe 1
            openedText() shouldBe "two"
            reset()
        }
    }

    @Test
    fun `a chapter whose load ahead failed is loaded again when it is opened`() = test { ahead, open ->
        failing = true
        answer.complete(Unit)
        finish(ahead())
        failing = false
        finish(open())
        calls.get() shouldBe 2
        openedText() shouldBe "two"
    }

    private class Scene(private val scope: TestScope, private val fixture: ReaderViewModelTestFixture) {
        val answer = CompletableDeferred<Unit>()
        val calls = AtomicInteger()

        @Volatile var failing = false
        var next = ReaderChapter(fixture.domainChapter.copy(id = 2, name = "Two", url = "/two"))
            private set

        init {
            coEvery { fixture.source.getPageList(any()) } coAnswers {
                calls.incrementAndGet()
                answer.await()
                check(!failing) { "source failed" }
                listOf(Page(0, "/two").apply { text = "two" })
            }
            fixture.installChapter(next = next)
            scope.runCurrent()
        }

        fun reset() {
            next = ReaderChapter(next.chapter)
            fixture.installChapter(next = next)
        }

        fun ahead(): Job = scope.launch { fixture.model.prepareNextChapterForInfiniteScroll(fixture.chapter) }

        fun open(): Job = scope.launch {
            val request = fixture.model.beginChapterNavigation(ReaderNavigationSource.USER)!!
            fixture.model.loadNextChapter(request)
            fixture.model.finishChapterNavigation(request)
        }

        fun openedText(): String? = fixture.model.state.value.viewerChapters!!.currChapter
            .also { it.chapter.id shouldBe 2L }.pages?.single()?.text

        suspend fun finish(vararg jobs: Job) = until { jobs.all { it.isCompleted } }

        suspend fun letOthersRun() = repeat(20) { turn() }

        /** Loading runs on real threads and committing on the test's, so both get their turn. */
        suspend fun until(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000
            while (!condition()) {
                check(System.nanoTime() < deadline) { "Not reached within 10 s" }
                turn()
            }
        }

        private suspend fun turn() {
            scope.runCurrent()
            withContext(Dispatchers.Default) { Thread.sleep(2) }
        }
    }

    private fun test(block: suspend Scene.(ahead: () -> Job, open: () -> Job) -> Unit) = runTest {
        ReaderViewModelTestFixture(testScheduler).use { fixture ->
            val scene = Scene(this, fixture)
            scene.block(scene::ahead, scene::open)
        }
    }
}
