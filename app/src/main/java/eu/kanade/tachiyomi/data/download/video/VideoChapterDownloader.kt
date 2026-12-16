package eu.kanade.tachiyomi.data.download.video

import android.content.Context
import android.os.SystemClock
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.LOCAL_VIDEO_BUTTON_ID
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelReaderDocumentPolicy
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.NovelWebViewChapterDirectives
import eu.kanade.tachiyomi.ui.reader.viewer.text.webview.proxy.NovelReaderProxyServer
import eu.kanade.tachiyomi.util.chapter.ChapterRequestScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.novel.TDMR
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

internal class VideoChapterDownloader private constructor(
    context: Context,
    private val client: OkHttpClient,
    private val userAgent: String,
) {
    @Inject
    constructor(
        context: Context,
        networkHelper: NetworkHelper,
    ) : this(
        context = context,
        client = networkHelper.client,
        userAgent = networkHelper.defaultUserAgentProvider(),
    )
    private val context = context.applicationContext

    suspend fun download(
        html: String,
        directives: NovelWebViewChapterDirectives,
        pluginJavaScript: String,
        directory: UniFile,
        // Must match the reader URL because media hosts commonly validate Referer.
        baseUrl: String,
        novelTitle: String,
        chapterTitle: String,
        chapterPolicy: ChapterContentPolicy = ChapterContentPolicy(type = "video"),
        requestScope: ChapterRequestScope? = null,
        managedClient: OkHttpClient? = null,
        onProgress: (done: Int, total: Int) -> Unit,
    ) {
        val video = requireNotNull(directives.video)
        if (video.disableProgress) {
            throw Exception(context.stringResource(TDMR.strings.video_download_error_progress_disabled))
        }
        if (video.directIframe) {
            throw Exception(context.stringResource(TDMR.strings.video_download_error_iframe))
        }
        check(chapterPolicy.injectDocumentStartJavaScript == null || requestScope != null) {
            "Plugin request policy is required for a document-start producer"
        }

        val document = NovelReaderDocumentPolicy.prepare(baseUrl, chapterPolicy, { origin ->
            requestScope?.allowsOrigin(origin) == true
        })
        if (document.injectDocumentStartJavaScript != null) {
            check(requestScope?.allowsOrigin(document.origin) == true) { "Chapter script origin is not permitted" }
        }
        val documentOrigin = document.origin
        val events = Channel<VideoDownloadEvent>(Channel.CONFLATED)
        val lastActivity = AtomicLong(SystemClock.elapsedRealtime())
        val touch = {
            lastActivity.set(SystemClock.elapsedRealtime())
        }
        val sink = NovelReaderProxyServer.Sink(directory, documentOrigin)
        val server = NovelReaderProxyServer(
            client = managedClient ?: client,
            sink = sink,
            onNetworkActivity = touch,
            documentOrigin = documentOrigin,
            requestScope = requestScope,
        )
        var webView: HeadlessChapterWebView? = null

        try {
            server.start()
            withContext(Dispatchers.Main.immediate) {
                HeadlessChapterWebView(context, userAgent, events, touch, requestScope).also {
                    webView = it
                    // ponytail: direct files share the WebView path for now; use OkHttp directly only
                    // when resumable downloads become a measured requirement.
                    it.loadDataWithBaseURL(
                        document.baseUrl,
                        buildDocument(
                            html,
                            directives,
                            pluginJavaScript,
                            server.endpoint,
                            server.sinkEndpoint,
                            it.prepareDocument(document),
                        ),
                        "text/html",
                        Charsets.UTF_8.name(),
                        null,
                    )
                }
            }
            while (true) {
                sink.committedFile?.let { videoFile ->
                    val stubName = writeStub(directory, requireNotNull(videoFile.name), novelTitle, chapterTitle)
                    ChapterPolicySidecar.write(
                        directory,
                        listOf(
                            ChapterPolicySidecar.Entry(
                                stubName,
                                chapterPolicy.copy(type = "video", origin = null, injectDocumentStartJavaScript = null),
                            ),
                        ),
                    )
                    return
                }

                val idleFor = SystemClock.elapsedRealtime() - lastActivity.get()
                if (
                    idleFor >= WATCHDOG_TIMEOUT_MS &&
                    SystemClock.elapsedRealtime() - lastActivity.get() >= WATCHDOG_TIMEOUT_MS
                ) {
                    throw Exception(context.stringResource(TDMR.strings.video_download_error_timeout))
                }

                when (
                    val event = withTimeoutOrNull(minOf(WATCHDOG_POLL_MS, WATCHDOG_TIMEOUT_MS - idleFor)) {
                        events.receive()
                    }
                ) {
                    is VideoDownloadEvent.Progress -> onProgress(event.done, event.total)
                    is VideoDownloadEvent.Error -> {
                        // A commit the server finished but whose response never made it back looks
                        // like a failure to the page while the file is already on disk. The sink is
                        // the authority on that, so it is consulted before believing the error.
                        if (sink.committedFile != null) continue
                        val message = when (event.code) {
                            "iframe" -> context.stringResource(TDMR.strings.video_download_error_iframe)
                            else -> event.message
                        }
                        throw Exception(message.ifBlank { event.code })
                    }
                    null -> Unit
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    withContext(Dispatchers.Main.immediate) {
                        webView?.run {
                            runCatching { stopLoading() }
                            runCatching { destroy() }
                        }
                    }
                }.onFailure { logcat(LogPriority.WARN, it) { "Unable to destroy video download WebView" } }
                runCatching { server.close() }.onFailure {
                    logcat(LogPriority.WARN, it) { "Unable to close video download proxy" }
                }
                requestScope?.close()
                events.close()
            }
        }
    }

    private fun buildDocument(
        html: String,
        directives: NovelWebViewChapterDirectives,
        pluginJavaScript: String,
        proxyEndpoint: String,
        sinkEndpoint: String,
        documentId: String,
    ): String {
        val body = Jsoup.parse(html).body().html()
        val chapter = buildJsonObject {
            put("id", "0")
            put("name", "")
            put("path", "")
            put("progress", 0)
        }
        val config = buildJsonObject {
            put("documentId", documentId)
            put("mode", "download")
            put(
                "novel",
                buildJsonObject {
                    put("id", "0")
                    put("name", "")
                    put("path", "")
                },
            )
            put("chapter", chapter)
            put("nextChapter", kotlinx.serialization.json.JsonNull)
            put("chapters", buildJsonArray { add(chapter) })
            put("strings", buildJsonObject { })
            put("autoSaveInterval", 5_000)
            put("proxyEndpoint", proxyEndpoint)
            put(
                "player",
                requireNotNull(
                    directives.video,
                ).playerConfig("download", proxyEndpoint = proxyEndpoint, downloadEndpoint = sinkEndpoint),
            )
            put("pluginJavaScript", pluginJavaScript)
            put(
                "runtime",
                buildJsonObject {
                    listOf(
                        "editing",
                        "infinite",
                        "textSelectionBlocked",
                        "forcedLowercase",
                        "menuVisible",
                        "loadingChapter",
                        "loadingNext",
                        "noMoreChapters",
                    )
                        .forEach { put(it, false) }
                    put("immersive", true)
                    put("ttsState", "stopped")
                },
            )
        }.toString().replace("<", "\\u003c")

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="UTF-8">
                <script id="nekori-reader-config" type="application/json">$config</script>
                <script src="$ASSET_ROOT/hls.min.js"></script>
                <script src="$ASSET_ROOT/download.js"></script>
            </head>
            <body>
                <div id="nekori-reader" class="nekori-reader">$body</div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun writeStub(
        directory: UniFile,
        fileName: String,
        novelTitle: String,
        chapterTitle: String,
    ): String {
        val content = createVideoStub(
            localVideoFileName = fileName,
            playLabel = context.stringResource(TDMR.strings.novel_video_play_downloaded),
            novelTitle = novelTitle,
            chapterTitle = chapterTitle,
        )
        val bytes = content.toByteArray(Charsets.UTF_8)

        // Some SAF providers report the right size before persisting data. Sync and verify this
        // small file before the caller renames the chapter directory.
        repeat(STUB_WRITE_ATTEMPTS) { attempt ->
            directory.findFile(STUB_FILE)?.delete()
            val stub = directory.createFile(STUB_FILE)
                ?: throw Exception("Unable to create video chapter stub")

            val descriptor = context.contentResolver.openFileDescriptor(stub.uri, "rwt")
            if (descriptor != null) {
                descriptor.use {
                    FileOutputStream(it.fileDescriptor).use { output ->
                        output.write(bytes)
                        output.flush()
                        runCatching { it.fileDescriptor.sync() }
                    }
                }
            } else {
                stub.openOutputStream().use { it.write(bytes) }
            }

            val written = runCatching {
                context.contentResolver.openInputStream(stub.uri)?.use { it.readBytes() }
            }.getOrNull()
            if (written != null && written.contentEquals(bytes)) return requireNotNull(stub.name)

            logcat(LogPriority.WARN) {
                "Video chapter stub did not persist (attempt ${attempt + 1}), rewriting"
            }
        }
        throw Exception("Video chapter stub did not persist")
    }

    companion object {
        private const val ASSET_ROOT = "https://nekori.reader/assets"
        private const val STUB_FILE = "index.html"
        private const val STUB_WRITE_ATTEMPTS = 3
        private const val WATCHDOG_TIMEOUT_MS = 30_000L
        private const val WATCHDOG_POLL_MS = 500L
    }
}

internal fun createVideoStub(
    localVideoFileName: String,
    playLabel: String,
    novelTitle: String,
    chapterTitle: String,
): String {
    val document = Document.createShell("")
    document.head().apply {
        appendElement("meta").attr("charset", "UTF-8")
        appendElement("title").text(playLabel)
        appendElement("meta").attr("name", "nekori-chapter-type").attr("content", "video")
        appendElement("meta").attr("name", "nekori-video-local").attr("content", localVideoFileName)
    }
    document.body().appendElement("h2").text(novelTitle)
    document.body().appendElement("h4").text(chapterTitle)
    document.body().appendElement("button")
        .addClass("next-button")
        .addClass("local-video-button")
        .attr("type", "button")
        .attr("id", LOCAL_VIDEO_BUTTON_ID)
        .text(playLabel)
    return "<!doctype html>\n${document.outerHtml()}"
}
