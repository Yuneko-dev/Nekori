@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.data.epub

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RegexReplacementsProcessor
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RegexTimeout
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ReplacementContainmentTestFixture
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.archive.EpubWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class EpubExportRulesTest {
    @Test
    fun `original export applies Global then exact Novel once while translated cache stays as stored`() = runTest {
        val target = ReplacementTarget(Long.MAX_VALUE, "/Novel//A#part/")
        val preferences = ReaderPreferences(InMemoryPreferenceStore())
        val novel =
            RegexReplacement("novel", "AA", "B", isRegex = false, scope = RegexReplacement.NOVEL, target = target)
        val global = RegexReplacement("global", "A", "AA", isRegex = false)
        preferences.novelRegexReplacements.set(Json.encodeToString(listOf(novel, global)))
        val original = EpubWriter.Chapter("chapter", "<p>A</p>")
        val prepared = EpubExportJob.applyOriginalExportRules(original, true, preferences, target)
        assertEquals("<p>B</p>", prepared.chapter.content)
        assertEquals(0, prepared.warningChapterCount)
        assertEquals(
            "<p>AA</p>",
            EpubExportJob.applyOriginalExportRules(
                original,
                true,
                preferences,
                target.copy(path = target.path.dropLast(1)),
            ).chapter.content,
        )
        val translated = original.copy(content = "<p>AA</p>")
        val cached = EpubExportJob.applyOriginalExportRules(translated, false, preferences, target)
        assertSame(translated, cached.chapter)
        assertEquals(0, cached.warningChapterCount)
    }

    @Test
    fun `original export surfaces capacity and quarantine skips as one warning per written chapter`() = runTest {
        for (quarantined in listOf(false, true)) {
            ReplacementContainmentTestFixture(quarantined).use { containment ->
                val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
                    novelRegexReplacements.set(
                        Json.encodeToString(listOf(containment.rule, containment.rule.copy(id = "second"))),
                    )
                }
                val chapter = EpubWriter.Chapter("private chapter", "<p>foo</p>")
                val result = EpubExportJob.applyOriginalExportRules(
                    chapter,
                    true,
                    preferences,
                    ReplacementTarget(3, "/novel"),
                    applyRules = { text, prefs, target -> containment.processor.applyWithStatus(text, prefs, target) },
                )

                assertEquals(chapter, result.chapter)
                assertEquals(1, result.warningChapterCount) // Two rules skipped, but only one chapter affected.
                assertEquals(
                    if (quarantined) {
                        RegexReplacementsProcessor.SkipSummary(quarantined = 2)
                    } else {
                        RegexReplacementsProcessor.SkipSummary(capacity = 2)
                    },
                    result.ruleSkips,
                )
                val cached = EpubExportJob.applyOriginalExportRules(
                    chapter,
                    false,
                    preferences,
                    ReplacementTarget(3, "/novel"),
                    applyRules = { _, _, _ -> error("Cached translations must bypass replacements") },
                )
                assertSame(chapter, cached.chapter)
                assertEquals(0, cached.warningChapterCount)
                assertFalse(cached.ruleSkips.hasSkips)
            }
        }
    }

    @Test
    fun `invalid original export rules still fail open but disclose the affected chapter`() = runTest {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
            novelRegexReplacements.set(Json.encodeToString(listOf(RegexReplacement("invalid", "[", "x"))))
        }
        RegexTimeout<RegexReplacementsProcessor.MatcherKey>().use { timeout ->
            val processor = RegexReplacementsProcessor.Processor(timeout)
            val chapter = EpubWriter.Chapter("chapter", "<p>foo</p>")
            val result = EpubExportJob.applyOriginalExportRules(
                chapter,
                true,
                preferences,
                ReplacementTarget(3, "/novel"),
                applyRules = { text, prefs, target -> processor.applyWithStatus(text, prefs, target) },
            )
            assertEquals(chapter, result.chapter)
            assertEquals(RegexReplacementsProcessor.SkipSummary(invalid = 1), result.ruleSkips)
            assertEquals(1, result.warningChapterCount)
        }
    }

    @Test
    fun `completion warning counts exported chapters separately from skipped novels`() {
        val completion = "Exported 2 novel(s), 1 skipped"
        val message = EpubExportJob.completionMessage(completion, 3) { count ->
            "Warning: find-and-replace rules were skipped in $count exported chapter(s)."
        }
        assertEquals(
            "Warning: find-and-replace rules were skipped in 3 exported chapter(s).\n$completion",
            message,
        )
        assertEquals(
            completion,
            EpubExportJob.completionMessage(completion, 0) { error("No warning for a clean export") },
        )
    }
}
