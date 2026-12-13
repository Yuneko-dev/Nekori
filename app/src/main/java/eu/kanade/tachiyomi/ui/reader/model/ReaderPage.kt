package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.model.Page
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    text: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl) {

    init {
        this.text = text
    }

    open lateinit var chapter: ReaderChapter

    /** Same source/session/settings snapshot that produced this page, independent of discarded HTML. */
    var sourceDocumentContext: JsSource.DocumentContext? = null
}
