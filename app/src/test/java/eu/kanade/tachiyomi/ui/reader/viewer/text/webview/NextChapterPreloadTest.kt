package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsHandoffOutcome
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsHandoffState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter

class NextChapterPreloadTest {

    @Test
    fun `leaving below threshold and returning prepares the recycled chapter again`() = runTest {
        val reader = Reader(this, loadAt = 80)
        reader.readTo(0.9f)
        reader.loads shouldBe 1
        reader.open(chapterId = 14L)
        reader.readTo(0.1f)
        reader.loads shouldBe 1
        reader.open(chapterId = 10L)
        reader.readTo(0.8f, 0.9f)
        reader.loads shouldBe 2
    }

    @Test
    fun `the next chapter is loaded once, at the point set for auto-loading`() = runTest {
        val reader = Reader(this, loadAt = 80)
        reader.readTo(0f, 0.5f, 0.79f)
        reader.loads shouldBe 0

        reader.readTo(0.8f, 0.9f, 0.2f, 1f)
        reader.loads shouldBe 1
    }

    @Test
    fun `at 0 percent it is loaded as soon as the chapter is open`() = runTest {
        val reader = Reader(this, loadAt = 0)
        reader.readTo(0f)
        reader.loads shouldBe 1
    }

    @Test
    fun `each chapter loads the one after it`() = runTest {
        val reader = Reader(this, loadAt = 50)
        reader.readTo(1f)
        reader.open(chapterId = 11L)
        reader.readTo(0.1f)
        reader.loads shouldBe 1
        reader.readTo(0.5f)
        reader.loads shouldBe 2
    }

    @Test
    fun `a failed load is not repeated with every scroll`() = runTest {
        val reader = Reader(this, loadAt = 50, outcome = TtsHandoffOutcome.RetryableFailure)
        reader.readTo(0.5f, 0.6f, 0.7f)
        reader.loads shouldBe 1

        advanceTimeBy(RETRY_COOLDOWN_MS)
        reader.readTo(0.8f)
        reader.loads shouldBe 2
    }

    @Test
    fun `infinite scroll appends the chapter itself`() = runTest {
        val reader = Reader(this, loadAt = 0)
        every { reader.viewer.isInfiniteScrollEnabled() } returns true
        reader.readTo(1f)
        reader.loads shouldBe 0
    }

    @Test
    fun `nothing is loaded before the document is ready`() = runTest {
        val reader = Reader(this, loadAt = 0)
        for (state in listOf("LOADING", "LOADING_REAL", "ERROR")) {
            reader.viewer.set("docState", docState(state))
            reader.readTo(1f)
        }
        reader.loads shouldBe 0
    }

    @Test
    fun `nothing is loaded after a checkpoint, a video or a chapter that forbids it`() = runTest {
        val reader = Reader(this, loadAt = 0)
        for (flag in listOf("currentDocumentNoPrefetch", "currentDocumentIsCheckpoint", "currentDocumentIsVideo")) {
            reader.viewer.set(flag, true)
            reader.readTo(1f)
            reader.viewer.set(flag, false)
        }
        reader.loads shouldBe 0

        reader.readTo(1f)
        reader.loads shouldBe 1
    }

    /** A viewer without a WebView, that counts how often it loads the next chapter. */
    private class Reader(
        private val scope: TestScope,
        loadAt: Int,
        outcome: TtsHandoffOutcome<Pair<ReaderChapter, ReaderPage>> = TtsHandoffOutcome.Ready(mockk()),
    ) {
        var loads = 0
            private set

        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)

        init {
            val preferences = ReaderPreferences(InMemoryPreferenceStore())
            preferences.novelAutoLoadNextChapterAt.set(loadAt)
            every { viewer getProperty "preferences" } returns preferences
            every { viewer.isInfiniteScrollEnabled() } returns false
            for (method in listOf("autoLoadThreshold", "isVideoChapter")) {
                every { viewer[method]() } answers { callOriginal() }
            }
            every { viewer["preloadNextChapter"](any<Float>()) } answers { callOriginal() }
            coEvery { viewer["tryPrepareNextChapter"](any<ReaderChapter>()) } coAnswers {
                loads++
                outcome
            }
            viewer.set("docState", docState("READY"))
            viewer.set("readerBridge", mockk<NovelReaderBridge>(relaxed = true))
            viewer.set("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id })
            viewer.set("editTargets", mutableMapOf<Long, Any>())
            viewer.set("handoffState", TtsHandoffState<Any>(scope.backgroundScope))
            every { viewer.invalidateLoadedChapters() } answers { callOriginal() }
            viewer.set(
                "nextChapterPreload",
                TtsHandoffState<Pair<ReaderChapter, ReaderPage>>(
                    scope = scope.backgroundScope,
                    retryCooldownMs = RETRY_COOLDOWN_MS,
                    nowMs = { scope.testScheduler.currentTime },
                ),
            )
            open(chapterId = 10L)
        }

        fun open(chapterId: Long) {
            viewer.invalidateLoadedChapters()
            val opened = ReaderChapter(Chapter.create().copy(id = chapterId))
            viewer.set("currentPage", ReaderPage(0).apply { chapter = opened })
        }

        fun readTo(vararg progress: Float) {
            val preload = NovelWebViewViewer::class.java
                .getDeclaredMethod("preloadNextChapter", Float::class.javaPrimitiveType)
                .apply { isAccessible = true }
            for (value in progress) {
                preload.invoke(viewer, value)
                scope.runCurrent()
            }
        }
    }

    private companion object {
        const val RETRY_COOLDOWN_MS = 30_000L

        fun NovelWebViewViewer.set(name: String, value: Any?) {
            NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
        }

        fun docState(name: String): Any =
            NovelWebViewViewer::class.java.declaredClasses.single { it.simpleName == "DocState" }
                .enumConstants!!.single { it.toString() == name }
    }
}
