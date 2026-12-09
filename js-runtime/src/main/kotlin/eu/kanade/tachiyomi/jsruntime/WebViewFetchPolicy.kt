package eu.kanade.tachiyomi.jsruntime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.util.Locale

/**
 * The rules [HiddenWebViewFetcher] runs by, kept apart from the WebView so they can be tested on
 * the JVM.
 */
internal object WebViewFetchPolicy {

    const val DEFAULT_TIMEOUT_MS = 30_000L
    const val MIN_TIMEOUT_MS = 1_000L
    const val MAX_TIMEOUT_MS = 120_000L
    const val DEFAULT_SETTLE_MS = 300L
    const val MAX_SETTLE_MS = 5_000L

    /** How long the shared WebView may sit unused before it is destroyed. */
    const val IDLE_TEARDOWN_MS = 3 * 60_000L

    /** How often the page is checked for readiness. */
    const val POLL_INTERVAL_MS = 250L

    /** A non-positive or missing value means the default; anything else is clamped. */
    fun timeoutMs(requested: Double): Long =
        if (requested.isNaN() || requested <= 0) {
            DEFAULT_TIMEOUT_MS
        } else {
            requested.toLong().coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        }

    /** A negative or missing value means the default; zero is allowed. */
    fun settleMs(requested: Double): Long =
        if (requested.isNaN() || requested < 0) {
            DEFAULT_SETTLE_MS
        } else {
            requested.toLong().coerceAtMost(MAX_SETTLE_MS)
        }

    /** `scheme://host[:port]` in lower case, or null for anything but http(s). */
    fun originOf(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
        return "$scheme://$host$port"
    }

    fun isSameOrigin(url: String, origin: String): Boolean = originOf(url)?.let { it == origin } ?: false

    /**
     * Sub-resources the page never needs to produce its text: trackers, ad networks, images,
     * media, fonts and style sheets. Scripts are always loaded, since both the site's reader and a
     * Cloudflare check depend on them.
     */
    fun isBlockedResource(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host != null && BLOCKED_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = uri.rawPath?.lowercase(Locale.ROOT) ?: return false
        val extension = path.substringAfterLast('/').substringAfterLast('.', "")
        return extension in BLOCKED_EXTENSIONS
    }

    private val BLOCKED_HOSTS = setOf(
        "google-analytics.com",
        "googletagmanager.com",
        "googlesyndication.com",
        "googleadservices.com",
        "doubleclick.net",
        "adtrafficquality.google",
        "fundingchoicesmessages.google.com",
        "sharethis.com",
        "facebook.net",
        "scorecardresearch.com",
        "quantserve.com",
        "amazon-adsystem.com",
        "adnxs.com",
        "a-ads.com",
        "popads.net",
        "disqus.com",
    )

    private val BLOCKED_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "gifv", "webp", "avif", "bmp", "ico", "svg",
        "mp4", "webm", "mkv", "mov", "avi", "flv", "mpg", "mpeg", "m3u8", "ts",
        "mp3", "ogg", "wav", "m4a", "aac",
        "woff", "woff2", "ttf", "otf", "eot",
        "css", "vtt", "srt",
    )

    /** Global set on the page a fetch is leaving, so a check that still reaches it is not fooled. */
    private const val LEFT_MARKER = "__nekoriFetchLeft"

    /**
     * Run on the current page before a new URL is loaded, and awaited: the page a check finds
     * marked is the one being left (the last chapter, which has text), not the one requested.
     */
    const val MARK_LEFT_SCRIPT = "window.$LEFT_MARKER = true; true"

    /**
     * Checked in the page until [isReady] accepts its answer. It reports facts only: the document's
     * load state and address, whether it is the page being left, whether it is a Cloudflare check
     * (one that passes on its own replaces itself with the real page, so waiting covers it), and,
     * when a selector is given, whether one of its matches has text or an image.
     */
    fun probeScript(waitForSelector: String?): String {
        val selector = waitForSelector?.takeIf { it.isNotBlank() }?.let(::jsString) ?: "null"
        return """
            (function() {
              try {
                var title = document.title || '';
                var facts = {
                  left: window.$LEFT_MARKER === true,
                  state: document.readyState,
                  url: String(location.href),
                  challenge: /^(just a moment|attention required|one more step|checking your browser)/i.test(title)
                    || !!document.querySelector('#challenge-form, #challenge-stage, #challenge-running, #cf-challenge-running, #cf-please-wait'),
                  content: false
                };
                var selector = $selector;
                if (selector) {
                  var matches = document.querySelectorAll(selector);
                  for (var i = 0; i < matches.length; i++) {
                    var match = matches[i];
                    if ((match.textContent || '').trim().length > 0
                      || match.tagName === 'IMG'
                      || match.querySelector('img, [role="img"]')) { facts.content = true; break; }
                  }
                }
                return JSON.stringify(facts);
              } catch (e) {
                return JSON.stringify({error: String(e && e.message || e)});
              }
            })();
        """.trimIndent()
    }

    /**
     * Whether a probe answer shows the requested page ready. Never the page being left or a blank
     * one, never a Cloudflare check. With a selector, its content is enough once the document is
     * parsed: a slow image, frame or script still loading does not hold the text back. Without
     * one, the document must have loaded completely.
     */
    fun isReady(facts: JsonObject?, waitsForSelector: Boolean): Boolean {
        if (facts == null) return false
        fun flag(key: String) = (facts[key] as? JsonPrimitive)?.contentOrNull == "true"
        val state = (facts["state"] as? JsonPrimitive)?.contentOrNull
        val url = (facts["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (flag("left") || flag("challenge")) return false
        if (url.isEmpty() || url.startsWith("about:")) return false
        return if (waitsForSelector) {
            (state == "interactive" || state == "complete") && flag("content")
        } else {
            state == "complete"
        }
    }

    const val EXTRACT_SCRIPT = """
        (function() {
          return JSON.stringify({
            url: window.location.href || '',
            title: document.title || '',
            html: document.documentElement ? document.documentElement.outerHTML : ''
          });
        })();
    """

    /** A JavaScript string literal for [value]. */
    fun jsString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                ' ' -> append("\\u2028")
                ' ' -> append("\\u2029")
                '<' -> append("\\u003c")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    /**
     * `evaluateJavascript` hands back the script's value encoded as JSON; the scripts here return a
     * JSON string, so the object is decoded twice. Anything unexpected is null.
     */
    fun decodeObject(evaluated: String): JsonObject? = runCatching {
        val inner = (Json.parseToJsonElement(evaluated) as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?: return null
        Json.parseToJsonElement(inner).jsonObject
    }.getOrNull()
}
