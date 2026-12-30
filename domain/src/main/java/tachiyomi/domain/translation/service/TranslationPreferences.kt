package tachiyomi.domain.translation.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.model.NovelGuidelinesAssignments
import tachiyomi.domain.translation.model.TranslationEngineId
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.UserGuidelines

/**
 * Preferences for translation services.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {
    /**
     * Whether translation is enabled.
     */
    fun translationEnabled() = preferenceStore.getBoolean(
        "translation_enabled",
        false,
    )

    /** The engine [purpose] translates with. */
    fun engineId(purpose: TranslationPurpose) = preferenceStore.getString(
        "translation_engine_${purpose.key}",
        TranslationEngineId.GOOGLE_FREE.key,
    )

    /**
     * Which provider and guidelines each AI task runs with. Blank means "the first provider" and
     * "no guidelines", so a fresh install with one provider works before the user picks anything.
     */
    fun translationProviderId() = preferenceStore.getString("translation_ai_provider", "")

    fun translationGuidelinesId() = preferenceStore.getString("translation_ai_guidelines", "")

    fun chapterSummaryProviderId() = preferenceStore.getString("chapter_summary_ai_provider", "")

    fun chapterSummaryGuidelinesId() = preferenceStore.getString("chapter_summary_ai_guidelines", "")

    fun librarySortProviderId() = preferenceStore.getString("library_sort_ai_provider", "")

    fun librarySortGuidelinesId() = preferenceStore.getString("library_sort_ai_guidelines", "")

    fun librarySortStructuredOutput() = preferenceStore.getBoolean("library_sort_structured_output", true)

    fun aiProvidersJson() = preferenceStore.getString(PROVIDERS_KEY, "[]")

    fun aiProviderApiKey(providerId: String) = preferenceStore.getString(
        Preference.privateKey("$PROVIDER_KEY_PREFIX$providerId"),
        "",
    )

    /** Serialized [tachiyomi.domain.translation.model.UserGuidelines] list. The key predates the
     *  rename from "system prompt" and must stay, or every existing install loses its guidelines. */
    fun userGuidelinesJson() = preferenceStore.getString(
        UserGuidelines.PREFERENCE_KEY,
        """[{"id":"${UserGuidelines.DEFAULT_ID}","name":"Default","guidelines":""}]""",
    )

    fun novelGuidelinesJson() = preferenceStore.getString(NovelGuidelinesAssignments.PREFERENCE_KEY, "[]")

    fun structuredOutput() = preferenceStore.getBoolean("translation_structured_output", true)

    fun requestRetryCount() = preferenceStore.getInt("translation_request_retry_count", 2)

    /**
     * Requests per minute allowed to an AI provider, applied before a request is issued so it covers
     * every AI task rather than one of them. 0 means the provider imposes the only limit.
     */
    fun aiRpmLimit() = preferenceStore.getInt("ai_rpm_limit", 0)

    /**
     * Source language code for translation.
     */
    fun sourceLanguage() = preferenceStore.getString(
        "translation_source_language",
        "auto",
    )

    /**
     * Target language code for translation.
     */
    fun targetLanguage() = preferenceStore.getString(
        "translation_target_language",
        "en",
    )

    /**
     * Delay between translation requests in milliseconds (for rate-limited engines).
     */
    fun rateLimitDelayMs() = preferenceStore.getInt(
        "translation_rate_limit_delay",
        3000, // 3 seconds default
    )

    /**
     * Whether to auto-download chapters before translating.
     */
    fun autoDownloadBeforeTranslate() = preferenceStore.getBoolean(
        "translation_auto_download",
        true,
    )

    fun removeAfterMarkedAsRead() = preferenceStore.getBoolean(
        "translation_remove_after_marked_as_read",
        true,
    )

    /**
     * Whether to auto-translate downloaded chapters.
     */
    fun autoTranslateDownloads() = preferenceStore.getBoolean(
        "translation_auto_translate_downloads",
        false,
    )

    /**
     * Whether the chapter after the one being read is translated in the background.
     *
     * Off by default: it spends provider quota on a chapter the reader may never open.
     */
    fun autoTranslateNextChapter() = preferenceStore.getBoolean(
        "translation_auto_translate_next_chapter",
        false,
    )

    /**
     * Smart auto-translate: skip translation if detected language matches target.
     * Consolidated from ReaderPreferences.autoTranslate (pref_auto_translate).
     */
    fun smartAutoTranslate() = preferenceStore.getBoolean(
        "pref_auto_translate",
        false,
    )

    /** Maximum chapter chunks translated concurrently. */
    fun maxParallelTranslations() = preferenceStore.getInt(
        "translation_max_parallel",
        3,
    )

    /**
     * LibreTranslate server URL.
     */
    fun libreTranslateUrl() = preferenceStore.getString(
        LIBRETRANSLATE_URL,
        "https://libretranslate.com/translate",
    )

    /**
     * LibreTranslate API key (optional).
     */
    fun libreTranslateApiKey() = preferenceStore.getString(
        Preference.privateKey(LIBRETRANSLATE_KEY),
        "",
    )

    /**
     * DeepL API key.
     */
    fun deepLApiKey() = preferenceStore.getString(
        Preference.privateKey(DEEPL_KEY),
        "",
    )

    /**
     * Google Cloud Translation API key.
     */
    fun googleApiKey() = preferenceStore.getString(
        Preference.privateKey(GOOGLE_KEY),
        "",
    )

    /**
     * Translation request timeout in milliseconds.
     * Default is 2 minutes (120000ms).
     */
    fun translationTimeoutMs() = preferenceStore.getLong(
        "translation_timeout_ms",
        120000L, // 2 minutes default
    )

    /**
     * Whether to replace the manga title with the translated title.
     * When enabled, the original title is saved to alternative_titles.
     */
    fun replaceTitle() = preferenceStore.getBoolean(
        "translation_replace_title",
        false,
    )

    /**
     * Whether to translate tags and merge with original tags.
     */
    fun translateTags() = preferenceStore.getBoolean(
        "translation_translate_tags",
        false,
    )

    /**
     * Whether to replace original tags with translated tags instead of merging.
     * When false, translated tags are added to original tags.
     * When true, translated tags replace original tags.
     */
    fun replaceTagsInsteadOfMerge() = preferenceStore.getBoolean(
        "translation_replace_tags",
        false,
    )

    /**
     * Whether to save translated titles to alternative_titles.
     * Useful for keeping track of both original and translated titles.
     */
    fun saveTranslatedTitleAsAlternative() = preferenceStore.getBoolean(
        "translation_save_title_as_alternative",
        true,
    )

    fun saveMetadataDescriptionToNotes() = preferenceStore.getBoolean("translation_metadata_description_notes", true)

    fun saveMetadataTagsToNotes() = preferenceStore.getBoolean("translation_metadata_tags_notes", false)

    fun saveMetadataGenres() = preferenceStore.getBoolean("translation_metadata_save_genres", true)

    /** Whether LLM chapter translation is split into multiple requests. */
    fun splitLargeChapters() = preferenceStore.getBoolean(
        "translation_split_large_chapters",
        true,
    )

    /** `words` or `paragraphs`; only used when LLM chapter splitting is enabled. */
    fun translationChunkMode() = preferenceStore.getString(
        "translation_chunk_mode",
        "words",
    )

    fun translationChunkWordLimit() = preferenceStore.getInt(
        "translation_chunk_word_limit",
        2_000,
    )

    /** Maximum paragraphs per batch for paragraph mode and non-LLM engines. */
    fun translationChunkSize() = preferenceStore.getInt(
        "translation_chunk_size",
        50,
    )

    /**
     * Whether to send previous translated paragraphs as context to LLM engines.
     * This improves translation consistency across chunks by giving the LLM
     * context from the end of the previous chunk.
     *
     * Off by default: it only has an effect once a chapter is split, and it costs the whole
     * chapter its parallelism, because a chunk cannot start until the one before it has been
     * translated. Consistency across a chunk seam is worth turning on for, not worth paying for
     * by default.
     */
    fun contextualAnchoringEnabled() = preferenceStore.getBoolean(
        "translation_contextual_anchoring_enabled",
        false,
    )

    /**
     * Number of paragraphs from the end of the previous chunk to send as context.
     * Only applies when contextual anchoring is enabled and the engine is an LLM.
     */
    fun contextualAnchoringParagraphs() = preferenceStore.getInt(
        "translation_contextual_anchoring_paragraphs",
        2,
    )

    companion object {
        private const val PROVIDERS_KEY = "translation_ai_providers"
        private const val PROVIDER_KEY_PREFIX = "translation_ai_provider_key_"
        private const val LIBRETRANSLATE_URL = "translation_libretranslate_url"
        private const val LIBRETRANSLATE_KEY = "translation_libretranslate_api_key"
        private const val DEEPL_KEY = "translation_deepl_api_key"
        private const val GOOGLE_KEY = "translation_google_api_key"

        // Plain legacy keys can survive a restore; provider definitions may contain auth headers or token URLs.
        private val secretKeys = setOf(
            PROVIDERS_KEY, LIBRETRANSLATE_URL, LIBRETRANSLATE_KEY, DEEPL_KEY, GOOGLE_KEY,
            "translation_openai_api_key", "translation_nvidia_nim_base_url", "translation_nvidia_nim_api_key",
            "translation_deepseek_api_key", "translation_systran_api_key", "translation_ollama_url",
            "translation_custom_http_url", "translation_custom_http_api_key", "translation_custom_http_headers",
            "translation_custom_http_request_template", "translation_gemini_api_key",
        )

        fun isSecretKey(key: String): Boolean =
            key.removePrefix(Preference.privateKey("")) in secretKeys ||
                key.startsWith(Preference.privateKey(PROVIDER_KEY_PREFIX))
    }
}
