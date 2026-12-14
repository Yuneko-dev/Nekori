package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.ui.reader.ChapterEditTarget
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RegexReplacementsProcessor
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsController
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsHandoffOutcome
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsHandoffState
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsSleepTimer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.service.TranslationPreferences

class NovelWebViewTtsSessionTest {

    @Test
    fun `page and short chapter requests still append during TTS playback`() {
        for (playing in listOf(false, true)) {
            val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
            viewer.setField("activity", mockk<ReaderActivity>(relaxed = true))
            val controller = mockk<TtsController>(relaxed = true) {
                every { isTtsAutoPlay } returns playing
            }
            viewer.setField("ttsController", controller)
            every { viewer.isInfiniteScrollEnabled() } returns true
            viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id })
            viewer.setField("docState", readyDocState())
            every { viewer["startNextChapterAppend"]() } returns Unit
            every { viewer["loadNextChapterFromPage"]() } answers { callOriginal() }
            every { viewer["markCurrentChapterShort"]() } answers { callOriginal() }

            for (method in listOf("loadNextChapterFromPage", "markCurrentChapterShort")) {
                NovelWebViewViewer::class.java.getDeclaredMethod(method)
                    .apply { isAccessible = true }.invoke(viewer)
            }

            verify(exactly = 2) { viewer["startNextChapterAppend"]() }
        }
    }

    @Test
    fun `TTS read ahead translates before handoff only when translation preload is enabled`() = runTest {
        for (translateAhead in listOf(true, false)) {
            val activity = mockk<ReaderActivity>(relaxed = true)
            val viewModel = mockk<ReaderViewModel>(relaxed = true)
            every { activity.viewModel } returns viewModel
            every { activity.isTranslationEnabled() } returns true
            val preferences = mockk<ReaderPreferences> {
                every { novelAutoLoadNextChapterAt.get() } returns 0
            }
            val translations = mockk<TranslationPreferences> {
                every { autoTranslateNextChapter().get() } returns translateAhead
            }
            val controller = mockk<TtsController>(relaxed = true) {
                every { isTtsAutoPlay } returns true
                every { ttsChunks } returns listOf("Chapter ten")
            }
            val anchor = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
            val next = ReaderChapter(mockk<Chapter> { every { id } returns 11L })
            val page = ReaderPage(0, text = "<p>Chapter eleven</p>").apply { chapter = next }
            next.state = ReaderChapter.State.Loaded(listOf(page))
            next.pageLoader = object : PageLoader() {
                override var isLocal = true
                override suspend fun getPages() = listOf(page)
            }
            coEvery { viewModel.prepareNextChapterForInfiniteScroll(anchor) } returns next

            val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
            every { viewer.activity } returns activity
            every { viewer["preFetchNextChapterForTts"]() } answers { callOriginal() }
            every { viewer.isInfiniteScrollEnabled() } returns true
            every { viewer getProperty "preferences" } returns preferences
            every { viewer getProperty "translationPreferences" } returns translations
            coEvery { viewer["awaitPageText"](any<ReaderPage>(), any<PageLoader>(), any<Long>()) } returns true
            coEvery { viewer["prepareTtsChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
            val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(anchor) }
            val handoff = TtsHandoffState<Pair<ReaderChapter, ReaderPage>>(backgroundScope)
            viewer.setField("activity", activity)
            viewer.setField("ttsController", controller)
            viewer.setField("chapterQueue", queue)
            viewer.setField("handoffState", handoff)
            val ready = NovelWebViewViewer::class.java.declaredClasses.single { it.simpleName == "DocState" }
                .enumConstants!!.single { it.toString() == "READY" }
            viewer.setField("docState", ready)

            val prefetch = NovelWebViewViewer::class.java.getDeclaredMethod("preFetchNextChapterForTts")
                .apply { isAccessible = true }
            repeat(3) { prefetch.invoke(viewer) }

            val prepared = handoff.take(10)
            coVerify(exactly = 1) { viewModel.prepareNextChapterForInfiniteScroll(anchor) }
            coVerify(exactly = 1) { viewer["awaitPageText"](page, next.pageLoader!!, 30_000L) }
            coVerify(exactly = if (translateAhead) 1 else 0) { viewModel.translateChapterAhead(next, 11L) }
            assertEquals(next to page, prepared)
            assertEquals(anchor, queue.current(), "Preparing the next chapter must not select it")
            assertEquals(1, queue.size, "Preparation must not append the next chapter")
        }
    }

    @Test
    fun `optional translation failure keeps the prepared page and does not retry after cooldown`() = runTest {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val viewModel = mockk<ReaderViewModel>(relaxed = true)
        every { activity.viewModel } returns viewModel
        every { activity.isTranslationEnabled() } returns true
        val preferences = mockk<ReaderPreferences> {
            every { novelAutoLoadNextChapterAt.get() } returns 0
        }
        val translations = mockk<TranslationPreferences> {
            every { autoTranslateNextChapter().get() } returns true
        }
        val controller = mockk<TtsController>(relaxed = true) {
            every { isTtsAutoPlay } returns true
            every { ttsChunks } returns listOf("Chapter ten")
            every { ttsPlaybackChapterIndex } returns 0
            every { ttsCurrentChunkIndex } returns 0
        }
        val anchor = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val next = ReaderChapter(mockk<Chapter> { every { id } returns 11L })
        val page = ReaderPage(0, text = "<p>Chapter eleven</p>").apply { chapter = next }
        next.state = ReaderChapter.State.Loaded(listOf(page))
        next.pageLoader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = listOf(page)
        }
        coEvery { viewModel.prepareNextChapterForInfiniteScroll(anchor) } returns next
        coEvery { viewModel.translateChapterAhead(next, 11L) } throws IllegalStateException("No usable output")

        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.activity } returns activity
        every { viewer["preFetchNextChapterForTts"]() } answers { callOriginal() }
        every { viewer.isInfiniteScrollEnabled() } returns true
        every { viewer getProperty "preferences" } returns preferences
        every { viewer getProperty "translationPreferences" } returns translations
        coEvery { viewer["awaitPageText"](any<ReaderPage>(), any<PageLoader>(), any<Long>()) } returns true
        coEvery { viewer["prepareTtsChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(anchor) }
        val handoff = TtsHandoffState<Pair<ReaderChapter, ReaderPage>>(
            scope = backgroundScope,
            retryCooldownMs = 100,
            nowMs = { testScheduler.currentTime },
        )
        viewer.setField("activity", activity)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", queue)
        viewer.setField("handoffState", handoff)
        viewer.setField("docState", readyDocState())

        val prefetch = NovelWebViewViewer::class.java.getDeclaredMethod("preFetchNextChapterForTts")
            .apply { isAccessible = true }
        prefetch.invoke(viewer)
        runCurrent()
        advanceTimeBy(500)
        repeat(3) {
            prefetch.invoke(viewer)
            runCurrent()
            advanceTimeBy(100)
        }

        assertEquals(next to page, handoff.take(10))
        coVerify(exactly = 1) { viewModel.prepareNextChapterForInfiniteScroll(anchor) }
        coVerify(exactly = 1) { viewModel.translateChapterAhead(next, 11L) }
        assertEquals(anchor, queue.current(), "Preparing the next chapter must not select it")
        assertEquals(1, queue.size, "Preparation must not append the next chapter")
    }

    @Test
    fun `null next chapter retries only when a paged page remains`() = runTest {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val viewModel = mockk<ReaderViewModel>(relaxed = true)
        every { activity.viewModel } returns viewModel
        val preferences = mockk<ReaderPreferences> {
            every { novelAutoLoadNextChapterAt.get() } returns 0
        }
        val controller = mockk<TtsController>(relaxed = true) {
            every { isTtsAutoPlay } returns true
            every { ttsChunks } returns listOf("Chapter ten")
            every { ttsPlaybackChapterIndex } returns 0
            every { ttsCurrentChunkIndex } returns 0
        }
        val anchor = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        coEvery { viewModel.prepareNextChapterForInfiniteScroll(anchor) } returns null
        var hasNextPagedPage = true
        coEvery { viewModel.hasNextPagedPage(anchor) } coAnswers { hasNextPagedPage }

        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.activity } returns activity
        every { viewer["preFetchNextChapterForTts"]() } answers { callOriginal() }
        every { viewer.isInfiniteScrollEnabled() } returns true
        every { viewer getProperty "preferences" } returns preferences
        coEvery { viewer["prepareTtsChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(anchor) }
        val handoff = TtsHandoffState<Pair<ReaderChapter, ReaderPage>>(
            scope = backgroundScope,
            retryCooldownMs = 100,
            nowMs = { testScheduler.currentTime },
        )
        viewer.setField("activity", activity)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", queue)
        viewer.setField("handoffState", handoff)
        val ready = NovelWebViewViewer::class.java.declaredClasses.single { it.simpleName == "DocState" }
            .enumConstants!!.single { it.toString() == "READY" }
        viewer.setField("docState", ready)

        val prefetch = NovelWebViewViewer::class.java.getDeclaredMethod("preFetchNextChapterForTts")
            .apply { isAccessible = true }
        prefetch.invoke(viewer)
        runCurrent()
        advanceTimeBy(100)

        hasNextPagedPage = false
        prefetch.invoke(viewer)
        runCurrent()
        advanceTimeBy(100)
        prefetch.invoke(viewer)
        runCurrent()

        coVerify(exactly = 2) { viewModel.prepareNextChapterForInfiniteScroll(anchor) }
        coVerify(exactly = 2) { viewModel.hasNextPagedPage(anchor) }
        assertNull(handoff.take(10))
    }

    @Test
    fun `translation reload restores the displayed chapter queue without requesting a loading screen`() = runTest {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val displayed = mockk<ReaderChapter>(relaxed = true)
        val page = ReaderPage(0, text = "<p>Chapter ten</p>").apply { chapter = displayed }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.reloadWithTranslation() } answers { callOriginal() }
        every { viewer.stopTts() } returns Unit
        every { viewer["displayContent"](displayed, page, false) } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("ttsController", mockk<TtsController>(relaxed = true))
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id })
        viewer.setField("handoffState", TtsHandoffState<Any>(backgroundScope))
        viewer.setField("scope", backgroundScope)
        viewer.setField("currentPage", page)
        viewer.setField("currentChapters", mockk<ViewerChapters>(relaxed = true))

        viewer.reloadWithTranslation()

        verify(exactly = 1) { viewer.stopTts() }
        verify(exactly = 1) { viewer["displayContent"](displayed, page, false) }
    }

    @Test
    fun `chapter handoff remains active after the speech queue stops`() {
        val controller = mockk<TtsController>(relaxed = true)
        val viewer = spyk(mockk<NovelWebViewViewer>(), recordPrivateCalls = true)
        every { viewer.isTtsActive() } answers { callOriginal() }
        every { viewer["currentTtsState"]() } answers { callOriginal() }
        viewer.setField("ttsController", controller)

        assertFalse(viewer.isTtsActive())
        viewer.setField("pendingTtsAutoStartOnLoad", true)
        assertTrue(viewer.isTtsActive(), "Keep the media service alive while the next document loads")
        viewer.setField("pendingTtsAutoStartOnLoad", false)
        viewer.setField("resumeTtsAfterRestore", true)
        assertTrue(viewer.isTtsActive(), "Keep the media service alive across a media-policy reload")
        viewer.setField("resumeTtsAfterRestore", false)
        every { controller.isTtsAutoPlay } returns true
        assertTrue(viewer.isTtsActive())
        every { controller.isTtsAutoPlay } returns false
        assertFalse(viewer.isTtsActive())
        every { controller.isPaused() } returns true
        assertTrue(viewer.isTtsActive())
    }

    @Test
    fun `terminal load failure clears pending TTS session without changing real-load state`() = runTest {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val controller = mockk<TtsController>(relaxed = true)
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer["currentTtsState"]() } answers { callOriginal() }
        every { viewer["dispatchTtsState"]() } answers { callOriginal() }
        every { viewer["abortPendingTtsOnLoadFailure"](any<Boolean>()) } answers { callOriginal() }
        every { viewer["patchReaderState"](any<kotlinx.serialization.json.JsonObject>(), any<String>()) } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("ttsController", controller)
        viewer.setField("ttsSleepTimer", TtsSleepTimer { 0L })
        viewer.setField("handoffState", TtsHandoffState<Any>(backgroundScope))
        viewer.setField("pendingTtsAutoStartOnLoad", true)
        viewer.setField("resumeTtsAfterRestore", true)
        viewer.setField("pendingTtsParagraphIndex", 4)
        viewer.setField("_ttsPlaybackState", MutableStateFlow(NovelWebViewViewer.TtsPlaybackState.PLAYING))
        val docState = NovelWebViewViewer::class.java.getDeclaredField("docState").apply { isAccessible = true }
        val loadingReal = docState.type.enumConstants!!.single { it.toString() == "LOADING_REAL" }
        docState.set(viewer, loadingReal)

        NovelWebViewViewer::class.java.getDeclaredMethod(
            "abortPendingTtsOnLoadFailure",
            Boolean::class.javaPrimitiveType,
        )
            .apply { isAccessible = true }
            .invoke(viewer, false)

        assertFalse(viewer.getField<Boolean>("pendingTtsAutoStartOnLoad"))
        assertFalse(viewer.getField<Boolean>("resumeTtsAfterRestore"))
        assertNull(viewer.getField<Int?>("pendingTtsParagraphIndex"))
        assertEquals(loadingReal, docState.get(viewer), "Stopping pending TTS must not cancel reader setup")
        assertEquals(
            NovelWebViewViewer.TtsPlaybackState.STOPPED,
            viewer.getField<MutableStateFlow<NovelWebViewViewer.TtsPlaybackState>>("_ttsPlaybackState").value,
        )
        verify(exactly = 1) { controller.stop() }
        verify(exactly = 1) { activity.onNovelTtsStateChanged() }
    }

    @Test
    fun `missing chapter loader is surfaced as a terminal load error`() = runTest {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val loadError = slot<Throwable>()
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.setChapters(any()) } answers { callOriginal() }
        every { viewer.isInfiniteScrollEnabled() } returns false
        every { viewer["showLoadingIndicator"](any<String>()) } returns Unit
        every { viewer["displayError"](capture(loadError)) } returns Unit

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val page = ReaderPage(0).apply { this.chapter = chapter }
        chapter.state = ReaderChapter.State.Loaded(listOf(page))
        val chapters = ViewerChapters(chapter, null, null)
        viewer.setField("activity", activity)
        viewer.setField("scope", backgroundScope)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id })
        viewer.setField("handoffState", TtsHandoffState<Any>(backgroundScope))
        viewer.setField("ttsController", mockk<TtsController>(relaxed = true))
        viewer.setField("readerBridge", mockk<NovelReaderBridge>(relaxed = true))

        // This spy wraps a mock, so constructor-initialized fields must be supplied explicitly.
        viewer.setField("editTargets", mutableMapOf<Long, ChapterEditTarget>())

        viewer.setChapters(chapters)
        runCurrent()

        verify(exactly = 1) { viewer["displayError"](any<Throwable>()) }
        assertTrue(loadError.captured is IllegalStateException)
        assertEquals("No page loader available", loadError.captured.message)
    }

    @Test
    fun `replacement skip toast is deduplicated by reason for the viewer`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.isDestroyed } returns false
        every { viewer["onReplacementRuleSkipped"](any<RegexReplacementsProcessor.SkipReason>()) } answers {
            callOriginal()
        }
        viewer.setField("activity", activity)
        viewer.setField("reportedReplacementSkips", mutableSetOf<RegexReplacementsProcessor.SkipReason>())

        val skipped = NovelWebViewViewer::class.java
            .getDeclaredMethod("onReplacementRuleSkipped", RegexReplacementsProcessor.SkipReason::class.java)
            .apply { isAccessible = true }
        repeat(2) { skipped.invoke(viewer, RegexReplacementsProcessor.SkipReason.TIMED_OUT) }

        verify(exactly = 1) { activity.runOnUiThread(any()) }
    }

    @Test
    fun `viewer playback events immediately update notification and UI state`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val controller = mockk<TtsController>(relaxed = true)
        val viewer = spyk(mockk<NovelWebViewViewer>(), recordPrivateCalls = true)
        val state = MutableStateFlow(NovelWebViewViewer.TtsPlaybackState.STOPPED)
        every { viewer["currentTtsState"]() } answers { callOriginal() }
        every { viewer["dispatchTtsState"]() } answers { callOriginal() }
        every { viewer.cancelTtsSleepTimer() } answers { callOriginal() }
        every { viewer["patchReaderState"](any<kotlinx.serialization.json.JsonObject>(), any<String>()) } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("ttsController", controller)
        viewer.setField("_ttsPlaybackState", state)
        val sleepTimer = TtsSleepTimer { 0L }
        viewer.setField("ttsSleepTimer", sleepTimer)

        every { controller.isStarting() } returns true
        val dispatch = NovelWebViewViewer::class.java.getDeclaredMethod("dispatchTtsState")
            .apply { isAccessible = true }
        dispatch.invoke(viewer)
        assertEquals(NovelWebViewViewer.TtsPlaybackState.PLAYING, state.value)
        verify(exactly = 1) { activity.onNovelTtsStateChanged() }

        sleepTimer.start(TtsSleepTimer.Request.Chapters(2), speaking = true)
        every { controller.isStarting() } returns false
        dispatch.invoke(viewer)
        assertEquals(NovelWebViewViewer.TtsPlaybackState.STOPPED, state.value)
        verify(exactly = 2) { activity.onNovelTtsStateChanged() }
        assertEquals(TtsSleepTimer.State.Off, sleepTimer.state.value, "Stopping TTS ends its sleep timer")
    }

    private fun NovelWebViewViewer.setField(name: String, value: Any) {
        NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun readyDocState(): Any = NovelWebViewViewer::class.java.declaredClasses
        .single { it.simpleName == "DocState" }
        .enumConstants!!.single { it.toString() == "READY" }

    private inline fun <reified T> NovelWebViewViewer.getField(name: String): T =
        NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
}
