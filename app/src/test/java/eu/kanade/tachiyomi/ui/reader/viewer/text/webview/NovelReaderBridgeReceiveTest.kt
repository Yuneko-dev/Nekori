package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.os.Looper
import androidx.webkit.JavaScriptReplyProxy
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelReaderBridgeReceiveTest {
    @Test
    fun startupErrorsCanArriveBeforeReadyButProgressRequiresReadyAndCurrentChapter() {
        mockkStatic(Looper::class)
        try {
            every { Looper.getMainLooper() } returns mockk()
            val events = mutableListOf<String>()
            val bridge = NovelReaderBridge(
                mockk(),
                { events.add("ready") },
                { method, _ -> events.add(method) },
                { _, _, _ -> },
                {},
            )
            bridge.updateChapters(listOf(9007199254740993L))
            // Exercise decoded-message dispatch without installing a device WebView provider.
            val receive = NovelReaderBridge::class.java.getDeclaredMethod(
                "receive",
                NovelReaderProtocol.Message::class.java,
                JavaScriptReplyProxy::class.java,
            ).apply { isAccessible = true }
            val proxy = mockk<JavaScriptReplyProxy>(relaxed = true)
            fun deliver(kind: String, method: String = "", payload: String = "{}") {
                val data = Json.parseToJsonElement(payload).jsonObject
                receive.invoke(bridge, NovelReaderProtocol.Message(kind, method, null, data, null, null), proxy)
            }

            deliver("ready")
            deliver("event", "reader.error")
            deliver("boot")
            deliver("event", "reader.error")
            deliver("event", "reader.progress")
            assertEquals(listOf("reader.error"), events)

            deliver("ready")
            deliver("ready")
            deliver("event", "reader.progress", """{"chapterId":9007199254740993}""")
            deliver("event", "reader.progress", """{"chapterId":"9007199254740992"}""")
            assertEquals(listOf("reader.error", "ready"), events)
            deliver("event", "reader.progress", """{"chapterId":"9007199254740993"}""")
            assertEquals(listOf("reader.error", "ready", "reader.progress"), events)
            bridge.updateChapters(emptyList())
            deliver("event", "reader.progress", """{"chapterId":"9007199254740993"}""")
            assertEquals(listOf("reader.error", "ready", "reader.progress"), events)
        } finally {
            unmockkStatic(Looper::class)
        }
    }
}
