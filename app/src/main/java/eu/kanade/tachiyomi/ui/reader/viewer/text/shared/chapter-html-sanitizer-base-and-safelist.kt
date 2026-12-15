@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import mihon.core.archive.HtmlAssetRewriter
import mihon.core.archive.LAZY_SRC_ATTRIBUTES
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import mihon.core.archive.isPlaceholderSrc
import mihon.core.archive.lazyImageSource
import mihon.core.archive.srcsetCandidates
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Attribute
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.safety.Safelist

internal object ChapterHtmlBaseAndSafelist {
    private const val PLACEHOLDER_BASE = "https://chapter.nekori.invalid/"

    // Lazy loaders copy data-src/data-srcset into place later, after <base> is gone.
    private val baseResolvedAttributes = listOf("src", "href", "xlink:href", "poster") + LAZY_SRC_ATTRIBUTES
    private val srcsetAttributes = listOf("srcset", "data-srcset")
    private val baseResolvedSelector = (baseResolvedAttributes + srcsetAttributes).joinToString { "[$it]" }
    private val schemePrefix = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val mediaProtocols = arrayOf("http", "https", "data", "tsundoku-novel-image")

    // <base> is dropped so a chapter can't repoint the reader's own URLs, but the chapter's relative
    // links and media were written against it, so they are made absolute first.
    fun resolveAgainstBase(root: Element): Boolean {
        val href = root.selectFirst("base[href]")?.attr("href")?.trim().orEmpty()
        // HttpUrl resolves RFC 3986 style, so "?page=2" keeps the base document; java.net drops it.
        val base = href.toHttpUrlOrNull() ?: return false
        fun resolve(value: String): String? {
            if (value.isEmpty() || value.startsWith("#") || schemePrefix.containsMatchIn(value)) return null
            return base.resolve(value)?.toString()
        }
        var resolved = false
        for (element in root.select(baseResolvedSelector)) {
            for (key in baseResolvedAttributes) {
                val absolute = resolve(element.attr(key).trim()) ?: continue
                element.attr(key, absolute)
                resolved = true
            }
            for (key in srcsetAttributes) {
                val value = element.attr(key).trim()
                if (value.isEmpty()) continue
                var changed = false
                val rewritten = srcsetCandidates(value).joinToString(", ") { (rawUrl, descriptor) ->
                    val url = resolve(rawUrl)?.also { changed = true } ?: rawUrl
                    if (descriptor != null) "$url $descriptor" else url
                }
                if (changed) {
                    element.attr(key, rewritten)
                    resolved = true
                }
            }
        }
        return resolved
    }

    internal fun promoteLazySource(img: Element): Boolean {
        val lazy = lazyImageSource(img::attr)
        val lazySet = img.attr("data-srcset").trim()
        var changed = false
        if (lazy != null && lazy != img.attr("src") && isPlaceholderSrc(img.attr("src"))) {
            img.attr("src", lazy)
            changed = true
        }
        // A download saves one size in src; the web sizes would win over it and fail offline.
        val onlySrcSaved = NOVEL_IMAGE_SCHEME !in lazySet &&
            (img.attr("src").startsWith(NOVEL_IMAGE_SCHEME) || img.hasAttr(HtmlAssetRewriter.ORIGINAL_SRC_ATTR))
        // Blank, or the transparent data: image some lazy loaders leave there.
        val placeholderSet = srcsetCandidates(img.attr("srcset")).all { it.first.startsWith("data:", true) }
        val newSet = if (onlySrcSaved) "" else lazySet
        val isLazy = lazy != null || lazySet.isNotEmpty() || onlySrcSaved
        if (isLazy && placeholderSet && img.attr("srcset") != newSet) {
            if (newSet.isEmpty()) img.removeAttr("srcset") else img.attr("srcset", newSet)
            changed = true
        }
        return changed
    }

    // Relative links only survive cleaning when resolvable, so clean against a placeholder base;
    // preserveRelativeLinks keeps them relative in the output.
    fun cleanWithSafelist(html: String, keepCss: Boolean, blockMedia: Boolean): String =
        Jsoup.clean(
            html,
            PLACEHOLDER_BASE,
            fallbackSafelist(keepCss, blockMedia),
            Document.OutputSettings().prettyPrint(false),
        )

    private fun fallbackSafelist(keepCss: Boolean, blockMedia: Boolean): Safelist =
        DataAttributeSafelist()
            .preserveRelativeLinks(true)
            .addTags(
                "hr", "s", "del", "ins", "mark", "ruby", "rt", "rp", "section", "article", "aside",
                "header", "footer", "figure", "figcaption", "center",
                "video", "audio", "source", "track", "picture", "meta",
            )
            .addAttributes(":all", "class", "id", "dir", "lang", "title")
            .addAttributes("meta", "name", "content")
            .addAttributes("video", "src", "poster", "controls", "loop", "muted", "width", "height", "preload")
            .addAttributes("audio", "src", "controls", "loop", "muted", "preload")
            .addAttributes("source", "src", "srcset", "type", "media", "sizes")
            .addAttributes("track", "src", "kind", "srclang", "label", "default")
            .addAttributes("img", "srcset", "sizes", "loading")
            .addProtocols("img", "src", *mediaProtocols)
            .addProtocols("video", "src", *mediaProtocols)
            .addProtocols("video", "poster", *mediaProtocols)
            .addProtocols("audio", "src", *mediaProtocols)
            .addProtocols("source", "src", *mediaProtocols)
            .addProtocols("track", "src", *mediaProtocols)
            .apply {
                if (keepCss) {
                    addTags("style")
                    addAttributes(":all", "style")
                }
                if (blockMedia) removeTags("img", "video", "audio", "source", "track", "picture")
            }

    // data-* attributes carry lazy-load sources and reader state; their names can't be listed upfront.
    private class DataAttributeSafelist : Safelist(relaxed()) {
        override fun isSafeAttribute(tagName: String, el: Element, attr: Attribute): Boolean {
            if (super.isSafeAttribute(tagName, el, attr)) return true
            if (!attr.key.startsWith("data-")) return false
            val normalized = attr.value.filterNot { it.isWhitespace() || it.isISOControl() }.lowercase()
            return !normalized.contains("javascript:") && !normalized.contains("vbscript:")
        }
    }
}
