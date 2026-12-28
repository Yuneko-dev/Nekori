package eu.kanade.presentation.webview

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.util.system.setUserAgent
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/** Per-window identity and layout policy. This class never navigates or reloads a document. */
class BrowserUserAgent(private val webView: WebView, private val configuredUserAgent: String) {
    private val configuredMetadata: UserAgentMetadata?
    private var desktopMode: Boolean? = null
    private var viewportScript: ScriptHandler? = null

    init {
        webView.setUserAgent(configuredUserAgent)
        configuredMetadata = if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            runCatching { WebSettingsCompat.getUserAgentMetadata(webView.settings) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Failed to read browser user agent metadata" } }
                .getOrNull()
        } else {
            null
        }
    }

    /**
     * Apply before the first load or popup handoff. The returned value must also be used in request
     * headers. To change mode, stop any in-flight load first, apply, then explicitly GET the current
     * URL once; WebView.reload() could resubmit the current document's POST.
     */
    fun apply(desktopMode: Boolean): String {
        val userAgent = browserUserAgent(configuredUserAgent, desktopMode)
        if (this.desktopMode == desktopMode) return userAgent

        webView.setUserAgent(userAgent)
        configuredMetadata?.let { metadata ->
            runCatching {
                val effectiveMetadata = if (desktopMode) {
                    UserAgentMetadata.Builder(metadata)
                        .setMobile(false)
                        .setPlatform("Linux")
                        .setPlatformVersion("")
                        .setArchitecture("x86")
                        .setBitness(64)
                        .setModel("")
                        .setWow64(false)
                        .apply {
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
                                setFormFactors(listOf(UserAgentMetadata.FORM_FACTOR_DESKTOP))
                            }
                        }
                        .build()
                } else {
                    metadata
                }
                WebSettingsCompat.setUserAgentMetadata(webView.settings, effectiveMetadata)
            }.onFailure { logcat(LogPriority.ERROR, it) { "Failed to set browser user agent metadata" } }
        }

        viewportScript?.remove()
        viewportScript = if (desktopMode && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, DESKTOP_VIEWPORT_SCRIPT, setOf("*"))
        } else {
            null
        }
        this.desktopMode = desktopMode
        return userAgent
    }

    fun close() {
        viewportScript?.remove()
        viewportScript = null
    }
}

internal fun browserUserAgent(configuredUserAgent: String, desktopMode: Boolean): String {
    if (!desktopMode) return configuredUserAgent
    return configuredUserAgent
        .replace(PLATFORM_COMMENT, "Mozilla/5.0 (X11; Linux x86_64)")
        .replace(MOBILE_TOKEN, "")
        .replace(WEBVIEW_VERSION_TOKEN, "")
}

private val PLATFORM_COMMENT = """Mozilla/5\.0\s*\([^)]*\)""".toRegex()
private val MOBILE_TOKEN = """\s+Mobile(?=\s|$)""".toRegex()
private val WEBVIEW_VERSION_TOKEN = """\s+Version/4\.0(?=\s|$)""".toRegex()

// Wide viewport alone still honors width=device-width. Override the main document's viewport,
// including viewport tags inserted or changed by page scripts, without changing nested frames.
// Overview mode and the existing zoom settings continue to control scaling and user zoom.
private const val DESKTOP_VIEWPORT_SCRIPT = """
    (() => {
      if (window !== window.top) return;
      const content = 'width=980';
      const update = () => {
        if (!document.head) return;
        let viewports = Array.from(document.querySelectorAll('meta'))
          .filter(meta => meta.name.toLowerCase() === 'viewport');
        if (!viewports.length) {
          const viewport = document.createElement('meta');
          viewport.name = 'viewport';
          document.head.appendChild(viewport);
          viewports = [viewport];
        }
        for (const viewport of viewports) {
          if (viewport.content !== content) viewport.content = content;
        }
      };
      new MutationObserver(update).observe(document, {
        subtree: true, childList: true, attributes: true, attributeFilter: ['name', 'content']
      });
      update();
    })();
"""
