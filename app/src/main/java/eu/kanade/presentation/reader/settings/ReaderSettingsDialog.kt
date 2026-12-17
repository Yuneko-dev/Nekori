package eu.kanade.presentation.reader.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Swipe
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import eu.kanade.presentation.components.TabTitle
import eu.kanade.presentation.components.TabbedDialog
import eu.kanade.presentation.components.TabbedDialogContent
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.presentation.components.toTabTitles
import eu.kanade.presentation.util.isTabletUi
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import soup.compose.material.motion.animation.materialSharedAxisX
import soup.compose.material.motion.animation.rememberSlideDistance
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.AdaptiveSheet
import tachiyomi.presentation.core.i18n.stringResource

private var lastNovelSettingsTab = 0

@Composable
fun ReaderSettingsDialog(
    onDismissRequest: () -> Unit,
    onShowMenus: () -> Unit,
    onHideMenus: () -> Unit,
    screenModel: ReaderSettingsViewModel,
    isNovelMode: Boolean = false,
    workContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
    chapterContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
) {
    if (isNovelMode) {
        NovelReaderSettingsDialog(
            onDismissRequest = onDismissRequest,
            onShowMenus = onShowMenus,
            screenModel = screenModel,
            workContentType = workContentType,
            chapterContentType = chapterContentType,
        )
    } else {
        MangaReaderSettingsDialog(
            onDismissRequest = onDismissRequest,
            onShowMenus = onShowMenus,
            onHideMenus = onHideMenus,
            screenModel = screenModel,
        )
    }
}

@Composable
private fun MangaReaderSettingsDialog(
    onDismissRequest: () -> Unit,
    onShowMenus: () -> Unit,
    onHideMenus: () -> Unit,
    screenModel: ReaderSettingsViewModel,
) {
    val tabTitles = listOf(
        stringResource(MR.strings.pref_category_reading_mode),
        stringResource(MR.strings.pref_category_general),
        stringResource(MR.strings.custom_filter),
    ).toTabTitles()
    val pagerState = rememberPagerState { tabTitles.size }

    BoxWithConstraints {
        TabbedDialog(
            modifier = Modifier.heightIn(max = maxHeight * 0.75f),
            onDismissRequest = {
                onDismissRequest()
                onShowMenus()
            },
            tabTitles = tabTitles,
            pagerState = pagerState,
        ) { page ->
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window

            LaunchedEffect(pagerState.currentPage) {
                if (pagerState.currentPage == 2) {
                    window?.setDimAmount(0f)
                    onHideMenus()
                } else {
                    window?.setDimAmount(0.5f)
                    onShowMenus()
                }
            }

            Column(
                modifier = Modifier
                    .padding(vertical = TabbedDialogPaddings.Vertical)
                    .verticalScroll(rememberScrollState()),
            ) {
                when (page) {
                    0 -> ReadingModePage(screenModel)
                    1 -> GeneralPage(screenModel)
                    2 -> ColorFilterPage(screenModel)
                }
            }
        }
    }
}

