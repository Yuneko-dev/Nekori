package eu.kanade.tachiyomi.ui.browse.source.check

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.Source
import tachiyomi.source.local.LocalNovelSource

class SourceCheckRunnerTest {

    private fun novel(title: String) = SManga.create().also {
        it.title = title
        it.url = "/$title"
    }
    private fun chapter(n: Int) = SChapter.create().also {
        it.name = "Chapter $n"
        it.url = "/c$n"
    }

    private fun probe(
        page: suspend () -> List<SManga> = { listOf(novel("A"), novel("B")) },
        chapters: suspend (SManga) -> List<SChapter> = { listOf(chapter(1), chapter(2), chapter(3)) },
    ) = object : SourceProbe {
        override suspend fun firstPage() = page()
        override suspend fun chapters(manga: SManga) = chapters(manga)
    }

    @Test
    fun `a working source reports its counts`() = runTest {
        val status = SourceCheckRunner(clock = { currentTime }).check(probe())
        status shouldBe SourceCheckStatus.Ok(novels = 2, chapters = 3, millis = 0)
    }

    @Test
    fun `an empty first page and an empty chapter list are problems`() = runTest {
        val runner = SourceCheckRunner(clock = { currentTime })
        runner.check(probe(page = { emptyList() })).shouldBeInstanceOf<SourceCheckStatus.NoNovels>()
        runner.check(probe(chapters = { emptyList() })) shouldBe SourceCheckStatus.NoChapters("A", 0)
    }

    @Test
    fun `an error reports the first line of its message`() = runTest {
        val status = SourceCheckRunner(clock = { currentTime })
            .check(probe(chapters = { error("\nCloudflare is blocking requests.\nat line 3") }))
        status shouldBe SourceCheckStatus.Failed("Cloudflare is blocking requests.", 0)
    }

    @Test
    fun `each step has its own time limit`() = runTest {
        val runner = SourceCheckRunner(stepTimeoutMs = 1_000, clock = { currentTime })
        runner.check(probe(page = { awaitCancellation() })) shouldBe
            SourceCheckStatus.TimedOut(SourceCheckStatus.Step.FIRST_PAGE, 1_000)
        // 900 ms for the list and 900 ms for chapters: both within their own limit.
        runner.check(
            probe(page = {
                delay(900)
                listOf(novel("A"))
            }, chapters = {
                delay(900)
                listOf(chapter(1))
            }),
        ) shouldBe SourceCheckStatus.Ok(1, 1, 1_800)
        runner.check(probe(chapters = { awaitCancellation() })) shouldBe
            SourceCheckStatus.TimedOut(SourceCheckStatus.Step.CHAPTERS, 1_000)
    }

    @Test
    fun `no more than the allowed number run at once`() = runTest {
        var running = 0
        var most = 0
        val slow = probe(page = {
            running++
            most = maxOf(most, running)
            delay(100)
            running--
            listOf(novel("A"))
        })
        SourceCheckRunner(concurrency = 3, clock = { currentTime })
            .runAll((1..7).map { it to slow }) { _, _ -> }
        most shouldBe 3
    }

    @Test
    fun `every source goes through checking to a result`() = runTest {
        val seen = mutableListOf<Pair<Int, String>>()
        SourceCheckRunner(concurrency = 1, clock = { currentTime })
            .runAll(listOf(1 to probe(), 2 to probe(page = { emptyList() }))) { key, status ->
                seen += key to status::class.simpleName!!
            }
        seen shouldContainExactly listOf(1 to "Checking", 1 to "Ok", 2 to "Checking", 2 to "NoNovels")
    }

    @Test
    fun `stopping the run cancels the checks in flight`() = runTest {
        val started = CompletableDeferred<Unit>()
        var finished = false
        val run = launch {
            SourceCheckRunner(clock = { currentTime }).runAll(
                listOf(
                    1 to probe(page = {
                        started.complete(Unit)
                        awaitCancellation()
                    }),
                ),
            ) { _, status -> if (status !is SourceCheckStatus.Checking) finished = true }
        }
        runCurrent()
        started.isCompleted shouldBe true
        run.cancel()
        advanceUntilIdle()
        finished shouldBe false
        run.isCancelled shouldBe true
    }

    @Test
    fun `each listed source is checked once and the local source not at all`() {
        fun source(id: Long, usedLast: Boolean = false) =
            Source(id = id, lang = "en", name = "S$id", supportsLatest = false, isStub = false, isUsedLast = usedLast)
        val listed = listOf(
            source(7, usedLast = true),
            source(LocalNovelSource.ID),
            source(3),
            source(7),
            source(5),
        )
        sourcesToCheck(listed).map { it.id } shouldContainExactly listOf(7L, 3L, 5L)
    }

    @Test
    fun `problems are listed first once the run has ended`() {
        val ok = SourceCheckStatus.Ok(1, 1, 0)
        val bad = SourceCheckStatus.NoNovels(0)
        val items = listOf("a" to ok, "b" to bad, "c" to ok, "d" to bad)
        SourceCheckRunner.orderForDisplay(items, finished = false) { it.second }.map { it.first } shouldContainExactly
            listOf("a", "b", "c", "d")
        SourceCheckRunner.orderForDisplay(items, finished = true) { it.second }.map { it.first } shouldContainExactly
            listOf("b", "d", "a", "c")
    }
}
