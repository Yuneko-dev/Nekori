package eu.kanade.presentation.webview

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject

/** A snapshot belongs to one window and one document. A redirect can race evaluateJavascript. */
internal class BrowserStorage(
    private val view: WebView,
    private val origin: String?,
    private val save: (String) -> Unit,
) {
    private var revision = 0L

    fun invalidate() {
        revision++
    }

    fun capture(onComplete: (() -> Unit)? = null) {
        val page = view.url
        if (origin == null || page == null || BrowserUrl.origin(page) != origin) {
            onComplete?.invoke()
            return
        }
        val document = ++revision
        // A renderer can disappear without completing the callback. Never retain a closed window.
        val timeout = onComplete?.let {
            Runnable {
                invalidate()
                it()
            }
        }
        val handler = Handler(Looper.getMainLooper())
        if (timeout != null) handler.postDelayed(timeout, 1_000)
        val script = """
            (() => {
              if (location.origin !== ${JSONObject.quote(origin)}) return null;
              const copy = storage => Object.fromEntries(
                Object.keys(storage).map(key => [key, storage.getItem(key)])
              );
              return { localStorage: copy(localStorage), sessionStorage: copy(sessionStorage) };
            })()
        """.trimIndent()
        view.evaluateJavascript(script) { result ->
            if (timeout != null) handler.removeCallbacks(timeout)
            if (document == revision && view.url == page && !result.isNullOrBlank() && result != "null") {
                save.invoke(result)
            }
            onComplete?.invoke()
        }
    }
}
