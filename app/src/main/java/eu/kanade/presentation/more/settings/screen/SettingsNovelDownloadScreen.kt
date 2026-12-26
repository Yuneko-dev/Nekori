package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.util.fastMap
import eu.kanade.presentation.category.visualName
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.widget.TriStateListDialog
import mihon.app.di.appGraph
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

object SettingsNovelDownloadScreen : SearchableSettings {

    @Suppress("unused")
    private fun readResolve(): Any = this

    override val supportsReset: Boolean get() = true

    @Composable
    override fun getAdditionalResetPreferences(): List<tachiyomi.core.common.preference.Preference<*>> {
        val context = LocalContext.current
        val prefs = remember(context) { context.appGraph.novelDownloadPreferences }
        return listOf(
            prefs.parallelNovelDownloads(),
            prefs.maxImageSizeKb(),
            prefs.imageCompressionQuality(),
        )
    }

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_downloads

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val novelDownloadPreferences = remember(context) { context.appGraph.novelDownloadPreferences }
        val getCategories = remember(context) { context.appGraph.getCategories }
        val categories by getCategories.subscribe().collectAsState(initial = emptyList())
        val novelCategories = categories.filter { it.contentType != Category.CONTENT_TYPE_MANGA }

        return listOf(
            Preference.PreferenceItem.SwitchPreference(
                preference = novelDownloadPreferences.downloadOnlyOverWifi,
                title = stringResource(MR.strings.connected_to_wifi),
            ),
            getDownloadSettingsGroup(novelDownloadPreferences),
            getImageEmbeddingGroup(novelDownloadPreferences),
            getDeleteChaptersGroup(novelDownloadPreferences, novelCategories),
            getAutoDownloadGroup(novelDownloadPreferences, novelCategories),
            getDownloadAheadGroup(novelDownloadPreferences),
        )
    }

    @Composable
    private fun getDeleteChaptersGroup(
        downloadPreferences: NovelDownloadPreferences,
        categories: List<Category>,
    ) = Preference.PreferenceGroup(
        title = stringResource(MR.strings.pref_category_delete_chapters),
        preferenceItems = listOf(
            Preference.PreferenceItem.SwitchPreference(
                preference = downloadPreferences.removeAfterMarkedAsRead,
                title = stringResource(MR.strings.pref_remove_after_marked_as_read),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = downloadPreferences.removeAfterReadSlots,
                entries = mapOf(
                    -1 to stringResource(MR.strings.disabled),
                    0 to stringResource(MR.strings.last_read_chapter),
                    1 to stringResource(MR.strings.second_to_last),
                    2 to stringResource(MR.strings.third_to_last),
                    3 to stringResource(MR.strings.fourth_to_last),
                    4 to stringResource(MR.strings.fifth_to_last),
                ),
                title = stringResource(MR.strings.pref_remove_after_read),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = downloadPreferences.removeBookmarkedChapters,
                title = stringResource(MR.strings.pref_remove_bookmarked_chapters),
            ),
            Preference.PreferenceItem.MultiSelectListPreference(
                preference = downloadPreferences.removeExcludeCategories,
                entries = categories.associate { it.id.toString() to it.visualName },
                title = stringResource(MR.strings.pref_remove_exclude_categories),
            ),
        ),
    )

    @Composable
    private fun getAutoDownloadGroup(
        downloadPreferences: NovelDownloadPreferences,
        categories: List<Category>,
    ): Preference.PreferenceGroup {
        val enabled by downloadPreferences.downloadNewChapters.collectAsState()
        val included by downloadPreferences.downloadNewChapterCategories.collectAsState()
        val excluded by downloadPreferences.downloadNewChapterCategoriesExclude.collectAsState()
        var showDialog by rememberSaveable { mutableStateOf(false) }

        if (showDialog) {
            TriStateListDialog(
                title = stringResource(MR.strings.categories),
                message = stringResource(MR.strings.pref_download_new_categories_details),
                items = categories,
                initialChecked = included.mapNotNull { id -> categories.find { it.id.toString() == id } },
                initialInversed = excluded.mapNotNull { id -> categories.find { it.id.toString() == id } },
                itemLabel = { it.visualName },
                onDismissRequest = { showDialog = false },
                onValueChanged = { newIncluded, newExcluded ->
                    downloadPreferences.downloadNewChapterCategories.set(
                        newIncluded.fastMap { it.id.toString() }.toSet(),
                    )
                    downloadPreferences.downloadNewChapterCategoriesExclude.set(
                        newExcluded.fastMap { it.id.toString() }.toSet(),
                    )
                    showDialog = false
                },
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_category_auto_download),
            preferenceItems = listOf(
                Preference.PreferenceItem.SwitchPreference(
                    preference = downloadPreferences.downloadNewChapters,
                    title = stringResource(MR.strings.pref_download_new),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = downloadPreferences.downloadNewUnreadChaptersOnly,
                    title = stringResource(MR.strings.pref_download_new_unread_chapters_only),
                    enabled = enabled,
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.categories),
                    subtitle = getCategoriesLabel(categories, included, excluded),
                    enabled = enabled,
                    onClick = { showDialog = true },
                ),
            ),
        )
    }

    @Composable
    private fun getDownloadAheadGroup(
        downloadPreferences: NovelDownloadPreferences,
    ) = Preference.PreferenceGroup(
        title = stringResource(MR.strings.download_ahead),
        preferenceItems = listOf(
            Preference.PreferenceItem.ListPreference(
                preference = downloadPreferences.autoDownloadWhileReading,
                entries = listOf(0, 2, 3, 5, 10).associateWith {
                    if (it == 0) {
                        stringResource(MR.strings.disabled)
                    } else {
                        pluralStringResource(MR.plurals.next_unread_chapters, count = it, it)
                    }
                },
                title = stringResource(MR.strings.auto_download_while_reading),
            ),
            Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.download_ahead_info)),
        ),
    )

    @Composable
    private fun getDownloadSettingsGroup(
        prefs: NovelDownloadPreferences,
    ): Preference.PreferenceGroup {
        val parallelDownloads = prefs.parallelNovelDownloads().collectAsState().value
        val compressionLevel = prefs.zipCompressionLevel().collectAsState().value
        val epubCompressionLevel = prefs.epubCompressionLevel.collectAsState().value

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_category_downloads),
            preferenceItems = listOf(
                Preference.PreferenceItem.SliderPreference(
                    value = parallelDownloads,
                    valueRange = 1..50,
                    title = stringResource(TDMR.strings.pref_novel_parallel_downloads),
                    onValueChanged = { prefs.parallelNovelDownloads().set(it) },
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = prefs.resumeQueueOnNewChapters(),
                    title = stringResource(TDMR.strings.pref_novel_resume_queue_on_new),
                    subtitle = stringResource(TDMR.strings.pref_novel_resume_queue_on_new_summary),
                ),
                Preference.PreferenceItem.SliderPreference(
                    value = compressionLevel,
                    valueRange = 0..9,
                    title = stringResource(TDMR.strings.pref_novel_compression_level),
                    subtitle = stringResource(TDMR.strings.pref_novel_compression_level_summary),
                    valueString = if (compressionLevel == 0) {
                        stringResource(MR.strings.action_save) + " (store)"
                    } else {
                        stringResource(TDMR.strings.pref_novel_deflate_level, compressionLevel)
                    },
                    onValueChanged = { prefs.zipCompressionLevel().set(it) },
                ),
                Preference.PreferenceItem.SliderPreference(
                    value = epubCompressionLevel + 1,
                    valueRange = 0..10,
                    title = stringResource(TDMR.strings.pref_epub_compression_level),
                    subtitle = when (epubCompressionLevel) {
                        -1 -> stringResource(TDMR.strings.pref_epub_compression_default)
                        0 -> stringResource(TDMR.strings.pref_epub_compression_none)
                        in 1..3 -> stringResource(TDMR.strings.pref_epub_compression_low)
                        in 4..6 -> stringResource(TDMR.strings.pref_epub_compression_medium)
                        in 7..9 -> stringResource(TDMR.strings.pref_epub_compression_high)
                        else -> stringResource(TDMR.strings.pref_epub_compression_level_label, epubCompressionLevel)
                    },
                    valueString = if (epubCompressionLevel == -1) {
                        stringResource(MR.strings.label_default)
                    } else {
                        "$epubCompressionLevel"
                    },
                    onValueChanged = { prefs.epubCompressionLevel.set(it - 1) },
                ),
            ),
        )
    }

    @Composable
    private fun getImageEmbeddingGroup(
        prefs: NovelDownloadPreferences,
    ): Preference.PreferenceGroup {
        val enabled = prefs.downloadChapterImages().collectAsState().value
        val maxSizeKb = prefs.maxImageSizeKb().collectAsState().value
        val compressionQuality = prefs.imageCompressionQuality().collectAsState().value

        return Preference.PreferenceGroup(
            title = stringResource(TDMR.strings.pref_category_novel_images),
            preferenceItems = listOf(
                Preference.PreferenceItem.SwitchPreference(
                    preference = prefs.downloadChapterImages(),
                    title = stringResource(TDMR.strings.pref_novel_download_images),
                    subtitle = stringResource(TDMR.strings.pref_novel_download_images_summary),
                ),
                Preference.PreferenceItem.SliderPreference(
                    value = maxSizeKb,
                    valueRange = 0..2000 step 100,
                    title = stringResource(TDMR.strings.pref_novel_max_image_size),
                    subtitle = stringResource(TDMR.strings.pref_novel_max_image_size_summary),
                    valueString = if (maxSizeKb == 0) stringResource(TDMR.strings.no_limit) else "${maxSizeKb}KB",
                    onValueChanged = { prefs.maxImageSizeKb().set(it) },
                    enabled = enabled,
                ),
                Preference.PreferenceItem.SliderPreference(
                    value = compressionQuality,
                    valueRange = 10..100 step 5,
                    title = stringResource(TDMR.strings.pref_novel_image_quality),
                    subtitle = stringResource(TDMR.strings.pref_novel_image_quality_summary),
                    valueString = "$compressionQuality%",
                    onValueChanged = { prefs.imageCompressionQuality().set(it) },
                    enabled = enabled,
                ),
            ),
        )
    }
}
