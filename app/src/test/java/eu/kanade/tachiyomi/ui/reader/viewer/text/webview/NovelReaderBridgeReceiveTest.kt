package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.os.Handler
import android.os.Looper
import androidx.webkit.JavaScriptReplyProxy
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    @Test
    fun timeoutsDropOnlyUnsentCommandsAndCancelOnlyDispatchedRequests() {
        mockkStatic(Looper::class)
        mockkConstructor(Handler::class)
        try {
            every { Looper.getMainLooper() } returns mockk()
            val timers = mutableListOf<Runnable>()
            every { anyConstructed<Handler>().postDelayed(capture(timers), any()) } returns true
            val wires = mutableListOf<String>()
            val proxy = mockk<JavaScriptReplyProxy>(relaxed = true)
            every { proxy.postMessage(capture(wires)) } returns Unit
            val bridge = NovelReaderBridge(mockk(), {}, { _, _ -> }, { _, _, _ -> }, {})
            NovelReaderBridge::class.java.getDeclaredField("documentId").apply {
                isAccessible = true
                set(bridge, "test-document")
            }
            val receive = NovelReaderBridge::class.java.getDeclaredMethod(
                "receive",
                NovelReaderProtocol.Message::class.java,
                JavaScriptReplyProxy::class.java,
            ).apply { isAccessible = true }
            fun deliver(kind: String, requestId: String? = null) {
                receive.invoke(bridge, NovelReaderProtocol.Message(kind, null, requestId, null, null, null), proxy)
            }
            fun wiresBy(key: String) = wires.map { Json.parseToJsonElement(it).jsonObject[key]?.jsonPrimitive?.content }

            val results = mutableListOf<String?>()
            bridge.execute(ReaderCommand("edit.discard"))
            bridge.execute(ReaderCommand("edit.enter")) { results += it }
            timers.single().run() // Before boot: no transport to cancel.
            deliver("boot")
            bridge.execute(ReaderCommand("edit.enter")) { results += it }
            timers.last().run() // After boot: the proxy exists but JS still has not received this command.
            bridge.execute(ReaderCommand("selection.clear"))
            bridge.execute(ReaderCommand("selection.read")) { results += it }
            assertEquals(listOf("boot"), wiresBy("kind"))
            assertEquals(listOf(null, null), results)

            deliver("ready")
            assertEquals(listOf(null, "edit.discard", "selection.clear", "selection.read"), wiresBy("method"))
            val dispatchedId = requireNotNull(wiresBy("requestId").last())
            timers.last().run()
            assertEquals(listOf("boot", "command", "command", "command", "cancel"), wiresBy("kind"))
            assertEquals(dispatchedId, wiresBy("requestId").last())
            deliver("result", dispatchedId)
            assertEquals(listOf(null, null, null), results)
        } finally {
            unmockkConstructor(Handler::class)
            unmockkStatic(Looper::class)
        }
    }
}
