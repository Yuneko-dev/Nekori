@file:Suppress("ktlint:standard:max-line-length")

package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.domain.manga.model.WordDensity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import eu.kanade.tachiyomi.util.TextSplitter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference

class ContentPipelineTest {

    @Test
    fun `word count follows rendered translation and switching back to original`() = runBlocking {
        val pipeline = pipelineWith()
        val config = cfg(target = RenderTarget.WEB_VIEW)
        val raw = "<p>Hello world</p>"
        val original = pipeline.process(raw, config)
        val translated = pipeline.process(raw, config) { "<p>Xin chào thế giới</p>" }
        val restored = pipeline.process(raw, config)

        assertEquals(2, WordDensity.countWordsAsync(original.text))
        assertEquals(4, WordDensity.countWordsAsync(translated.text))
        assertEquals(2, WordDensity.countWordsAsync(restored.text))
    }

    private fun fakePref(value: String): Preference<String> = mockk {
        every { get() } returns value
    }

    private fun fakeBoolPref(value: Boolean): Preference<Boolean> = mockk {
        every { get() } returns value
    }

    private fun fakeIntPref(value: Int): Preference<Int> = mockk {
        every { get() } returns value
    }

    private fun pipelineWith(
        regexRulesJson: String = "[]",
        replaceAfterTranslation: Boolean = false,
        autoSplit: Boolean = false,
        autoSplitWordCount: Int = 20,
    ): ContentPipeline {
        val prefs = mockk<ReaderPreferences>()
        every { prefs.novelRegexReplacements } returns fakePref(regexRulesJson)
        every { prefs.novelRegexReplacementsAfterTranslation } returns fakeBoolPref(replaceAfterTranslation)
        every { prefs.novelAutoSplitText } returns fakeBoolPref(autoSplit)
        every { prefs.novelAutoSplitWordCount } returns fakeIntPref(autoSplitWordCount)
        return ContentPipeline(prefs)
    }

    private fun cfg(
        url: String? = "chapter.html",
        target: RenderTarget = RenderTarget.TEXT_VIEW,
        hideTitle: Boolean = false,
        forceLowercase: Boolean = false,
        blockMedia: Boolean = false,
        keepEmbeddedCss: Boolean = true,
        keepEmbeddedJs: Boolean = false,
    ) = ContentConfig(
        chapterUrl = url,
        chapterName = "Chapter 1",
        target = target,
        hideTitle = hideTitle,
        forceLowercase = forceLowercase,
        blockMedia = blockMedia,
        keepEmbeddedCss = keepEmbeddedCss,
        keepEmbeddedJs = keepEmbeddedJs,
    )

    // ── Regex replacements always apply (regression: skipped in pre-fetch path) ─────

