package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import androidx.annotation.WorkerThread
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget
import eu.kanade.tachiyomi.util.TextSplitter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Order (kept stable — changing it changes user-visible output for some chapters):
 * stripChapterTitle → normalize → regex replacements → forceLowercase → autoSplit →
 * translate → optional regex replacements → sanitizeForRender.
 */
class ContentPipeline internal constructor(
    private val preferences: ReaderPreferences,
    private val onRuleSkipped: (RegexReplacementsProcessor.SkipReason) -> Unit,
    private val applyRules: (
        String,
        ReaderPreferences,
        ReplacementTarget?,
        (RegexReplacementsProcessor.SkipReason) -> Unit,
    ) -> RegexReplacementsProcessor.Applied,
) {
    constructor(
        preferences: ReaderPreferences,
        onRuleSkipped: (RegexReplacementsProcessor.SkipReason) -> Unit = {},
    ) : this(preferences, onRuleSkipped, RegexReplacementsProcessor::applyWithStatus)

    suspend fun process(
        raw: String,
        config: ContentConfig,
        translator: (suspend (String) -> String)? = null,
    ): ProcessedContent = finalize(preTranslateCancellable(raw, config), config, translator)

    suspend fun preTranslateCancellable(raw: String, config: ContentConfig): PreTranslated =
        runInterruptible(Dispatchers.Default) { preTranslate(raw, config) }

    @WorkerThread
    fun preTranslate(raw: String, config: ContentConfig): PreTranslated {
        var content = raw
        val plainTextMode = HtmlUtils.isPlainTextChapter(config.chapterUrl)
        val allowTransforms = config.allowsNovelTextTransforms

        if (allowTransforms && config.hideTitle) {
            content = HtmlUtils.stripChapterTitle(content, config.chapterName)
        }

        content = if (plainTextMode) {
            HtmlUtils.normalizePlainTextContent(content)
        } else {
            HtmlUtils.normalizeContentForHtml(content, config.chapterUrl)
        }

        val replacements = if (allowTransforms) {
            applyRules(content, preferences, config.replacementTarget, onRuleSkipped)
        } else {
            RegexReplacementsProcessor.Applied(content, RegexReplacementsProcessor.SkipSummary())
        }
        content = replacements.text

        if (allowTransforms && config.forceLowercase) content = content.lowercase()

        if (allowTransforms && preferences.novelAutoSplitText.get()) {
            content =
                TextSplitter.splitText(content, preferences.novelAutoSplitWordCount.get(), isHtml = !plainTextMode)
        }

        return PreTranslated(content, plainTextMode, replacements.skips)
    }

    suspend fun finalize(
        pre: PreTranslated,
        config: ContentConfig,
        translator: (suspend (String) -> String)? = null,
    ): ProcessedContent {
        var content = pre.text
        val allowTransforms = config.allowsNovelTextTransforms
        if (translator != null) {
            val translated = translator(content)
            content = if (
                allowTransforms &&
                translated != content &&
                preferences.novelRegexReplacementsAfterTranslation.get()
            ) {
                runInterruptible(Dispatchers.Default) {
                    applyRules(translated, preferences, config.replacementTarget, onRuleSkipped).text
                }
            } else {
                translated
            }
        }

        if (!pre.isPlainText) {
            content = HtmlUtils.sanitizeForRender(
                content,
                target = config.target,
                keepEmbeddedCss = config.keepEmbeddedCss,
                keepEmbeddedJs = config.keepEmbeddedJs,
                blockMedia = allowTransforms && config.blockMedia,
            )
        }

        return ProcessedContent(
            text = content,
            isPlainText = pre.isPlainText,
            chapterUrl = config.chapterUrl,
        )
    }

    data class PreTranslated(
        val text: String,
        val isPlainText: Boolean,
        val ruleSkips: RegexReplacementsProcessor.SkipSummary = RegexReplacementsProcessor.SkipSummary(),
    )
}
