package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.Source
import kotlinx.serialization.json.JsonObject
import tachiyomi.source.local.isLocal
import tachiyomi.source.model.SourceMetadata

/**
 * Single Source of Truth for Model X content-type capability rules (O(1), zero-allocation).
 *
 * Separates work-level 2-class rules (`novel` vs non-novel) from chapter-level 4-class rules
 * (`novel`, `mixed`, `image`, `video`) and mirrors the NekoriAPI 3-tier narrowing hierarchy.
 */
object ContentTypeCapabilities {
    const val CONTENT_TYPE_NOVEL = "novel"
    const val CONTENT_TYPE_MIXED = "mixed"
    const val CONTENT_TYPE_IMAGE = "image"
    const val CONTENT_TYPE_VIDEO = "video"

    val VALID_CONTENT_TYPES: Set<String> = setOf(
        CONTENT_TYPE_NOVEL,
        CONTENT_TYPE_MIXED,
        CONTENT_TYPE_IMAGE,
        CONTENT_TYPE_VIDEO,
    )

    fun resolvePluginContentType(source: Source?): String =
        (source as? JsSource)?.defaultContentType ?: CONTENT_TYPE_NOVEL

    fun resolveWorkContentType(source: Source?, workMemo: JsonObject?): String =
        resolveWorkContentType(
            pluginDefaultContentType = (source as? JsSource)?.defaultContentType,
            isLocal = source?.isLocal() == true,
            workMemo = workMemo,
        )

    fun resolveWorkContentType(
        pluginDefaultContentType: String?,
        isLocal: Boolean,
        workMemo: JsonObject?,
    ): String {
        if (isLocal) return CONTENT_TYPE_NOVEL
        if (pluginDefaultContentType != null && pluginDefaultContentType != CONTENT_TYPE_MIXED) {
            return pluginDefaultContentType
        }
        val memoType = workMemo?.let(SourceMetadata::workContentType)
        return memoType ?: pluginDefaultContentType ?: CONTENT_TYPE_NOVEL
    }

    fun isNovelWork(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    // Work-level 2-class rules (O(1))

    fun allowsInfiniteScroll(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsAutoScroll(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsEditChapter(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsEpubExport(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsWordCount(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsCrossChapterSearch(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    fun allowsBatchTranslate(workContentType: String): Boolean = workContentType == CONTENT_TYPE_NOVEL

    // Chapter-level 4-class rules (O(1))

    fun allowsPagination(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsShortChapterMarkRead(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsProgressSlider(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsVolumeKeyNavigation(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsScrollProgressEvents(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsScrollToTop(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsSwipeNavigation(chapterContentType: String): Boolean = chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsAutoDownloadWhileReading(workContentType: String, chapterContentType: String): Boolean =
        workContentType != CONTENT_TYPE_VIDEO &&
            workContentType != CONTENT_TYPE_MIXED &&
            chapterContentType != CONTENT_TYPE_VIDEO

    fun allowsTts(chapterContentType: String): Boolean = chapterContentType == CONTENT_TYPE_NOVEL

    fun allowsQuotes(chapterContentType: String): Boolean = chapterContentType == CONTENT_TYPE_NOVEL

    fun allowsNovelTextTransforms(chapterContentType: String): Boolean = chapterContentType == CONTENT_TYPE_NOVEL

    fun allowsChapterTranslate(chapterContentType: String): Boolean =
        chapterContentType == CONTENT_TYPE_NOVEL || chapterContentType == CONTENT_TYPE_MIXED

    fun allowsSummary(chapterContentType: String): Boolean =
        chapterContentType == CONTENT_TYPE_NOVEL || chapterContentType == CONTENT_TYPE_MIXED

    fun allowsFindInChapter(chapterContentType: String): Boolean =
        chapterContentType == CONTENT_TYPE_NOVEL || chapterContentType == CONTENT_TYPE_MIXED

    // 3-tier validation helpers matching NekoriAPI

    fun isAllowedWorkContentType(value: String, pluginDefault: String): Boolean {
        if (value !in VALID_CONTENT_TYPES) return false
        return if (pluginDefault == CONTENT_TYPE_MIXED) true else value == pluginDefault
    }

    fun isAllowedChapterContentType(
        value: String,
        pluginDefault: String,
        knownWorkType: String? = null,
    ): Boolean {
        if (value !in VALID_CONTENT_TYPES) return false
        if (pluginDefault != CONTENT_TYPE_MIXED) return value == pluginDefault
        return when (knownWorkType) {
            null -> true
            CONTENT_TYPE_MIXED -> value != CONTENT_TYPE_NOVEL
            else -> value == knownWorkType
        }
    }
}
