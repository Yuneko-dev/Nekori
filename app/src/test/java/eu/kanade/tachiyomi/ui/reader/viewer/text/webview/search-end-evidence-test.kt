@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.NovelPagePosition
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ChapterQueue
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsController
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class SearchEndEvidenceTest {
    @Test
    fun `only the current restore completion flushes the last explicit paged seek once`() {
        val fixture = Fixture()
        fixture.position.value = NovelPagePosition(1, 1, 1, 13, 0, 13)
        every { fixture.paged.enabled } returns true
        fixture.set("isRestoringScroll", true)
        fixture.set("scrollRestoreToken", 2)
        fixture.viewer.setPagedUnit(3)
        fixture.viewer.setPagedUnit(12)
        fixture.persist(0f, false)
        fixture.call("liftRestoreGuard", 1)
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), any()) }

        fixture.call("liftRestoreGuard", 2)
        fixture.call("liftRestoreGuard", 2)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 100, 100, false) }
    }

    @Test
    fun `restoring a saved position does not write it but an explicit seek to zero does`() {
        val fixture = Fixture()
        fixture.set("lastSavedProgress", 0.75f)
        fixture.set("isRestoringScroll", true)
        fixture.call("liftRestoreGuard", 0)
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), any()) }

        fixture.set("isRestoringScroll", true)
        fixture.position.value = NovelPagePosition(1, 10, 10, 13, 9, 13)
        every { fixture.paged.enabled } returns true
        fixture.viewer.setPagedUnit(0)
        fixture.call("liftRestoreGuard", 0)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 0, 100, false) }
    }

    @Test
    fun `chapter handoff flushes outgoing slider seek before resetting and cannot save it to the next chapter`() {
        val fixture = Fixture()
        val second = ReaderPage(0).apply { chapter = ReaderChapter(Chapter.create().copy(id = 2)) }
        fixture.viewer.setProgressPercent(96)

        fixture.call("switchProgressPage", second)
        fixture.viewer.flushProgress()

        assertEquals(0, fixture.viewer.getProgressPercent())
        verifyOrder {
            fixture.activity.onNovelProgressChanged(0.96f)
            fixture.activity.saveNovelProgress(fixture.page, 96, any(), false)
            fixture.activity.onNovelProgressChanged(0f)
        }
        verify(exactly = 0) { fixture.activity.saveNovelProgress(second, any(), any(), any()) }
    }

    @Test
    fun `error document rejects percent and paged slider seeks`() {
        val fixture = Fixture()
        fixture.position.value = NovelPagePosition(1, 1, 1, 13, 0, 13)
        every { fixture.paged.enabled } returns true
        every { fixture.viewer getProperty "webChapterContentReady" } answers { callOriginal() }
        fixture.documentState("ERROR")

        fixture.viewer.setProgressPercent(96)
        fixture.viewer.setPagedUnit(12)
        fixture.viewer.flushProgress()

        verify(exactly = 0) { fixture.paged.seekPercent(any()) }
        verify(exactly = 0) { fixture.paged.seekUnit(any()) }
        verify(exactly = 0) { fixture.activity.onNovelProgressChanged(any()) }
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), any()) }
    }

    @Test
    fun `thirteen unit slider seeks its last explicit unit and flushes one hundred without completion proof`() {
        val fixture = Fixture()
        fixture.position.value = NovelPagePosition(1, 1, 1, 13, 0, 13)
        every { fixture.paged.enabled } returns true

        fixture.viewer.setPagedUnit(12)
        fixture.viewer.flushProgress()

        verify(exactly = 1) { fixture.paged.seekUnit(12) }
        verify(exactly = 0) { fixture.paged.seekPercent(any()) }
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 100, any(), false) }
    }

    @Test
    fun `a slider seek to the first spread survives a chapter change before the JS callback`() {
        val fixture = Fixture()
        fixture.position.value = NovelPagePosition(1, 25, 26, 26, 12, 13)
        every { fixture.paged.enabled } returns true
        fixture.set("lastPersistedPercent", 100)
        fixture.viewer.setPagedUnit(0)
        fixture.call(
            "switchProgressPage",
            ReaderPage(0).apply {
                chapter = ReaderChapter(Chapter.create().copy(id = 2))
            },
        )
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 0, 100, false) }
    }

    @Test
    fun `paged slider rejects a position from another chapter`() {
        val fixture = Fixture()
        fixture.position.value = NovelPagePosition(2, 1, 1, 13, 0, 13)
        every { fixture.paged.enabled } returns true

        fixture.viewer.setPagedUnit(12)
        fixture.viewer.flushProgress()

        verify(exactly = 0) { fixture.paged.seekUnit(any()) }
        verify(exactly = 0) { fixture.activity.onNovelProgressChanged(any()) }
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), any()) }
    }

    @Test
    fun `ordinary TTS completion does not force progress to one hundred`() {
        val fixture = Fixture()
        val model = fixture.activity.viewModel
        every { model.isSearchJumpGuarded(1) } returns false
        fixture.call("onTtsChapterCompleted", 1L)
        verify(exactly = 0) { model.saveNovelProgress(any<ReaderChapter>(), any(), any(), any()) }
    }

    @Test
    fun `guarded TTS completion only saves for the live playback chapter`() {
        val fixture = Fixture()
        val model = fixture.activity.viewModel
        fixture.call("onTtsChapterCompleted", 1L)
        fixture.call("onTtsChapterCompleted", 2L)
        fixture.set("isDestroyed", true)
        fixture.call("onTtsChapterCompleted", 1L)
        verify(exactly = 1) { model.saveNovelProgress(fixture.page.chapter, 100, any(), true) }
    }

    @Test
    fun `initial programmatic last page sample and exit are not completion`() {
        val fixture = Fixture()
        fixture.persist(1f, true)
        fixture.call("flushProgress")
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), true) }
        fixture.call("noteReadingInteraction")
        fixture.persist(1f, true)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 100, any(), true) }
    }

    @Test
    fun `TTS bottom and stop cannot turn a stale sample into completion`() {
        val fixture = Fixture()
        fixture.call("noteReadingInteraction")
        fixture.call("resetReadingEndProof") // The accepted TTS start/resume paths reset this latch.
        every { fixture.tts.isTtsAutoPlay } returns true
        fixture.call("noteReadingInteraction")
        fixture.persist(1f, true)
        every { fixture.tts.isTtsAutoPlay } returns false
        fixture.call("flushProgress")
        fixture.persist(1f, true)
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), true) }
    }

    @Test
    fun `initial short chapter schedules append but only a manual next certifies it`() {
        val fixture = Fixture()
        fixture.call("markCurrentChapterShort")
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), true) }
        verify(exactly = 1) { fixture.viewer["startNextChapterAppend"]() }
        fixture.viewer.onManualChapterAdvance()
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 100, any(), true) }
    }

    @Test
    fun `video timeupdate one hundred is not the ended event`() {
        val fixture = Fixture()
        every { fixture.viewer["isVideoChapter"]() } returns true
        fixture.call("saveVideoProgress", 100, false)
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), true) }
        fixture.call("saveVideoProgress", 100, true)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(fixture.page, 100, 100, true) }
    }

    @Test
    fun `infinite scroll handoff does not inherit the outgoing seek or reading end evidence`() {
        val fixture = Fixture()
        val second = ReaderPage(0).apply { chapter = ReaderChapter(Chapter.create().copy(id = 2)) }
        second.chapter.state = ReaderChapter.State.Loaded(listOf(second))
        val queue = ChapterQueue<ReaderChapter> { it.chapter.id }.apply {
            append(fixture.page.chapter)
            append(second.chapter)
        }
        fixture.set("chapterQueue", queue)
        every { fixture.viewer getProperty "loadedChapters" } answers { callOriginal() }
        every { fixture.viewer getProperty "currentChapterIndex" } answers { callOriginal() }
        every { fixture.viewer setProperty "currentChapterIndex" value any<Int>() } answers { callOriginal() }
        every { fixture.viewer["onChapterVisible"](any<Long>(), any<Float>()) } answers { callOriginal() }
        every { fixture.activity.viewModel.state } returns MutableStateFlow(ReaderViewModel.State())
        fixture.call("markCurrentChapterShort")
        fixture.viewer.setProgressPercent(0)
        fixture.call("onChapterVisible", 2L, 0f)
        fixture.position.value = NovelPagePosition(2, 1, 1, 13, 0, 13)
        every { fixture.paged.enabled } returns true
        fixture.persist(0f, false)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(second, 0, 10, false) }
        fixture.viewer.onManualChapterAdvance()
        fixture.persist(1f, true)
        verify(exactly = 0) { fixture.activity.saveNovelProgress(any(), any(), any(), true) }
        fixture.call("noteReadingInteraction")
        fixture.persist(1f, true)
        verify(exactly = 1) { fixture.activity.saveNovelProgress(second, 100, any(), true) }
    }

    private class Fixture {
        val activity = mockk<ReaderActivity>(relaxed = true)
        val tts = mockk<TtsController>(relaxed = true)
        val viewer = mockk<NovelWebViewViewer>(relaxed = true)
        val page = ReaderPage(0).apply { chapter = ReaderChapter(Chapter.create().copy(id = 1)) }
        val paged = mockk<NovelWebViewPagedController>(relaxed = true)
        val position = MutableStateFlow<NovelPagePosition?>(null)

        init {
            every { paged.position } returns position
            every { viewer.pagePosition } answers { callOriginal() }
            every { viewer setProperty "currentPage" value any<ReaderPage>() } answers { callOriginal() }
            every { activity.viewModel.isSearchJumpGuarded(any()) } returns true
            every { tts.ttsPlaybackChapterId } returns 1L
            every { viewer getProperty "loadedChapters" } answers { callOriginal() }
            every { viewer["onTtsChapterCompleted"](any<Long>()) } answers { callOriginal() }
            every { viewer["isVideoChapter"]() } returns false
            every { viewer getProperty "webChapterContentReady" } returns true
            every { viewer["onScrollProgress"](any<Float>(), any<Boolean>()) } answers { callOriginal() }
            every { viewer["saveProgress"]() } answers { callOriginal() }
            every { viewer["switchProgressPage"](any<ReaderPage>()) } answers { callOriginal() }
            every { viewer["recordSeek"](any<Float>()) } answers { callOriginal() }
            every { viewer["liftRestoreGuard"](any<Int>()) } answers { callOriginal() }
            every { viewer.setProgressPercent(any()) } answers { callOriginal() }
            every { viewer.setPagedUnit(any()) } answers { callOriginal() }
            every { viewer.getProgressPercent() } answers { callOriginal() }
            every { viewer["noteReadingInteraction"]() } answers { callOriginal() }
            every { viewer["resetReadingEndProof"]() } answers { callOriginal() }
            every { viewer["markCurrentChapterShort"]() } answers { callOriginal() }
            every { viewer["saveVideoProgress"](any<Int>(), any<Boolean>()) } answers { callOriginal() }
            every { viewer.flushProgress() } answers { callOriginal() }
            every { viewer.onManualChapterAdvance(any()) } answers { callOriginal() }
            set("activity", activity)
            set("ttsController", tts)
            set("pagedController", paged)
            set("currentPage", page)
            set("chapterQueue", ChapterQueue<ReaderChapter> { it.chapter.id }.apply { reset(page.chapter) })
            set("lastPersistedPercent", -1)
            documentState("READY")
        }

        fun documentState(name: String) {
            val state = NovelWebViewViewer::class.java.declaredClasses.single { it.simpleName == "DocState" }
                .enumConstants!!.single { it.toString() == name }
            set("docState", state)
        }

        fun persist(progress: Float, atEnd: Boolean) = call("onScrollProgress", progress, atEnd)

        fun call(name: String, vararg arguments: Any) {
            val types = arguments.map {
                when (it) {
                    is Float -> Float::class.javaPrimitiveType
                    is Boolean -> Boolean::class.javaPrimitiveType
                    is Int -> Int::class.javaPrimitiveType
                    is Long -> Long::class.javaPrimitiveType
                    else -> it.javaClass
                }
            }.toTypedArray()
            NovelWebViewViewer::class.java.getDeclaredMethod(name, *types)
                .apply { isAccessible = true }.invoke(viewer, *arguments)
        }

        fun set(name: String, value: Any) {
            NovelWebViewViewer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(viewer, value)
        }
    }
}
