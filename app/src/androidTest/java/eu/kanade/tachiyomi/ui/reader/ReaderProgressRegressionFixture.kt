package eu.kanade.tachiyomi.ui.reader

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.ui.reader.setting.NovelReadingLayout
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewViewer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mihon.app.di.appGraph
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalNovelSource
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask

internal class ReaderProgressRegressionFixture : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    val graph by lazy { context.appGraph }
    val preferences by lazy { graph.readerPreferences }
    private val restore = mutableListOf<() -> Unit>()
    private val root = File(context.filesDir, "reader-regression-${UUID.randomUUID()}")
    private var mangaId: Long? = null
    var activity: ReaderActivity? = null
        private set
    lateinit var webView: WebView
        private set
    lateinit var book: File
        private set
    lateinit var chapters: List<Chapter>
        private set
    val reader get() = checkNotNull(activity)
    val viewer get() = reader.viewModel.state.value.viewer as NovelWebViewViewer
    val state get() = reader.viewModel.state.value
    val phase get() = nativeField("docState").toString()
    val restoring get() = nativeField("isRestoringScroll") == true
    val documentId get() = (nativeField("readerConfigJson") as? JsonObject)?.get("documentId").toString()

    init {
        check(context.packageName == QA_PACKAGE)
    }

    fun seed(hideTitle: Boolean = false) {
        val storage = graph.storagePreferences.baseStorageDirectory
        val previousStorage = storage.get()
        val previousLayout = preferences.novelReadingLayout.get()
        val previousInfinite = preferences.novelInfiniteScroll.get()
        val previousTitle = preferences.novelHideChapterTitle.get()
        val previousCss = preferences.novelCustomCss.get()
        val previousThreshold = preferences.novelMarkAsReadThreshold.get()
        val previousIncognito = graph.basePreferences.incognitoMode.get()
        restore += {
            storage.set(previousStorage)
            preferences.novelReadingLayout.set(previousLayout)
            preferences.novelInfiniteScroll.set(previousInfinite)
            preferences.novelHideChapterTitle.set(previousTitle)
            preferences.novelCustomCss.set(previousCss)
            preferences.novelMarkAsReadThreshold.set(previousThreshold)
            graph.basePreferences.incognitoMode.set(previousIncognito)
        }
        check(root.mkdirs())
        storage.set(Uri.fromFile(root).toString())
        await("isolated local source directory") {
            val directory = graph.storageManager.getLocalNovelSourceDirectory()
            directory != null && directory.uri.path == File(root, "localnovels").absolutePath && directory.exists()
        }
        book = File(root, "localnovels/${root.name}").apply { check(mkdirs()) }
        File(book, "A.html").writeText("<h1>Chapter A</h1>" + "<p>Reading regression text.</p>".repeat(160))
        File(book, "C.html").writeText("<p>Chapter C</p>")
        preferences.novelReadingLayout.set(NovelReadingLayout.SCROLL)
        preferences.novelInfiniteScroll.set(false)
        preferences.novelHideChapterTitle.set(hideTitle)
        preferences.novelCustomCss.set("")
        preferences.novelMarkAsReadThreshold.set(95)
        graph.basePreferences.incognitoMode.set(false)
        runBlocking {
            val manga = Manga.create().copy(
                source = LocalNovelSource.ID,
                title = book.name,
                url = book.name,
                isNovel = true,
                initialized = true,
            )
            val id = graph.mangaRepository.insertNetworkManga(listOf(manga)).single().id
            mangaId = id
            chapters = graph.chapterRepository.addAll(
                listOf("A", "B", "C").mapIndexed { index, name ->
                    Chapter.create().copy(
                        mangaId = id,
                        name = "Chapter $name",
                        url = "${book.name}/$name.html",
                        chapterNumber = index + 1.0,
                        sourceOrder = 2L - index,
                    )
                },
            ).sortedBy { it.chapterNumber }
        }
    }

    fun open(chapter: Chapter = chapters.first(), error: Boolean = false, waitForRestore: Boolean = true) {
        // A shell launch brings only this isolated app forward before Android's background launch check.
        val command = "am start -W -n $QA_PACKAGE/eu.kanade.tachiyomi.ui.main.MainActivity"
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        val output = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        check(output.contains("Status: ok")) { "Could not foreground isolated QA app: $output" }
        activity = instrumentation.startActivitySync(
            ReaderActivity.newIntent(context, chapter.mangaId, chapter.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ReaderActivity
        webView = ReaderActivityFeedbackTestSupport.findReaderWebView(reader)
        if (error) awaitError() else awaitReady(chapter, waitForRestore = waitForRestore)
    }

    fun awaitReady(chapter: Chapter, previousDocument: String? = null, waitForRestore: Boolean = true) {
        await("chapter ${chapter.name} ready") {
            main {
                phase == "READY" && (!waitForRestore || !restoring) &&
                    state.currentChapter?.chapter?.id == chapter.id && documentId != previousDocument
            }
        }
    }

    fun awaitError() {
        // Error phase is set before navigation; wait for its typed ready event before evaluating JS.
        await("missing chapter error document ready") {
            main { phase == "ERROR" && nativeField("pendingErrorFeedback") == null }
        }
    }

    fun chapter(index: Int): Chapter = runBlocking {
        checkNotNull(graph.chapterRepository.getChapterById(chapters[index].id))
    }

    fun closeReader() {
        activity?.let { running ->
            main { running.finish() }
            await("reader destruction") { running.isDestroyed }
            instrumentation.waitForIdleSync()
            activity = null
        }
    }

    fun <T> main(action: () -> T): T {
        val task = FutureTask(action)
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + ReaderActivityFeedbackTestSupport.READER_TIMEOUT_MS
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out: $label" }
            SystemClock.sleep(ReaderActivityFeedbackTestSupport.POLL_INTERVAL_MS)
        }
    }

    private fun nativeField(name: String): Any? = viewer.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(viewer)

    override fun close() {
        try {
            closeReader()
        } finally {
            try {
                mangaId?.let { id -> runBlocking { graph.database.mangaQueries.deleteById(id) } }
            } finally {
                restore.asReversed().forEach { it() }
                check(root.canonicalFile.parentFile == context.filesDir.canonicalFile)
                check(!root.exists() || root.deleteRecursively())
            }
        }
    }

    companion object {
        const val QA_PACKAGE = "app.yuneko.nekori.dev.upstreamqa"
    }
}