@Composable
private fun NovelReaderSettingsDialog(
    onDismissRequest: () -> Unit,
    onShowMenus: () -> Unit,
    screenModel: ReaderSettingsViewModel,
    workContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
    chapterContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
) {
    var selectedPage by rememberSaveable { mutableStateOf(NovelSettingsPage.Settings) }
    val slideDistance = rememberSlideDistance()
    val manga by screenModel.mangaFlow.collectAsState()
    val showTtsTab = ContentTypeCapabilities.allowsTts(chapterContentType)
    val allowTextTransforms = ContentTypeCapabilities.allowsNovelTextTransforms(chapterContentType)
    LaunchedEffect(allowTextTransforms) {
        if (!allowTextTransforms && selectedPage == NovelSettingsPage.Rules) {
            selectedPage = NovelSettingsPage.Settings
        }
    }
    val tabs = remember(showTtsTab) {
        buildList {
            add(NovelSettingsTab.READING)
            add(NovelSettingsTab.APPEARANCE)
            add(NovelSettingsTab.CONTROLS)
            if (showTtsTab) add(NovelSettingsTab.TTS)
            add(NovelSettingsTab.ADVANCED)
        }
    }
    val tabTitles = remember(tabs) {
        tabs.map { tab ->
            TabTitle.Icon(
                imageVector = when (tab) {
                    NovelSettingsTab.READING -> Icons.Outlined.TextFields
                    NovelSettingsTab.APPEARANCE -> Icons.Outlined.Palette
                    NovelSettingsTab.CONTROLS -> Icons.Outlined.Swipe
                    NovelSettingsTab.TTS -> Icons.Outlined.RecordVoiceOver
                    NovelSettingsTab.ADVANCED -> Icons.Outlined.Code
                },
            )
        }
    }
    val pagerState = rememberPagerState(initialPage = lastNovelSettingsTab.coerceIn(0, tabTitles.lastIndex)) {
        tabTitles.size
    }
    LaunchedEffect(tabs.size) {
        if (pagerState.currentPage >= tabs.size) {
            pagerState.scrollToPage(tabs.lastIndex)
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.currentPage }.collect { lastNovelSettingsTab = it }
    }

    val dismiss = {
        onDismissRequest()
        onShowMenus()
    }
    Dialog(
        onDismissRequest = { if (selectedPage == NovelSettingsPage.Settings) dismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = selectedPage == NovelSettingsPage.Settings,
        ),
    ) {
        AnimatedContent(
            targetState = selectedPage,
            transitionSpec = {
                materialSharedAxisX(
                    forward = targetState != NovelSettingsPage.Settings,
                    slideDistance = slideDistance,
                )
            },
            label = "readerSettings",
        ) { currentPage ->
            if (currentPage == NovelSettingsPage.Backgrounds) {
                NovelBackgroundScreen(screenModel.preferences) { selectedPage = NovelSettingsPage.Settings }
            } else if (currentPage == NovelSettingsPage.Rules) {
                ReplacementRulesScreen(
                    screenModel = screenModel,
                    target = manga?.let { ReplacementTarget(it.source, it.url) },
                    novelTitle = manga?.title.orEmpty(),
                    onBack = { selectedPage = NovelSettingsPage.Settings },
                )
            } else if (currentPage == NovelSettingsPage.Css || currentPage == NovelSettingsPage.Js) {
                val isJavaScript = currentPage == NovelSettingsPage.Js
                CodeSnippetsScreen(
                    preference = if (isJavaScript) {
                        screenModel.preferences.novelCustomJsSnippets
                    } else {
                        screenModel.preferences.novelCustomCssSnippets
                    },
                    isJavaScript = isJavaScript,
                    target = manga?.let { ReplacementTarget(it.source, it.url) },
                    novelTitle = manga?.title.orEmpty(),
                    draft = screenModel.snippetDrafts[isJavaScript],
                    onDraft = { screenModel.snippetDrafts[isJavaScript] = it },
                    onBack = {
                        screenModel.snippetDrafts.remove(isJavaScript)
                        selectedPage = NovelSettingsPage.Settings
                    },
                )
            } else {
                BoxWithConstraints {
                    AdaptiveSheet(
                        isTabletUi = isTabletUi(),
                        enableImplicitDismiss = selectedPage == NovelSettingsPage.Settings,
                        modifier = Modifier.heightIn(max = maxHeight * 0.75f),
                        onDismissRequest = dismiss,
                    ) {
                        TabbedDialogContent(tabTitles = tabTitles, pagerState = pagerState) { page ->
                            Column(
                                modifier = Modifier
                                    .padding(vertical = TabbedDialogPaddings.Vertical)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                when (tabs.getOrNull(page)) {
                                    NovelSettingsTab.READING -> NovelReadingTab(
                                        screenModel = screenModel,
                                        chapterContentType = chapterContentType,
                                    )
                                    NovelSettingsTab.APPEARANCE -> NovelAppearanceTab(
                                        screenModel = screenModel,
                                        chapterContentType = chapterContentType,
                                        onManageBackgrounds = { selectedPage = NovelSettingsPage.Backgrounds },
                                    )
                                    NovelSettingsTab.CONTROLS -> NovelControlsTab(
                                        screenModel = screenModel,
                                        workContentType = workContentType,
                                        chapterContentType = chapterContentType,
                                    )
                                    NovelSettingsTab.TTS -> NovelTtsTab(screenModel)
                                    NovelSettingsTab.ADVANCED -> NovelAdvancedTab(
                                        screenModel = screenModel,
                                        target = manga?.let { ReplacementTarget(it.source, it.url) },
                                        chapterContentType = chapterContentType,
                                        onManageRules = { selectedPage = NovelSettingsPage.Rules },
                                        onManageSnippets = {
                                            selectedPage =
                                                if (it) NovelSettingsPage.Js else NovelSettingsPage.Css
                                        },
                                    )
                                    null -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class NovelSettingsPage { Settings, Rules, Backgrounds, Css, Js }

private enum class NovelSettingsTab { READING, APPEARANCE, CONTROLS, TTS, ADVANCED }
