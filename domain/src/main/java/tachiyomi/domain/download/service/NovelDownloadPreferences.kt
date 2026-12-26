package tachiyomi.domain.download.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Preferences for novel downloads and background job concurrency.
 */
@Inject
@SingleIn(AppScope::class)
class NovelDownloadPreferences(
    private val preferenceStore: PreferenceStore,
) {
    val downloadOnlyOverWifi: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_download_only_over_wifi_key",
        true,
    )

    val autoDownloadWhileReading: Preference<Int> = preferenceStore.getInt("auto_download_while_reading", 0)

    val removeAfterReadSlots: Preference<Int> = preferenceStore.getInt("remove_after_read_slots", -1)

    val removeAfterMarkedAsRead: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_remove_after_marked_as_read_key",
        false,
    )

    val removeBookmarkedChapters: Preference<Boolean> = preferenceStore.getBoolean("pref_remove_bookmarked", false)

    val removeExcludeCategories: Preference<Set<String>> = preferenceStore.getStringSet(
        REMOVE_EXCLUDE_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    val downloadNewChapters: Preference<Boolean> = preferenceStore.getBoolean("download_new", false)

    val downloadNewChapterCategories: Preference<Set<String>> = preferenceStore.getStringSet(
        DOWNLOAD_NEW_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    val downloadNewChapterCategoriesExclude: Preference<Set<String>> = preferenceStore.getStringSet(
        DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY,
        emptySet(),
    )

    val downloadNewUnreadChaptersOnly: Preference<Boolean> = preferenceStore.getBoolean(
        "download_new_unread_chapters_only",
        false,
    )

    /**
     * EPUB compression level (0-9). -1 = default, 0 = stored (no compression), 9 = max compression.
     */
    val epubCompressionLevel: Preference<Int> = preferenceStore.getInt("epub_compression_level", -1)

    /**
     * Skip source if details fetch failed X times consecutively
     * 0 implies disabled
     */
    fun skipSourceIfFailedXTimes() = preferenceStore.getInt(
        "novel_mass_import_skip_source_failures",
        0,
    )

    /**
     * Number of concurrent mass imports
     */
    fun parallelMassImport() = preferenceStore.getInt(
        "novel_parallel_mass_import",
        1, // Default 1
    )

    /**
     * When multiple files are picked for mass import, import each file as its own queue/batch
     * instead of concatenating them into a single batch.
     */
    fun massImportSeparateFilePerBatch() = preferenceStore.getBoolean(
        "novel_mass_import_separate_file_per_batch",
        false,
    )

    /**
     * Split the imported URLs by host so each domain becomes its own queue/batch. Streamed to
     * per-host temp files with a bounded number of open writers, so large files don't OOM.
     */
    fun massImportSplitByDomain() = preferenceStore.getBoolean(
        "novel_mass_import_split_by_domain",
        false,
    )

    /**
     * Maximum parallel downloads for novels (separate from manga)
     */
    fun parallelNovelDownloads() = preferenceStore.getInt(
        "novel_parallel_downloads",
        1, // Default to one concurrent download
    )

    /**
     * Download images from chapter HTML and embed them as base64
     */
    fun downloadChapterImages() = preferenceStore.getBoolean(
        "novel_download_chapter_images",
        true,
    )

    /**
     * Maximum image size in KB before compression (0 = no limit)
     */
    fun maxImageSizeKb() = preferenceStore.getInt(
        "novel_max_image_size_kb",
        500, // Default 500KB
    )

    /**
     * Image compression quality (1-100)
     */
    fun imageCompressionQuality() = preferenceStore.getInt(
        "novel_image_compression_quality",
        80,
    )

    /**
     * Resume download queue when new chapters are added while paused
     */
    fun resumeQueueOnNewChapters() = preferenceStore.getBoolean(
        "novel_resume_queue_on_new_chapters",
        false,
    )

    /**
     * ZIP compression level for novel chapter archives (.zip format).
     * Novels are saved as .zip files; older downloads may be in .cbz format which is still supported.
     * 0 = store (no compression), 1-9 = deflate levels.
     */
    fun zipCompressionLevel() = preferenceStore.getInt(
        "novel_zip_compression_level",
        0, // Default to store for backwards compatibility
    )

    companion object {
        private const val REMOVE_EXCLUDE_CATEGORIES_PREF_KEY = "remove_exclude_categories"
        private const val DOWNLOAD_NEW_CATEGORIES_PREF_KEY = "download_new_categories"
        private const val DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY = "download_new_categories_exclude"

        val categoryPreferenceKeys = setOf(
            REMOVE_EXCLUDE_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY,
        )
    }
}