    @Test
    fun `regex rules apply to TEXT_VIEW target`() = runBlocking {
        @Suppress("ktlint:standard:max-line-length")
        val rules = """[{"title":"r","pattern":"foo","replacement":"bar","isRegex":false,"enabled":true,"caseSensitive":false,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules)
        val result = pipeline.process("<p>foo</p>", cfg(url = "x.html", target = RenderTarget.TEXT_VIEW))
        assertTrue(result.text.contains("bar"))
        assertFalse(result.text.contains("foo"))
    }

    @Test
    fun `regex rules apply to WEB_VIEW target`() = runBlocking {
        @Suppress("ktlint:standard:max-line-length")
        val rules = """[{"title":"r","pattern":"foo","replacement":"bar","isRegex":false,"enabled":true,"caseSensitive":false,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules)
        val result = pipeline.process("<p>foo</p>", cfg(url = "x.html", target = RenderTarget.WEB_VIEW))
        assertTrue(result.text.contains("bar"))
        assertFalse(result.text.contains("foo"))
    }

    @Test
    fun `regex rules apply to plain-text chapters`() = runBlocking {
        @Suppress("ktlint:standard:max-line-length")
        val rules = """[{"title":"r","pattern":"foo","replacement":"bar","isRegex":false,"enabled":true,"caseSensitive":false,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules)
        val result = pipeline.process("foo bar baz", cfg(url = "/path/x.txt"))
        assertTrue(result.isPlainText)
        assertTrue(result.text.contains("bar"))
    }

    // ── Pipeline ordering: title stripped before sanitize, regex after normalize ─────

    @Test
    fun `hideTitle removes leading heading`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process(
            "<h1>Chapter 1</h1><p>Body</p>",
            cfg(hideTitle = true),
        )
        assertFalse(result.text.contains("<h1>"))
        assertTrue(result.text.contains("Body"))
    }

    @Test
    fun `forceLowercase applies after normalize`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process("<p>HELLO</p>", cfg(forceLowercase = true))
        assertTrue(result.text.contains("hello"))
        assertFalse(result.text.contains("HELLO"))
    }

    // ── Target-specific sanitize behavior ──────────────────────────────────────────

    @Test
    fun `TEXT_VIEW always strips scripts and styles even when keepEmbedded flags are true`() = runBlocking {
        val pipeline = pipelineWith()
        val raw = "<p>Body</p><script>alert(1)</script><style>p{color:red}</style>"
        val result = pipeline.process(
            raw,
            cfg(target = RenderTarget.TEXT_VIEW, keepEmbeddedCss = true, keepEmbeddedJs = true),
        )
        assertFalse(result.text.contains("<script"))
        assertFalse(result.text.contains("<style"))
    }

    @Test
    fun `WEB_VIEW preserves embedded CSS and JS when flags are true`() = runBlocking {
        val pipeline = pipelineWith()
        val raw = "<p>Body</p><script>alert(1)</script><style>p{color:red}</style>"
        val result = pipeline.process(
            raw,
            cfg(target = RenderTarget.WEB_VIEW, keepEmbeddedCss = true, keepEmbeddedJs = true),
        )
        assertTrue(result.text.contains("<script"))
        assertTrue(result.text.contains("<style"))
    }

    @Test
    fun `WEB_VIEW strips embedded CSS and JS when flags are false`() = runBlocking {
        val pipeline = pipelineWith()
        val raw = "<p>Body</p><script>alert(1)</script><style>p{color:red}</style>"
        val result = pipeline.process(
            raw,
            cfg(target = RenderTarget.WEB_VIEW, keepEmbeddedCss = false, keepEmbeddedJs = false),
        )
        assertFalse(result.text.contains("<script"))
        assertFalse(result.text.contains("<style"))
    }

    @Test
    fun `blockMedia strips img and video for WEB_VIEW`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process(
            "<p>Body</p><img src=\"x.jpg\"><video src=\"x.mp4\"></video>",
            cfg(target = RenderTarget.WEB_VIEW, blockMedia = true),
        )
        assertFalse(result.text.contains("<img"))
        assertFalse(result.text.contains("<video"))
    }

    @Test
    fun `comments and entity-encoded ad markers stripped`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process(
            "<p>Body <!-- ad here --> end</p>",
            cfg(),
        )
        assertFalse(result.text.contains("<!--"))
    }

    // ── Translator hook runs before sanitize ──────────────────────────────────────

    @Test
    fun `translator output is sanitized for TEXT_VIEW`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process(
            "<p>Original</p>",
            cfg(target = RenderTarget.TEXT_VIEW),
        ) { "<p>Translated</p><script>alert(2)</script>" }
        assertTrue(result.text.contains("Translated"))
        assertFalse(result.text.contains("<script"))
    }

    @Test
    fun `translator skipped when null`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process("<p>Body</p>", cfg())
        assertTrue(result.text.contains("Body"))
    }

    @Test
    fun `translated text receives a second replacement pass only when enabled`() = runBlocking {
        val rules = """[{"title":"name","pattern":"Wrong Name","replacement":"Right Name","isRegex":false,"enabled":true,"caseSensitive":true,"matchWholeWord":false}]"""
        val config = cfg(target = RenderTarget.WEB_VIEW)
        val translated: suspend (String) -> String = { "<p>Wrong Name</p>" }

        assertEquals("<p>Wrong Name</p>", pipelineWith(rules).process("<p>Original</p>", config, translated).text)
        assertEquals(
            "<p>Right Name</p>",
            pipelineWith(rules, replaceAfterTranslation = true).process("<p>Original</p>", config, translated).text,
        )
    }

    @Test
    fun `unchanged translation result does not repeat a non-idempotent rule`() = runBlocking {
        val rules = """[{"title":"suffix","pattern":"Name","replacement":"Name!","isRegex":false,"enabled":true,"caseSensitive":true,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules, replaceAfterTranslation = true)
        val config = cfg(target = RenderTarget.WEB_VIEW)
        val original = pipeline.process("<p>Name</p>", config)
        val unchanged = pipeline.process("<p>Name</p>", config) { it }

        assertEquals("<p>Name!</p>", original.text)
        assertEquals(original.text, unchanged.text)
    }

    // ── Plain-text mode propagation ────────────────────────────────────────────────

    @Test
    fun `isPlainText is true for txt urls`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process("hi", cfg(url = "/path/x.txt"))
        assertTrue(result.isPlainText)
    }

    @Test
    fun `isPlainText is false for html urls`() = runBlocking {
        val pipeline = pipelineWith()
        val result = pipeline.process("<p>hi</p>", cfg(url = "x.html"))
        assertFalse(result.isPlainText)
    }

    @Test
    fun `chapterUrl is carried through unchanged`() = runBlocking {
        val pipeline = pipelineWith()
        val url = "https://example.com/chapter-1.html"
        val result = pipeline.process("<p>hi</p>", cfg(url = url))
        assertEquals(url, result.chapterUrl)
    }

    // ── Pipeline ordering: regex sees post-normalize content ──────────────────────

    @Test
    fun `regex pattern targeting HTML tag matches post-normalize html chapter`() = runBlocking {
        @Suppress("ktlint:standard:max-line-length")
        val rules = """[{"title":"r","pattern":"<p>","replacement":"<P>","isRegex":false,"enabled":true,"caseSensitive":true,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules)
        val config = cfg(url = "x.html")
        val beforeSanitize = pipeline.preTranslate("<p>foo</p>", config)
        assertTrue(beforeSanitize.text.contains("<P>"))
        val result = pipeline.finalize(beforeSanitize, config)
        assertEquals("foo", org.jsoup.Jsoup.parseBodyFragment(result.text).selectFirst("p")?.text())
    }

    @Test
    fun `regex still applies to plain-text chapters where normalize is near-no-op`() = runBlocking {
        // Plain-text mode uses HtmlUtils.normalizePlainTextContent which only strips
        // NUL bytes and normalizes line endings. Regex sees content equivalent to
        // raw input, so a literal rule still matches.
        @Suppress("ktlint:standard:max-line-length")
        val rules = """[{"title":"r","pattern":"foo","replacement":"bar","isRegex":false,"enabled":true,"caseSensitive":true,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules)
        val result = pipeline.process("foo\r\nbaz", cfg(url = "/path/foo.txt"))
        assertTrue(result.isPlainText)
        assertTrue(result.text.contains("bar"))
        // CRLF was normalized to LF, then regex matched.
        assertEquals("bar\nbaz", result.text)
    }

    // ── preTranslate + finalize: shared cache for two-pass renders ─────────────────

    @Test
    fun `preTranslate plus finalize equals process for no-translator case`() = runBlocking {
        val pipeline = pipelineWith()
        val cfg = cfg()
        val direct = pipeline.process("<p>foo</p>", cfg)
        val pre = pipeline.preTranslate("<p>foo</p>", cfg)
        val staged = pipeline.finalize(pre, cfg)
        assertEquals(direct.text, staged.text)
        assertEquals(direct.isPlainText, staged.isPlainText)
        assertEquals(direct.chapterUrl, staged.chapterUrl)
    }

    @Test
    fun `preTranslate plus finalize with translator equals process with translator`() = runBlocking {
        val pipeline = pipelineWith()
        val cfg = cfg()
        val translator: suspend (String) -> String = { "$it[TRANSLATED]" }
        val direct = pipeline.process("<p>foo</p>", cfg, translator)
        val pre = pipeline.preTranslate("<p>foo</p>", cfg)
        val staged = pipeline.finalize(pre, cfg, translator)
        assertEquals(direct.text, staged.text)
    }

    @Test
    fun `finalize from same pre with and without translator differs only by translator output`() = runBlocking {
        val pipeline = pipelineWith()
        val cfg = cfg()
        val pre = pipeline.preTranslate("<p>foo</p>", cfg)
        val plain = pipeline.finalize(pre, cfg)
        val translated = pipeline.finalize(pre, cfg) { "$it<!--T-->" }
        assertFalse(plain.text.contains("<!--T-->"))
        // Translator-injected comment is then stripped by sanitize, so we shouldn't see it
        // either — but the pre-translator text should match plain's text up to that point.
        assertFalse(translated.text.contains("<!--T-->"))
    }

    @Test
    fun `auto-split disabled leaves content untouched`() = runBlocking {
        val pipeline = pipelineWith(autoSplit = false)
        val sentence = "word ".repeat(25) + "end."
        val result = pipeline.process("<p>$sentence</p>", cfg())
        assertFalse(result.text.contains("<br>"))
    }

    @Test
    fun `auto-split enabled inserts break in HTML content past the word threshold`() = runBlocking {
        val pipeline = pipelineWith(autoSplit = true)
        val sentence = "word ".repeat(25) + "end."
        val result = pipeline.process("<p>$sentence</p>", cfg(url = "x.html"))
        assertTrue(result.text.contains("<br>"))
    }

    @Test
    fun `auto-split enabled uses blank-line break for plain-text chapters, not literal html tags`() = runBlocking {
        val pipeline = pipelineWith(autoSplit = true)
        val sentence = "word ".repeat(25) + "end. more text after."
        val result = pipeline.process(sentence, cfg(url = "/path/x.txt"))
        assertTrue(result.isPlainText)
        assertTrue(result.text.contains("\n\n"))
        assertFalse(result.text.contains("<br>"))
    }

    @Test
    fun `plain-text auto-split preserves existing whitespace`() {
        val text = "First  line.\n\nSecond\tline."
        assertEquals(text, TextSplitter.splitText(text, wordCount = 20, isHtml = false))
    }

    @Test
    fun `html auto-split leaves embedded script and style bodies untouched`() {
        val rawText = "word ".repeat(25) + "end."
        val html = "<script>$rawText</script><style>$rawText</style>"
        assertEquals(html, TextSplitter.splitText(html, wordCount = 20, isHtml = true))
    }

    @Test
    fun `pipeline is idempotent on pre-translate stage`() {
        val pipeline = pipelineWith()
        val pre1 = pipeline.preTranslate("<p>foo</p>", cfg())
        val pre2 = pipeline.preTranslate(pre1.text, cfg())
        // Running pre-translate again on its own output should not introduce changes
        // for HTML chapters (normalize is passthrough on HTML).
        assertEquals(pre1.text, pre2.text)
    }

    @Test
    fun `cancellable pretranslation carries containment status while foreground stays fail open`() = runBlocking {
        for (quarantined in listOf(false, true)) {
            ReplacementContainmentTestFixture(quarantined).use { fixture ->
                val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
                    novelRegexReplacements.set(Json.encodeToString(listOf(fixture.rule)))
                }
                val reported = mutableListOf<RegexReplacementsProcessor.SkipReason>()
                val pipeline = ContentPipeline(preferences, { reported += it }, fixture.processor::applyWithStatus)
                val config = cfg(url = "chapter.txt")
                val pre = pipeline.preTranslateCancellable("foo", config)
                val expected = if (quarantined) {
                    RegexReplacementsProcessor.SkipSummary(quarantined = 1)
                } else {
                    RegexReplacementsProcessor.SkipSummary(capacity = 1)
                }
                assertEquals(expected, pre.ruleSkips)
                assertEquals("foo", pre.text)
                assertEquals("foo", pipeline.process("foo", config).text)
                assertEquals(2, reported.size)
            }
        }
    }

    @Test
    fun `invalid replacement status does not become a containment deferral`() = runBlocking {
        val preferences = ReaderPreferences(InMemoryPreferenceStore()).apply {
            novelRegexReplacements.set(Json.encodeToString(listOf(RegexReplacement("invalid", "[", "x"))))
        }
        RegexTimeout<RegexReplacementsProcessor.MatcherKey>().use { timeout ->
            val processor = RegexReplacementsProcessor.Processor(timeout)
            val pre = ContentPipeline(preferences, {}, processor::applyWithStatus)
                .preTranslateCancellable("foo", cfg(url = "chapter.txt"))
            assertEquals("foo", pre.text)
            assertEquals(RegexReplacementsProcessor.SkipSummary(invalid = 1), pre.ruleSkips)
            assertFalse(pre.ruleSkips.hasContainmentSkips)
        }
    }

    @Test
    fun `non-novel and checkpoint chapters skip text transforms and blockMedia while keeping sanitization`() = runBlocking {
        val rules = """[{"title":"r","pattern":"FOO","replacement":"BAR","isRegex":false,"enabled":true,"caseSensitive":true,"matchWholeWord":false}]"""
        val pipeline = pipelineWith(rules, autoSplit = true, autoSplitWordCount = 20)
        val sentence = "word ".repeat(25) + "end."
        val raw = "<h1>Chapter 1</h1><p>FOO $sentence</p><img src=\"p.jpg\"><!-- comment --><script>bad()</script>"

        for (case in listOf("image" to false, "mixed" to false, "video" to false, "novel" to true)) {
            val (contentType, isCheckpoint) = case
            val config = cfg(
                target = RenderTarget.WEB_VIEW,
                hideTitle = true,
                forceLowercase = true,
                blockMedia = true,
                keepEmbeddedJs = false,
            ).copy(contentType = contentType, isCheckpoint = isCheckpoint)

            val result = pipeline.process(raw, config)
            assertTrue(result.text.contains("<h1>Chapter 1</h1>"), "title preserved for $case")
            assertTrue(result.text.contains("FOO"), "regex & lowercase skipped for $case")
            assertFalse(result.text.contains("BAR"), "regex skipped for $case")
            assertFalse(result.text.contains("<br>"), "autoSplit skipped for $case")
            assertTrue(result.text.contains("<img"), "blockMedia skipped for $case")
            assertFalse(result.text.contains("<!--"), "comments still sanitized for $case")
            assertFalse(result.text.contains("<script"), "scripts still sanitized for $case")
        }
    }
}
