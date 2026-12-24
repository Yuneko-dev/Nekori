package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import com.hippo.unifile.UniFile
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
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsImageAnnouncement
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsSleepTimer
import eu.kanade.tachiyomi.util.system.toast
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.novel.TDMR
import java.util.concurrent.ConcurrentHashMap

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
            coEvery { viewer["tryPrepareNextChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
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
        coEvery { viewer["tryPrepareNextChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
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
        coEvery { viewer["tryPrepareNextChapter"](any<ReaderChapter>()) } coAnswers { callOriginal() }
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
    fun `a timer started during handoff waits and focus loss disarms the pending start`() = runTest {
        val controller = mockk<TtsController>(relaxed = true)
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        val timer = TtsSleepTimer { testScheduler.currentTime }
        viewer.setField("scope", backgroundScope)
        viewer.setField("ttsController", controller)
        viewer.setField("ttsSleepTimer", timer)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id })
        viewer.setField("handoffState", TtsHandoffState<Any>(backgroundScope))
        viewer.setField("pendingTtsAutoStartOnLoad", true)
        every { viewer["currentTtsState"]() } answers { callOriginal() }
        every { viewer.startTtsSleepTimer(any()) } answers { callOriginal() }
        every { viewer.pauseTts() } answers { callOriginal() }
        every { viewer.stopTts() } answers { callOriginal() }
        every { viewer["dispatchTtsState"]() } returns Unit
        viewer.startTtsSleepTimer(TtsSleepTimer.Request.Time(1_000L))
        advanceTimeBy(2_000L)
        assertEquals(TtsSleepTimer.State.Time(1_000L, running = false), timer.state.value)
        every { controller.isSpeaking() } returns true
        viewer.pauseTts()
        assertFalse(viewer.getField<Boolean>("pendingTtsAutoStartOnLoad"))
        verify(exactly = 0) { controller.pause() }
        verify { controller.stop() }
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
        viewer.setField("nextChapterPreload", TtsHandoffState<Any>(backgroundScope))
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

    @Test
    fun `image errorReason request returns recorded reason or JsonNull`() {
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        val errors = ConcurrentHashMap(mapOf("https://img.nekori.reader/c1/a.png" to "Not in the chapter's files"))
        viewer.setField("imageErrors", errors)

        val method = NovelWebViewViewer::class.java.getDeclaredMethod(
            "handleReaderRequest",
            String::class.java,
            JsonObject::class.java,
            Function1::class.java,
        ).apply { isAccessible = true }

        var hit: JsonElement? = null
        method.invoke(
            viewer,
            "image.errorReason",
            buildJsonObject { put("url", "https://img.nekori.reader/c1/a.png") },
            { result: JsonElement? -> hit = result },
        )
        assertEquals(JsonPrimitive("Not in the chapter's files"), hit)

        var miss: JsonElement? = null
        method.invoke(
            viewer,
            "image.errorReason",
            buildJsonObject { put("url", "https://img.nekori.reader/c1/missing.png") },
            { result: JsonElement? -> miss = result },
        )
        assertEquals(JsonNull, miss)
    }

    @Test
    fun `clipboard copy event uses image toast when kind is image`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val clipboard = mockk<android.content.ClipboardManager>(relaxed = true)
        every { activity.getSystemService(android.content.ClipboardManager::class.java) } returns clipboard
        every { activity.runOnUiThread(any()) } answers { firstArg<Runnable>().run() }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        viewer.setField("activity", activity)
        every { viewer["handleReaderEvent"](any<String>(), any<JsonObject>()) } answers { callOriginal() }

        val handleEvent = NovelWebViewViewer::class.java.getDeclaredMethod(
            "handleReaderEvent",
            String::class.java,
            JsonObject::class.java,
        ).apply { isAccessible = true }

        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt") {
            mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt") {
                mockkStatic(android.content.ClipData::class) {
                    every { android.content.ClipData.newPlainText(any(), any()) } returns mockk(relaxed = true)
                    every { activity.stringResource(TDMR.strings.novel_image_link_copied) } returns "Image link copied"
                    every { activity.stringResource(TDMR.strings.novel_error_copied) } returns "Copied"
                    every { activity.toast(any<String>(), any()) } returns mockk(relaxed = true)

                    handleEvent.invoke(
                        viewer,
                        "clipboard.copy",
                        buildJsonObject {
                            put("text", "https://example.org/a.png")
                            put("kind", "image")
                        },
                    )
                    handleEvent.invoke(
                        viewer,
                        "clipboard.copy",
                        buildJsonObject { put("text", "stack trace") },
                    )

                    verify(exactly = 1) { activity.toast("Image link copied", any()) }
                    verify(exactly = 1) { activity.toast("Copied", any()) }
                }
            }
        }
    }

    @Test
    fun `paused image mode change queries tts hasImages and rebuilds chunks with stayPaused`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val preferences = mockk<ReaderPreferences>(relaxed = true)
        every { preferences.novelTtsEnabled.get() } returns true
        every { preferences.novelTtsReadImages.get() } returns TtsImageAnnouncement.MODE_ALT

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val controller = mockk<TtsController>(relaxed = true) {
            every { ttsChunks } returns listOf("Old line")
            every { isPaused() } returns true
            every { isSpeaking() } returns false
            every { ttsPlaybackChapterId } returns 10L
            every { getParagraphProgress() } returns (0 to 1)
        }
        val commands = mutableListOf<Pair<ReaderCommand, ((String?) -> Unit)?>>()
        val bridge = mockk<NovelReaderBridge>(relaxed = true)
        every { bridge.execute(any(), any()) } answers {
            commands += firstArg<ReaderCommand>() to secondArg<((String?) -> Unit)?>()
        }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer getProperty "preferences" } returns preferences
        every { viewer["dispatchTtsState"]() } returns Unit
        every { viewer["preFetchNextChapterForTts"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("readerBridge", bridge)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) })
        viewer.setField("docState", readyDocState())

        val restart = NovelWebViewViewer::class.java.getDeclaredMethod("restartTtsForImageModeChange")
            .apply { isAccessible = true }
        restart.invoke(viewer)

        assertEquals(1, commands.size)
        assertEquals("tts.hasImages", commands[0].first.method)
        assertEquals(JsonPrimitive("10"), commands[0].first.payload["chapterId"])

        commands[0].second?.invoke("true")
        assertEquals(2, commands.size)
        assertEquals("tts.extractText", commands[1].first.method)
        assertEquals(JsonPrimitive("alt"), commands[1].first.payload["readImages"])

        commands[1].second?.invoke("\"Image. Sunset.\"")
        verify(exactly = 1) { controller.speak("Image. Sunset.", 0, 10L, stayPaused = true) }
        assertEquals(TtsImageAnnouncement.MODE_ALT, viewer.getField<String?>("ttsChunksImageMode"))
    }

    @Test
    fun `resumeTts rebuilds mismatched image mode unpaused when chapter has images`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val preferences = mockk<ReaderPreferences>(relaxed = true)
        every { preferences.novelTtsEnabled.get() } returns true
        every { preferences.novelTtsReadImages.get() } returns TtsImageAnnouncement.MODE_IMAGE

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val controller = mockk<TtsController>(relaxed = true) {
            every { ttsChunks } returns listOf("Old line")
            every { isPaused() } returns true
            every { ttsPlaybackChapterId } returns 10L
            every { getParagraphProgress() } returns (0 to 1)
        }
        val commands = mutableListOf<Pair<ReaderCommand, ((String?) -> Unit)?>>()
        val bridge = mockk<NovelReaderBridge>(relaxed = true)
        every { bridge.execute(any(), any()) } answers {
            commands += firstArg<ReaderCommand>() to secondArg<((String?) -> Unit)?>()
        }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.resumeTts() } answers { callOriginal() }
        every { viewer getProperty "preferences" } returns preferences
        every { viewer["dispatchTtsState"]() } returns Unit
        every { viewer["preFetchNextChapterForTts"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("readerBridge", bridge)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) })
        viewer.setField("docState", readyDocState())
        viewer.setField("ttsChunksImageMode", TtsImageAnnouncement.MODE_OFF)

        viewer.resumeTts()

        assertEquals(1, commands.size)
        assertEquals("tts.hasImages", commands[0].first.method)
        commands[0].second?.invoke("true")
        assertEquals(2, commands.size)
        assertEquals("tts.extractText", commands[1].first.method)
        assertEquals(JsonPrimitive("image"), commands[1].first.payload["readImages"])
        commands[1].second?.invoke("\"Image.\"")

        verify(exactly = 0) { controller.resume() }
        verify(exactly = 1) { controller.speak("Image.", 0, 10L, stayPaused = false) }
        assertEquals(TtsImageAnnouncement.MODE_IMAGE, viewer.getField<String?>("ttsChunksImageMode"))
    }

    @Test
    fun `seek while image mode restart extractText is in flight supersedes stale restart`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val preferences = mockk<ReaderPreferences>(relaxed = true)
        every { preferences.novelTtsEnabled.get() } returns true
        every { preferences.novelTtsReadImages.get() } returns TtsImageAnnouncement.MODE_ALT

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val controller = mockk<TtsController>(relaxed = true) {
            every { ttsChunks } returns listOf("Para 0", "Para 1", "Para 2")
            every { isPaused() } returns false
            every { isSpeaking() } returns true
            every { ttsPlaybackChapterId } returns 10L
            every { getParagraphProgress() } returns (0 to 3)
        }
        val commands = mutableListOf<Pair<ReaderCommand, ((String?) -> Unit)?>>()
        val bridge = mockk<NovelReaderBridge>(relaxed = true)
        every { bridge.execute(any(), any()) } answers {
            commands += firstArg<ReaderCommand>() to secondArg<((String?) -> Unit)?>()
        }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.seekTtsToParagraph(any()) } answers { callOriginal() }
        every { viewer getProperty "preferences" } returns preferences
        every { viewer["dispatchTtsState"]() } returns Unit
        every { viewer["preFetchNextChapterForTts"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("readerBridge", bridge)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) })
        viewer.setField("docState", readyDocState())

        val restart = NovelWebViewViewer::class.java.getDeclaredMethod("restartTtsForImageModeChange")
            .apply { isAccessible = true }
        restart.invoke(viewer)

        // Phase 1 completes and Phase 2 (extractText) is now in flight.
        assertEquals("tts.hasImages", commands[0].first.method)
        commands[0].second?.invoke("true")
        assertEquals("tts.extractText", commands[1].first.method)

        // User seeks to paragraph 2 while Phase 2 extractText is still pending.
        viewer.seekTtsToParagraph(2)
        assertEquals(3, commands.size)
        assertEquals("tts.hasImages", commands[2].first.method)

        // Stale Phase 2 callback must be ignored.
        commands[1].second?.invoke("\"Stale text\"")
        verify(exactly = 0) { controller.speak("Stale text", any(), any(), any()) }

        // New restart completes from paragraph 2.
        commands[2].second?.invoke("true")
        assertEquals("tts.extractText", commands[3].first.method)
        commands[3].second?.invoke("\"Para 0\\nPara 1\\nImage. Para 2\"")
        verify(exactly = 1) { controller.ttsViewportParagraphIndex = 2 }
        verify(exactly = 1) { controller.speak("Para 0\nPara 1\nImage. Para 2", 0, 10L, stayPaused = false) }
    }

    @Test
    fun `stepping while paused with mismatched image mode triggers unpaused rebuild`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val preferences = mockk<ReaderPreferences>(relaxed = true)
        every { preferences.novelTtsEnabled.get() } returns true
        every { preferences.novelTtsReadImages.get() } returns TtsImageAnnouncement.MODE_IMAGE

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val controller = mockk<TtsController>(relaxed = true) {
            every { ttsChunks } returns listOf("Para 0", "Para 1")
            every { isPaused() } returns true
            every { ttsPlaybackChapterId } returns 10L
            every { getParagraphProgress() } returns (1 to 2)
        }
        val commands = mutableListOf<Pair<ReaderCommand, ((String?) -> Unit)?>>()
        val bridge = mockk<NovelReaderBridge>(relaxed = true)
        every { bridge.execute(any(), any()) } answers {
            commands += firstArg<ReaderCommand>() to secondArg<((String?) -> Unit)?>()
        }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.ttsNextParagraph() } answers { callOriginal() }
        every { viewer getProperty "preferences" } returns preferences
        every { viewer["dispatchTtsState"]() } returns Unit
        every { viewer["preFetchNextChapterForTts"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("readerBridge", bridge)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) })
        viewer.setField("docState", readyDocState())
        viewer.setField("ttsChunksImageMode", TtsImageAnnouncement.MODE_OFF)

        viewer.ttsNextParagraph()

        assertEquals(1, commands.size)
        assertEquals("tts.hasImages", commands[0].first.method)
        commands[0].second?.invoke("true")
        assertEquals(2, commands.size)
        assertEquals("tts.extractText", commands[1].first.method)
        assertEquals(JsonPrimitive("image"), commands[1].first.payload["readImages"])
        commands[1].second?.invoke("\"Para 0\\nImage. Para 1\"")
        verify(exactly = 1) { controller.ttsViewportParagraphIndex = 1 }
        verify(exactly = 1) { controller.speak("Para 0\nImage. Para 1", 0, 10L, stayPaused = false) }
        assertEquals(TtsImageAnnouncement.MODE_IMAGE, viewer.getField<String?>("ttsChunksImageMode"))
    }

    @Test
    fun `markCurrentChapterShort ignores video chapters including offline local videos`() {
        for (offlineOnly in listOf(false, true)) {
            val activity = mockk<ReaderActivity>(relaxed = true)
            val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
            viewer.setField("activity", activity)
            viewer.setField("currentDocumentIsVideo", !offlineOnly)
            if (offlineOnly) {
                viewer.setField("currentLocalVideo", 10L to mockk<UniFile>(relaxed = true))
            }
            every { viewer["markCurrentChapterShort"]() } answers { callOriginal() }

            NovelWebViewViewer::class.java.getDeclaredMethod("markCurrentChapterShort")
                .apply { isAccessible = true }.invoke(viewer)

            verify(exactly = 0) { activity.onNovelProgressChanged(any()) }
            verify(exactly = 0) { viewer["startNextChapterAppend"]() }
        }
    }

    @Test
    fun `toggleEditMode blocks video chapters including offline local videos`() {
        for (offlineOnly in listOf(false, true)) {
            val activity = mockk<ReaderActivity>(relaxed = true)
            val viewModel = mockk<ReaderViewModel>(relaxed = true)
            every { viewModel.state } returns MutableStateFlow(ReaderViewModel.State())
            every { activity.viewModel } returns viewModel
            val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
            viewer.setField("activity", activity)
            viewer.setField("docState", readyDocState())
            viewer.setField("loadedDocumentHasChapter", true)
            viewer.setField("editTargets", mutableMapOf<Long, ChapterEditTarget>())
            viewer.setField("currentDocumentIsVideo", !offlineOnly)
            if (offlineOnly) {
                viewer.setField("currentLocalVideo", 10L to mockk<UniFile>(relaxed = true))
            }
            every { viewer.toggleEditMode(any(), any()) } answers { callOriginal() }

            mockkStatic("tachiyomi.core.common.i18n.LocalizeKt") {
                mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt") {
                    every { activity.stringResource(TDMR.strings.error_cant_edit_no_chapter) } returns "No chapter"
                    every { activity.toast(any<String>(), any()) } returns mockk(relaxed = true)

                    assertFalse(viewer.toggleEditMode(true))
                    verify(exactly = 1) { activity.toast("No chapter", any()) }
                }
            }
        }
    }

    @Test
    fun `stepTtsParagraph and seekTtsToParagraph rebuild before speaking stale chunks and preserve mismatch on null`() {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val preferences = mockk<ReaderPreferences>(relaxed = true)
        every { preferences.novelTtsEnabled.get() } returns true
        every { preferences.novelTtsReadImages.get() } returns TtsImageAnnouncement.MODE_IMAGE

        val chapter = ReaderChapter(mockk<Chapter> { every { id } returns 10L })
        val controller = mockk<TtsController>(relaxed = true) {
            every { ttsChunks } returns listOf("Para 0", "Para 1", "Para 2")
            every { isPaused() } returns true
            every { ttsPlaybackChapterId } returns 10L
            every { getParagraphProgress() } returns (0 to 3)
        }
        val commands = mutableListOf<Pair<ReaderCommand, ((String?) -> Unit)?>>()
        val bridge = mockk<NovelReaderBridge>(relaxed = true)
        every { bridge.execute(any(), any()) } answers {
            commands += firstArg<ReaderCommand>() to secondArg<((String?) -> Unit)?>()
        }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.ttsNextParagraph() } answers { callOriginal() }
        every { viewer.seekTtsToParagraph(any()) } answers { callOriginal() }
        every { viewer.resumeTts() } answers { callOriginal() }
        every { viewer getProperty "preferences" } returns preferences
        every { viewer["dispatchTtsState"]() } returns Unit
        every { viewer["preFetchNextChapterForTts"]() } returns Unit
        viewer.setField("activity", activity)
        viewer.setField("readerBridge", bridge)
        viewer.setField("ttsController", controller)
        viewer.setField("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(chapter) })
        viewer.setField("docState", readyDocState())
        viewer.setField("ttsChunksImageMode", TtsImageAnnouncement.MODE_OFF)

        // Step while mismatched must query hasImages first without speaking stale chunks.
        viewer.ttsNextParagraph()
        verify(exactly = 0) { controller.stepParagraph(any(), any()) }
        assertEquals(1, commands.size)
        assertEquals("tts.hasImages", commands[0].first.method)

        // Bridge timeout (null) must NOT overwrite ttsChunksImageMode to MODE_IMAGE.
        commands[0].second?.invoke(null)
        assertEquals(TtsImageAnnouncement.MODE_OFF, viewer.getField<String?>("ttsChunksImageMode"))

        // Seek while still mismatched must query hasImages first without seeking stale chunks.
        viewer.seekTtsToParagraph(2)
        verify(exactly = 0) { controller.seekToParagraph(any()) }
        assertEquals(2, commands.size)
        assertEquals("tts.hasImages", commands[1].first.method)
        commands[1].second?.invoke(null)
        assertEquals(TtsImageAnnouncement.MODE_OFF, viewer.getField<String?>("ttsChunksImageMode"))

        // Resume while still mismatched must still retry and keep mismatch if null.
        viewer.resumeTts()
        assertEquals(3, commands.size)
        assertEquals("tts.hasImages", commands[2].first.method)
        commands[2].second?.invoke(null)
        assertEquals(TtsImageAnnouncement.MODE_OFF, viewer.getField<String?>("ttsChunksImageMode"))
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
