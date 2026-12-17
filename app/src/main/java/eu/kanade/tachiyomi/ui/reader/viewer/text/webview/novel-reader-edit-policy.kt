@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import tachiyomi.i18n.novel.TDMR

internal fun novelEditBlockedReason(
    isError: Boolean,
    isReady: Boolean,
    hasChapter: Boolean,
    workContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
    isCheckpoint: Boolean = false,
    isVideo: Boolean = false,
    hasLocalVideo: Boolean = false,
    hasDocumentProducer: Boolean = false,
): StringResource? = when {
    isError -> TDMR.strings.error_cant_edit_error_page
    !isReady -> TDMR.strings.error_cant_edit_while_loading
    !hasChapter ||
        !ContentTypeCapabilities.allowsEditChapter(workContentType) ||
        isVideo ||
        hasLocalVideo ||
        isCheckpoint ||
        hasDocumentProducer -> TDMR.strings.error_cant_edit_no_chapter
    else -> null
}

internal fun shouldRetryFromSource(page: Page?): Boolean = page?.status == Page.State.Ready && page.text.isNullOrBlank()
