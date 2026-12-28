package eu.kanade.tachiyomi.ui.webview

import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Real loopback documents and captured HTTP requests; no WebView/network replacement. */
internal class BrowserTestPages : AutoCloseable {
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val origin = "http://127.0.0.1:${server.localPort}"
    val requests = CopyOnWriteArrayList<Request>()
    private val worker = thread(name = "browser-test-pages", isDaemon = true) {
        try {
            while (!server.isClosed) server.accept().use(::serve)
        } catch (error: SocketException) {
            if (!server.isClosed) throw error
        }
    }

    fun url(path: String) = origin + path

    fun requests(path: String) = requests.filter { it.path == path }

    override fun close() {
        server.close()
        worker.join(1_000)
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader()
        val line = input.readLine()?.split(' ') ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = input.readLine()?.takeIf { it.isNotEmpty() } ?: break
            headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
        }
        val body = CharArray(headers["content-length"]?.toIntOrNull() ?: 0)
        var offset = 0
        while (offset < body.size) {
            val read = input.read(body, offset, body.size - offset)
            if (read < 0) break
            offset += read
        }
        val request = Request(line[0], line[1], headers, String(body))
        requests += request
        val response = document(request).toByteArray(Charsets.UTF_8)
        // A navigation may cancel a pending favicon/frame request while the server writes.
        runCatching {
            socket.getOutputStream().apply {
                write(
                    (
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Cache-Control: no-store\r\nContent-Length: ${response.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(),
                )
                write(response)
                flush()
            }
        }
    }

    private fun document(request: Request): String = """
        <!doctype html><html><head><meta name="viewport" content="width=device-width, initial-scale=1">
        <title>Browser ${request.path}</title>
        <style>body { margin: 12px; } button,a,input { display:block; margin:12px; padding:12px; }
        iframe { width:90%; height:100px; } #layout { width:50px; } @media(min-width:900px) { #layout { width:200px; } }</style>
        </head><body>
        <div id="layout">Layout</div><input id="draft" value="original">
        <a id="next" href="/next">Next page</a>
        <a id="link" href="/child" target="_blank" onclick="window.linkAttempted=true">New window link</a>
        <button id="popup" onclick="window.open('/child', '_blank')">New window script</button>
        <button id="race" onclick="window.open('/first');window.open('/second')">Two windows</button>
        <button id="navigate" onclick="window.open('/child');setTimeout(()=>location.href='/next',1500)">
        Popup and navigate</button>
        <form action="/posted" method="post" target="_blank" onsubmit="window.postAttempted=true">
          <input type="hidden" name="token" value="original-post"><button id="post">Submit POST</button>
        </form>
        ${if (request.path == "/parent") "<iframe id=frame src=/frame></iframe>" else ""}
        <script>
        window.receivedUserAgent=${JSONObject.quote(request.headers["user-agent"].orEmpty())};
        window.receivedMethod=${JSONObject.quote(request.method)};
        window.receivedPath=${JSONObject.quote(request.path)};
        window.pageReady=true;
        </script></body></html>
    """.trimIndent()
}
