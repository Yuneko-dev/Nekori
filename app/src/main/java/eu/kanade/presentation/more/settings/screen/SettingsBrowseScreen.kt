package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.ui.browse.extension.NovelExtensionReposScreen
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.authenticate
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

object SettingsBrowseScreen : SearchableSettings {

    override val supportsReset: Boolean get() = true

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.browse

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        val sourcePreferences = remember(context) { context.appGraph.sourcePreferences }
        val pluginWebViewLimitPref = remember(context) { context.appGraph.networkPreferences.pluginWebViewLimit }
        val pluginWebViewLimit by pluginWebViewLimitPref.collectAsState()

        return listOf(
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.label_sources),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = sourcePreferences.hideInLibraryItems,
                        title = stringResource(MR.strings.pref_hide_in_library_items),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = sourcePreferences.showPageNumber,
                        title = stringResource(MR.strings.pref_show_page_number),
                        subtitle = stringResource(TDMR.strings.settings_browse_show_page_number_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = sourcePreferences.skipCoverLoading,
                        title = stringResource(TDMR.strings.settings_browse_skip_cover_loading),
                        subtitle = stringResource(TDMR.strings.settings_browse_skip_cover_loading_summary),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = sourcePreferences.confirmBackAfterPages,
                        title = stringResource(TDMR.strings.settings_browse_confirm_back_after_pages),
                        subtitle = stringResource(TDMR.strings.settings_browse_confirm_back_after_pages_summary),
                        entries = mapOf(
                            0 to stringResource(MR.strings.disabled),
                            3 to "3 pages",
                            5 to "5 pages",
                            10 to "10 pages",
                            20 to "20 pages",
                        ).toMap(),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.label_extensions),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(TDMR.strings.pref_novel_extension_repos),
                        subtitle = stringResource(TDMR.strings.pref_novel_extension_repos_summary),
                        onClick = {
                            navigator.push(NovelExtensionReposScreen())
                        },
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        value = pluginWebViewLimit,
                        title = stringResource(TDMR.strings.browser_plugin_limit),
                        subtitle = stringResource(TDMR.strings.browser_plugin_limit_summary),
                        valueRange = 1..8,
                        onValueChanged = pluginWebViewLimitPref::set,
                        preference = pluginWebViewLimitPref,
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_nsfw_content),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = sourcePreferences.showNsfwSource,
                        title = stringResource(MR.strings.pref_show_nsfw_source),
                        onValueChanged = {
                            (context as FragmentActivity).authenticate(
                                title = context.stringResource(MR.strings.pref_category_nsfw_content),
                            )
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.parental_controls_info)),
                ),
            ),
        )
    }
}
