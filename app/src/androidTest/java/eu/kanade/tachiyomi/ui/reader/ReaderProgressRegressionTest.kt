package eu.kanade.tachiyomi.ui.reader

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.setting.NovelReadingLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReaderProgressRegressionTest {
    private var fixture: ReaderProgressRegressionFixture? = null
    private val test get() = checkNotNull(fixture)
    private val support = ReaderActivityFeedbackTestSupport

    @Before
    fun requireIsolatedApp() {
        assumeTrue(
            "Requires the separate -PupstreamQa=true app; never seeds the normal app's database",
            InstrumentationRegistry.getInstrumentation().targetContext.packageName ==
                ReaderProgressRegressionFixture.QA_PACKAGE,
        )
        fixture = ReaderProgressRegressionFixture()
    }

    @After
    fun cleanUp() {
        fixture?.close()
    }

    @Test
    fun earlyPagedSeekPersistsBeforeBackground() = with(test) {
        seed()
        preferences.novelReadingLayout.set(NovelReadingLayout.PAGED)
        open(waitForRestore = false)
        await("paged layout") { main { (viewer.pagePosition.value?.unitCount ?: 0) > 2 } }
        val last = main {
            val position = checkNotNull(viewer.pagePosition.value)
            assertEquals(chapters.first().id, position.chapterId)
            assertTrue("Seek must occur during restoration", restoring)
            (position.unitCount - 1).also { viewer.setPagedUnit(it) }
        }
        await("last page shown") { main { viewer.pagePosition.value?.unitIndex == last } }
        await("foreground seek persisted") { main { !restoring } && chapter(0).lastPageRead == 100 }
        assertStable { assertDatabase(100) }
    }

    @Test
    fun rapidSwitchPreservesLeavingChapterAndRetryRecoversFailedChapter() = verifySwitch(96, settle = false)

    @Test
    fun completedChapterCanSwitchToMissingChapterWithoutLosingProgress() = verifySwitch(100, settle = true)

    private fun verifySwitch(percent: Int, settle: Boolean) = with(test) {
        seed()
        open()
        assertEquals(chapters[1].id, main { state.viewerChapters?.nextChapter?.chapter?.id })
        main {
            viewer.setProgressPercent(percent)
            if (!settle) reader.loadNextChapter()
        }
        if (settle) {
            await("completed chapter persisted") { chapter(0).lastPageRead == percent && chapter(0).read }
            assertStable { assertEquals(percent, main { viewer.getProgressPercent() }) }
            main { reader.loadNextChapter() }
        }
        awaitError()
        val failure = main { (state.currentChapter?.pages?.firstOrNull()?.status as? Page.State.Error)?.error }
        checkNotNull(failure) { "Missing B must fail through its real page loader" }
        main {
            viewer.setChapters(checkNotNull(state.viewerChapters))
            viewer.setProgressPercent(97)
        }
        assertStable {
            main {
                assertEquals(chapters[1].id, state.currentChapter?.chapter?.id)
                assertEquals("Chapter B", state.visibleChapter?.name)
                assertEquals(0, viewer.getProgressPercent())
                assertSame(failure, (state.currentChapter?.pages?.firstOrNull()?.status as? Page.State.Error)?.error)
            }
        }
        closeReader()
        await("leaving chapter progress persisted after close") {
            chapter(0).lastPageRead == percent && chapter(0).read
        }
        assertStable { assertDatabase(percent) }

        open(chapters[1], error = true)
        File(book, "B.html").writeText("<h1>Chapter B</h1>" + "<p>Recovered chapter B.</p>".repeat(100))
        assertEquals(
            "true",
            support.evaluate(
                webView,
                """
                (function() {
                  var retry = document.querySelector('nekori-reader-feedback')?.shadowRoot?.querySelector('.action-retry');
                  if (!retry) return false;
                  retry.click();
                  return true;
                })()
                """.trimIndent(),
            ),
        )
        awaitReady(chapters[1])
        assertTrue(
            support.evaluate(
                webView,
                "document.querySelector('nekori-chapter').textContent",
            ).contains("Recovered chapter B."),
        )
        assertEquals("Chapter B", main { state.visibleChapter?.name })
        closeReader()
        assertStable { assertDatabase(percent) }
    }

    @Test
    fun titleToggleReloadsProcessedHeading() = with(test) {
        seed(hideTitle = true)
        open()
        assertEquals("0", support.evaluate(webView, "document.querySelectorAll('h1').length"))
        val previous = main { documentId }
        main { preferences.novelHideChapterTitle.set(false) }
        awaitReady(chapters.first(), previous)
        assertEquals("1", support.evaluate(webView, "document.querySelectorAll('h1').length"))
        assertEquals("\"Chapter A\"", support.evaluate(webView, "document.querySelector('h1').textContent"))
        val restored = main { documentId }
        main { preferences.novelHideChapterTitle.set(true) }
        awaitReady(chapters.first(), restored)
        assertEquals("0", support.evaluate(webView, "document.querySelectorAll('h1').length"))
    }

    private fun assertDatabase(percent: Int) = with(test) {
        assertEquals(percent, chapter(0).lastPageRead)
        assertTrue(chapter(0).read)
        assertEquals(0, chapter(1).lastPageRead)
        assertFalse("Failed/retried B must not be marked read", chapter(1).read)
    }

    private fun assertStable(assertion: () -> Unit) {
        val deadline = SystemClock.uptimeMillis() + 1_200
        do {
            assertion()
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
    }
}
