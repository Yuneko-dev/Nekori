@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ContentPipeline
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RegexReplacementsProcessor
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.RegexTimeout
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.ReplacementContainmentTestFixture
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ReaderAheadReplacementTest {
    @Test
    fun `saturated ahead translation defers before provider and cache entry without failing preparation`() = runTest {
        ReplacementContainmentTestFixture().use { containment ->
            ReaderViewModelTestFixture(testScheduler).use { fixture ->
                val model = fixture.withReplacementProcessor(containment.processor, listOf(containment.rule))

                model.translateChapterAhead(fixture.chapter, 1L)

                coVerify(exactly = 1) { model.hasCachedTranslation(1L) }
                coVerify(exactly = 0) { model.translateContent(any(), any()) }
                // A later independent request may proceed after capacity recovers, with replacements.
                containment.finishWork()
                model.translateChapterAhead(fixture.chapter, 1L)
                coVerify(exactly = 1) { model.translateContent("<p>bar</p>", 1L) }
            }
        }
    }

    @Test
    fun `quarantined ahead translation defers even after the abandoned worker finishes`() = runTest {
        ReplacementContainmentTestFixture(quarantined = true).use { containment ->
            ReaderViewModelTestFixture(testScheduler).use { fixture ->
                val model = fixture.withReplacementProcessor(containment.processor, listOf(containment.rule))

                model.translateChapterAhead(fixture.chapter, 1L)

                coVerify(exactly = 1) { model.hasCachedTranslation(1L) }
                coVerify(exactly = 0) { model.translateContent(any(), any()) }
            }
        }
    }

    @Test
    fun `invalid rules retain legacy fail open ahead translation`() = runTest {
        RegexTimeout<RegexReplacementsProcessor.MatcherKey>().use { timeout ->
            ReaderViewModelTestFixture(testScheduler).use { fixture ->
                val model = fixture.withReplacementProcessor(
                    RegexReplacementsProcessor.Processor(timeout),
                    listOf(RegexReplacement("invalid", "[", "x")),
                )

                model.translateChapterAhead(fixture.chapter, 1L)

                coVerify(exactly = 1) { model.translateContent("<p>foo</p>", 1L) }
            }
        }
    }

    private fun ReaderViewModelTestFixture.withReplacementProcessor(
        processor: RegexReplacementsProcessor.Processor,
        rules: List<RegexReplacement>,
    ): ReaderViewModel {
        model.readerPreferences.novelRegexReplacements.set(Json.encodeToString(rules))
        chapter.pageLoader = mockk(relaxed = true)
        chapter.state = ReaderChapter.State.Loaded(
            listOf(ReaderPage(0, text = "<p>foo</p>").also { it.chapter = chapter }),
        )
        installChapter()
        val spy = spyk(model, recordPrivateCalls = true)
        ReaderViewModel::class.java.getDeclaredField("contentPipeline").apply { isAccessible = true }
            .set(spy, ContentPipeline(model.readerPreferences, {}, processor::applyWithStatus))
        coEvery { spy.hasCachedTranslation(any()) } returns false
        // This is the entry point that can issue provider requests and persist cache results.
        coEvery { spy.translateContent(any(), any()) } returns "translated"
        return spy
    }
}
