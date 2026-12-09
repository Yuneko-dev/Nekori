package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class NextChapterReadAheadTest {

    private fun mode(
        isPreview: Boolean = false,
        hasNextChapter: Boolean = true,
        isInfiniteScroll: Boolean = false,
        translateAhead: Boolean = false,
        loadAhead: Boolean = true,
        isNovelSource: Boolean = true,
    ) = nextChapterAhead(isPreview, hasNextChapter, isInfiniteScroll, translateAhead, loadAhead, isNovelSource)

    @Test
    fun `a novel chapter with a next one loads it ahead`() {
        mode() shouldBe NextChapterAhead.LOAD
    }

    @Test
    fun `nothing runs ahead in a preview, at the last chapter or under infinite scroll`() {
        mode(isPreview = true) shouldBe NextChapterAhead.NONE
        mode(hasNextChapter = false) shouldBe NextChapterAhead.NONE
        mode(isInfiniteScroll = true) shouldBe NextChapterAhead.NONE
        mode(isInfiniteScroll = true, translateAhead = true) shouldBe NextChapterAhead.NONE
    }

    @Test
    fun `translation ahead wins, since it loads the pages itself`() {
        mode(translateAhead = true) shouldBe NextChapterAhead.TRANSLATE
        mode(translateAhead = true, loadAhead = false) shouldBe NextChapterAhead.TRANSLATE
    }

    @Test
    fun `loading ahead needs the setting and a novel source`() {
        mode(loadAhead = false) shouldBe NextChapterAhead.NONE
        mode(isNovelSource = false) shouldBe NextChapterAhead.NONE
    }

    @Test
    fun `opening a chapter waits for its load in flight`() = runTest {
        val loads = InFlightChapterLoads()
        val release = CompletableDeferred<Unit>()
        var loaded = false
        var opened = false

        backgroundScope.launch {
            loads.run(5L) {
                release.await()
                loaded = true
            }
        }
        runCurrent()
        val opening = launch {
            loads.awaitIfLoading(5L)
            opened = true
        }
        runCurrent()
        opened shouldBe false

        release.complete(Unit)
        opening.join()
        loaded shouldBe true
        opened shouldBe true
    }

    @Test
    fun `with nothing in flight, or another chapter loading, it does not wait`() = runTest {
        val loads = InFlightChapterLoads()
        val never = CompletableDeferred<Unit>()
        backgroundScope.launch { loads.run(1L) { never.await() } }
        runCurrent()

        loads.awaitIfLoading(2L)
        loads.awaitIfLoading(3L)
    }

    @Test
    fun `a failed load is not rethrown to the chapter being opened`() = runTest {
        val loads = InFlightChapterLoads()
        val release = CompletableDeferred<Unit>()
        val runner = backgroundScope.launch {
            runCatching {
                loads.run(5L) {
                    release.await()
                    error("source failed")
                }
            }
        }
        runCurrent()
        val opening = launch { loads.awaitIfLoading(5L) }
        runCurrent()

        release.complete(Unit)
        opening.join()
        runner.join()
        opening.isCancelled shouldBe false
    }

    @Test
    fun `finished and failed loads are not kept`() = runTest {
        val loads = InFlightChapterLoads()
        loads.run(5L) {}
        runCatching { loads.run(6L) { error("source failed") } }

        loads.inFlightCount shouldBe 0
    }

    @Test
    fun `the chapter on screen must have its text or a finished load first`() {
        isPageSettled(Page.State.Queue, hasText = false) shouldBe false
        isPageSettled(Page.State.LoadPage, hasText = false) shouldBe false
        isPageSettled(Page.State.Queue, hasText = true) shouldBe true
        isPageSettled(Page.State.Ready, hasText = false) shouldBe true
        isPageSettled(Page.State.Error(Exception("source failed")), hasText = false) shouldBe true
    }
}
