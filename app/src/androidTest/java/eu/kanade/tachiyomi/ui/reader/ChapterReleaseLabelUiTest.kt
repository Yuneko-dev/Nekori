package eu.kanade.tachiyomi.ui.reader

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.manga.components.MangaChapterListItem
import eu.kanade.presentation.reader.NovelChapterDrawer
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.source.model.SourceMetadata
import java.io.File

/** Uses the installed adapter/native mapper and production Compose widgets; no library rows are written. */
@RunWith(AndroidJUnit4::class)
class ChapterReleaseLabelUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val labels = listOf("3 days ago", "Last winter")

    @Test
    fun chapterListWidgetDisplaysUnparsedSourceDates() {
        val chapters = nativeChapters()
        showAndAssertLabels("chapter-list-labels.png") {
            Column(Modifier.systemBarsPadding()) {
                chapters.forEach { chapter ->
                    MangaChapterListItem(
                        title = chapter.name,
                        date = SourceMetadata.chapter(chapter.memo)?.releaseLabel,
                        readProgress = null,
                        scanlator = null,
                        read = false,
                        bookmark = false,
                        hasTranslation = false,
                        selected = false,
                        downloadIndicatorEnabled = false,
                        downloadStateProvider = { Download.State.NOT_DOWNLOADED },
                        downloadProgressProvider = { 0 },
                        chapterSwipeStartAction = LibraryPreferences.ChapterSwipeAction.Disabled,
                        chapterSwipeEndAction = LibraryPreferences.ChapterSwipeAction.Disabled,
                        onLongClick = {},
                        onClick = {},
                        onDownloadClick = null,
                        onChapterSwipe = {},
                    )
                }
            }
        }
    }

    @Test
    fun readerDrawerDisplaysUnparsedDatesWithZeroTimestamps() {
        val items = nativeChapters().mapIndexed { index, chapter ->
            ReaderChapterDrawerItem(
                id = index.toLong() + 1,
                name = chapter.name,
                dateUpload = chapter.date_upload,
                releaseLabel = SourceMetadata.chapter(chapter.memo)?.releaseLabel,
                read = false,
            )
        }.toImmutableList()
        val snapshot = ReaderChapterDrawerSnapshot("flat", items, items.first().id)
        showAndAssertLabels("reader-drawer-labels.png") {
            NovelChapterDrawer(
                drawerState = rememberDrawerState(DrawerValue.Open),
                snapshot = snapshot,
                openSessionId = 1,
                selectionInProgress = false,
                onDismissRequest = {},
                onChapterSelected = {},
                content = {},
            )
        }
    }

    private fun nativeChapters(): List<SChapter> = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appGraph = targetContext.appGraph
        val id = "release-label-${System.nanoTime()}.test"
        val source = JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = id,
                    name = "Date labels",
                    baseUrl = "https://labels.invalid",
                    lang = "English",
                    version = "1",
                    url = "https://labels.invalid/source.js",
                ),
                installedVersion = "1",
                repositoryUrl = "https://labels.invalid/catalog.json",
                code = """
                    exports.default = {
                      id: '$id', name: 'Date labels', version: '1', site: 'https://labels.invalid',
                      parseNovel: async path => ({ path, name: 'Date labels', chapters: [
                        {path:'/one', name:'Chapter one', releaseTime:'3 days ago'},
                        {path:'/two', name:'Chapter two', releaseTime:'Last winter'}
                      ] }),
                    };
                """.trimIndent(),
            ),
            hermesRuntime = appGraph.jsRuntime,
            applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            domainForwarding = appGraph.networkHelper.domainForwarding,
            context = targetContext,
        )
        try {
            val work = SManga.create().apply { url = "/work" }
            source.getMangaDetails(work)
            source.getChapterList(work).also { chapters ->
                assertEquals(labels.toSet(), chapters.map { SourceMetadata.chapter(it.memo)?.releaseLabel }.toSet())
                assertTrue(chapters.all { it.date_upload == 0L })
            }
        } finally {
            source.releaseRuntime()
        }
    }

    private fun showAndAssertLabels(screenshotName: String, content: @Composable () -> Unit) {
        // Launch as an explicit foreground test action; OEM background-activity restrictions
        // can block startActivitySync when instrumentation starts without an activity.
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val activity = try {
            val command = "am start -W -n ${context.packageName}/${MainActivity::class.java.name}"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
            checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000) as? MainActivity)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        try {
            instrumentation.runOnMainSync {
                // The fixture replaces HomeScreen, which normally releases the startup splash.
                activity.ready = true
                activity.setComposeContent { content() }
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var visible = false
            var rootPackage: CharSequence? = null
            while (!visible && SystemClock.uptimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                val root = instrumentation.uiAutomation.rootInActiveWindow
                rootPackage = root?.packageName
                // Compose exposes virtual children; traverse them instead of relying on the
                // provider's optional findAccessibilityNodeInfosByText implementation.
                val remaining = labels.toMutableSet()
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                if (root != null) nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.isVisibleToUser) remaining.removeAll { node.text?.contains(it) == true }
                    repeat(node.childCount) { index -> node.getChild(index)?.let(nodes::add) }
                }
                visible = remaining.isEmpty()
                if (!visible) SystemClock.sleep(50)
            }
            if (rootPackage == context.packageName) {
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                File(context.cacheDir, screenshotName).outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            assertTrue("Source date labels must be visible; foreground package: $rootPackage", visible)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
