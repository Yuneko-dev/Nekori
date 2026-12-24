package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

internal class NovelWebViewPreferenceObserver(
    private val preferences: ReaderPreferences,
    private val scope: CoroutineScope,
    private val allowsNovelTextTransforms: () -> Boolean = { true },
    private val allowsInfiniteScroll: () -> Boolean = { true },
    private val allowsPagination: () -> Boolean = { true },
    private val onStyleChanged: () -> Unit,
    private val onScriptChanged: () -> Unit,
    private val onChapterReloadRequested: () -> Unit,
    private val onBlockMediaChanged: (Boolean) -> Unit,
    private val onTtsSettingsChanged: () -> Unit,
    private val onTtsImageModeChanged: () -> Unit,
    private val onTtsEngineChanged: () -> Unit,
    private val onScrollbarVisibilityChanged: () -> Unit,
) {

    @OptIn(FlowPreview::class)
    fun observe() {
        scope.launch {
            merge(
                preferences.novelShowProgressSlider.changes().drop(1),
                preferences.novelHideWebViewScrollbar.changes().drop(1),
            ).collect { onScrollbarVisibilityChanged() }
        }

        scope.launch {
            merge(
                preferences.novelFontSize.changes().drop(1),
                preferences.novelFontFamily.changes().drop(1),
                preferences.novelTheme.changes().drop(1),
                preferences.novelLineHeight.changes().drop(1),
                preferences.novelTextAlign.changes().drop(1),
                preferences.novelMarginLeft.changes().drop(1),
                preferences.novelMarginRight.changes().drop(1),
                preferences.novelMarginTop.changes().drop(1),
                preferences.novelMarginBottom.changes().drop(1),
                preferences.novelAllowLonelyLines.changes().drop(1).filter { allowsPagination() },
                preferences.novelFontColor.changes().drop(1),
                preferences.novelBackgroundColor.changes().drop(1),
                preferences.novelBackground.changes().drop(1),
                preferences.novelParagraphIndent.changes().drop(1),
                preferences.novelParagraphSpacing.changes().drop(1),
                preferences.novelCustomCss.changes().drop(1),
                preferences.novelCustomCssSnippets.changes().drop(1),
                preferences.novelTextSelectable.changes().drop(1),
                preferences.novelBionicReading.changes().drop(1).filter { allowsNovelTextTransforms() },
            ).debounce(STYLE_DEBOUNCE_MS).collect { onStyleChanged() }
        }

        scope.launch {
            merge(
                preferences.novelCustomJs.changes().drop(1),
                preferences.novelCustomJsSnippets.changes().drop(1),
            ).collect { onScriptChanged() }
        }

        scope.launch {
            merge(
                preferences.enableEpubStyles.changes().drop(1),
                preferences.enableEpubJs.changes().drop(1),
                // The content pipeline removes the heading before the WebView receives the HTML.
                preferences.novelHideChapterTitle.changes().drop(1).filter { allowsNovelTextTransforms() },
                preferences.novelForceTextLowercase.changes().drop(1).filter { allowsNovelTextTransforms() },
                preferences.novelRegexReplacements.changes().drop(1).filter { allowsNovelTextTransforms() },
                preferences.novelRegexReplacementsAfterTranslation.changes().drop(1)
                    .filter { allowsNovelTextTransforms() },
                preferences.novelSourceCssPriority.changes().drop(1),
                preferences.novelPluginUseCustomCss.changes().drop(1),
                preferences.novelPluginUseCustomJs.changes().drop(1),
                preferences.novelUseOriginalFonts.changes().drop(1),
            ).collect { onChapterReloadRequested() }
        }

        scope.launch {
            preferences.novelBlockMedia.changes()
                .drop(1)
                .filter { allowsNovelTextTransforms() }
                .collect { blockMedia -> onBlockMediaChanged(blockMedia) }
        }

        scope.launch {
            // Infinite scroll is a structural change (single document vs. multi-chapter appends),
            // so reload the whole view for a consistent state instead of patching it live.
            merge(
                preferences.novelInfiniteScroll.changes().drop(1).filter { allowsInfiniteScroll() },
                preferences.novelHideChapterSeparator.changes().drop(1).filter { allowsInfiniteScroll() },
                preferences.novelReadingLayout.changes().drop(1).filter { allowsPagination() },
                preferences.novelPageSpread.changes().drop(1).filter { allowsPagination() },
            ).collect { onChapterReloadRequested() }
        }

        scope.launch {
            merge(
                preferences.novelTtsVoice.changes().drop(1),
                preferences.novelTtsTikTokVoice.changes().drop(1),
                preferences.novelTtsSpeed.changes().drop(1),
                preferences.novelTtsPitch.changes().drop(1),
            )
                .collect { onTtsSettingsChanged() }
        }

        scope.launch {
            preferences.novelTtsReadImages.changes()
                .drop(1)
                .collect { onTtsImageModeChanged() }
        }

        scope.launch {
            preferences.novelTtsEngine.changes()
                .drop(1)
                .collect { onTtsEngineChanged() }
        }
    }

    companion object {
        private const val STYLE_DEBOUNCE_MS = 120L
    }
}
