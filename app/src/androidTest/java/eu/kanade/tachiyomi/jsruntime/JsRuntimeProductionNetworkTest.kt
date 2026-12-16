package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class JsRuntimeProductionNetworkTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val networkHelper by lazy { context.appGraph.networkHelper }
    private val networkClient by lazy { networkHelper.jsPluginClient }
    private val runtime by lazy { context.appGraph.jsRuntime }

    @Test
    fun pluginXmlHttpRequestUsesProductionClientAndDomainForwarding() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val response = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader()
                    request.readLine()
                    val headers = buildMap {
                        while (true) {
                            val line = request.readLine()
                            if (line.isNullOrEmpty()) break
                            put(
                                line.substringBefore(':').lowercase(),
                                line.substringAfter(':').trim(),
                            )
                        }
                    }
                    socket.getOutputStream().bufferedWriter().use { output ->
                        output.write(
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/html; charset=utf-8\r\n" +
                                "Content-Length: 24\r\n" +
                                "Connection: close\r\n\r\n" +
                                "<p>production-client</p>",
                        )
                    }
                    headers
                }
            }

            runtime.start()
            assertSame(networkClient, reactNativeNetworkingClient())

            networkHelper.domainForwarding.put(
                "http://original.invalid",
                "http://127.0.0.1:${server.localPort}",
                global = false,
            )
            val result = try {
                runtime.call("plugin.load", """{"id":"network.test","code":${quote(PLUGIN_SOURCE)}}""")
                runtime.call(
                    "plugin.chapter",
                    """{"id":"network.test","path":"/chapter","work":"/novel"}""",
                )
            } finally {
                networkHelper.domainForwarding.remove("http://original.invalid")
            }

            val requestHeaders = response.await()
            assertEquals(networkHelper.defaultUserAgentProvider(), requestHeaders["user-agent"])
            val chapter = Json.parseToJsonElement(result).jsonObject
            assertEquals("ready", chapter.getValue("state").jsonPrimitive.content)
            assertEquals("novel", chapter.getValue("contentType").jsonPrimitive.content)
            assertEquals("false", chapter.getValue("noCache").jsonPrimitive.content)
            assertEquals("false", chapter.getValue("noPrefetch").jsonPrimitive.content)
            assertEquals(
                "<p>production-client</p>",
                chapter.getValue("html").jsonPrimitive.content,
            )
        }
    }

    private fun reactNativeNetworkingClient(): Any =
        Class.forName("com.facebook.react.modules.network.OkHttpClientProvider")
            .getMethod("getOkHttpClient")
            .invoke(null)

    private fun quote(value: String): String = buildString(value.length + 32) {
        append('"')
        value.forEach { character ->
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }

    private companion object {
        val PLUGIN_SOURCE = """
            exports.default = {
              id: 'network.test',
              name: 'Network identity test',
              version: '1',
              get site() { return 'http://original.invalid'; },
              parseChapter(path) { return new Promise((resolve, reject) => {
                const request = new XMLHttpRequest();
                request.onload = () => resolve(request.responseText);
                request.onerror = reject;
                request.open('GET', this.site + path);
                request.send();
              }); },
            };
        """.trimIndent()
    }
}
