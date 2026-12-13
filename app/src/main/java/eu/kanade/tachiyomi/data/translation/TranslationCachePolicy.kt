package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.source.model.ChapterContent
import tachiyomi.domain.translation.model.TranslatedChapter

/**
 * Pure decision helpers for the translation cache. Extracted out of [TranslationService]
 * so the policy is unit-testable without standing up the full service + its dependencies.
 *
 * For cacheable chapters, once a translation exists for a target language, neither the
 * auto-enqueue path nor the inline translate path may hit the translation API. Re-translation
 * is only allowed via an explicit `forceRetranslate=true` request. Source no-cache/checkpoint
 * policy takes precedence over both reading and writing the translation cache.
 */
object TranslationCachePolicy {

    fun canPersist(content: ChapterContent): Boolean = !content.noCache && !content.isCheckpoint

    /**
     * @return true when the inline [TranslationService.translateChapterContent] call must
     * return the cached translation instead of calling the API.
     */
    fun shouldServeCached(cached: TranslatedChapter?, forceRetranslate: Boolean = false): Boolean =
        cached != null && !forceRetranslate

    /**
     * @return true when the reader's auto-enqueue path should skip enqueuing a translation
     * job because one is already cached for the requested target language.
     */
    fun shouldSkipAutoEnqueue(cached: TranslatedChapter?): Boolean = cached != null
}
