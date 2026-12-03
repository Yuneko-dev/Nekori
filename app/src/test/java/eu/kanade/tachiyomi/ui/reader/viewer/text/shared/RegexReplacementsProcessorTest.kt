@file:Suppress("ktlint:standard:max-line-length")

package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RegexReplacementsProcessorTest {

    @Test
    fun `literal replacement preserves dollar signs and backslashes`() {
        val rules = rulesJson(rule("price", "\$5\\item"))
        assertEquals("\$5\\item", RegexReplacementsProcessor.apply("price", prefs(rules)))
    }

    private fun prefs(rulesJson: String): ReaderPreferences {
        val pref: Preference<String> = mockk { every { get() } returns rulesJson }
        return mockk<ReaderPreferences>().apply {
            every { novelRegexReplacements } returns pref
        }
    }

    @Suppress("ktlint:standard:max-line-length")
    private fun rule(
        pattern: String,
        replacement: String,
        isRegex: Boolean = false,
        caseSensitive: Boolean = false,
        matchWholeWord: Boolean = false,
        enabled: Boolean = true,
        title: String = "r",
    ): String {
        // JSON strings only support a fixed escape set; backslashes in the pattern
        // (e.g. `\w`, `\d`) must be doubled so the JSON decoder gives the regex
        // engine back a single backslash.
        val p = pattern.replace("\\", "\\\\").replace("\"", "\\\"")
        val r = replacement.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"title":"$title","pattern":"$p","replacement":"$r","isRegex":$isRegex,"enabled":$enabled,"caseSensitive":$caseSensitive,"matchWholeWord":$matchWholeWord}"""
    }

    private fun rulesJson(vararg rules: String): String = rules.joinToString(prefix = "[", postfix = "]")

    @Test
    fun `empty rules list returns input unchanged`() {
        val result = RegexReplacementsProcessor.apply("hello world", prefs("[]"))
        assertEquals("hello world", result)
    }

    @Test
    fun `blank rules string returns input unchanged`() {
        val result = RegexReplacementsProcessor.apply("hello world", prefs(""))
        assertEquals("hello world", result)
    }

    @Test
    fun `plain literal rule replaces all matches`() {
        val rules = rulesJson(rule("foo", "bar"))
        val result = RegexReplacementsProcessor.apply("foo foo baz", prefs(rules))
        assertEquals("bar bar baz", result)
    }

    @Test
    fun `disabled rule is skipped`() {
        val rules = rulesJson(rule("foo", "bar", enabled = false))
        val result = RegexReplacementsProcessor.apply("foo baz", prefs(rules))
        assertEquals("foo baz", result)
    }

    @Test
    fun `blank pattern is skipped`() {
        val rules = rulesJson(rule("", "bar"))
        val result = RegexReplacementsProcessor.apply("foo baz", prefs(rules))
        assertEquals("foo baz", result)
    }

    @Test
    fun `case-insensitive literal matches different cases`() {
        val rules = rulesJson(rule("foo", "bar", caseSensitive = false))
        val result = RegexReplacementsProcessor.apply("Foo FOO foo", prefs(rules))
        assertEquals("bar bar bar", result)
    }

    @Test
    fun `case-sensitive literal matches exact case only`() {
        val rules = rulesJson(rule("foo", "bar", caseSensitive = true))
        val result = RegexReplacementsProcessor.apply("Foo FOO foo", prefs(rules))
        assertEquals("Foo FOO bar", result)
    }

    @Test
    fun `match whole word does not match substring`() {
        val rules = rulesJson(rule("cat", "dog", matchWholeWord = true))
        val result = RegexReplacementsProcessor.apply("cats are like a cat", prefs(rules))
        assertEquals("cats are like a dog", result)
    }

    @Test
    fun `regex pattern with capture groups`() {
        val rules = rulesJson(rule("(\\w+)@(\\w+)", "$2@$1", isRegex = true))
        val result = RegexReplacementsProcessor.apply("alice@example", prefs(rules))
        assertEquals("example@alice", result)
    }

    @Test
    fun `regex with character class`() {
        val rules = rulesJson(rule("\\d+", "N", isRegex = true))
        val result = RegexReplacementsProcessor.apply("chapter 12 of 345", prefs(rules))
        assertEquals("chapter N of N", result)
    }

    @Test
    fun `multiple rules apply in declaration order`() {
        val rules = rulesJson(
            rule("foo", "bar"),
            rule("bar", "baz"),
        )
        val result = RegexReplacementsProcessor.apply("foo", prefs(rules))
        // foo → bar (rule 1), bar → baz (rule 2). Both rules see the result of the previous.
        assertEquals("baz", result)
    }

    @Test
    fun `invalid regex pattern is skipped, other rules still apply`() {
        val rules = rulesJson(
            rule("[unclosed", "x", isRegex = true),
            rule("foo", "bar"),
        )
        val result = RegexReplacementsProcessor.apply("foo", prefs(rules))
        assertEquals("bar", result)
    }

    @Test
    fun `whole-word pattern with special chars escaped`() {
        val rules = rulesJson(rule("a.b", "X", matchWholeWord = true))
        // Should match the literal "a.b", not any character between a and b
        val result = RegexReplacementsProcessor.apply("a.b azb a.b.c", prefs(rules))
        assertEquals("X azb X.c", result)
    }

    @Test
    fun `replacement with dollar sign in regex mode is treated as group reference`() {
        val rules = rulesJson(rule("(foo)", "[$1]", isRegex = true))
        val result = RegexReplacementsProcessor.apply("foo", prefs(rules))
        assertEquals("[foo]", result)
    }

    @Test
    fun `single rule test hook preserves production replacement semantics`() = kotlinx.coroutines.runBlocking {
        val replacement = RegexReplacement(
            title = "capture",
            pattern = "(foo)",
            replacement = "[$1]",
            isRegex = true,
        )
        assertEquals(
            replacement.replace("foo"),
            RegexReplacementsProcessor.testRule(replacement, "foo"),
        )
    }

    @Test
    fun `single rule test hook bounds work and quarantines a timed out matcher`() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val timeout = RegexTimeout<RegexReplacementsProcessor.MatcherKey>(workerCount = 1, timeoutMs = 50)
        val processor = RegexReplacementsProcessor.Processor(
            timeout = timeout,
            replace = { _, _, _ ->
                entered.countDown()
                while (!release.await(10, TimeUnit.MILLISECONDS)) Unit
                "late"
            },
        )
        val rule = RegexReplacement(title = "slow", pattern = "slow", replacement = "fast")
        try {
            assertThrows(RegexTimeoutException::class.java) { processor.testRule(rule, "input") }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertThrows(RegexQuarantinedException::class.java) { processor.testRule(rule, "input") }
        } finally {
            release.countDown()
            assertTrue(await { timeout.snapshot().outstanding == 0 })
            timeout.close()
        }
    }

    @Test
    fun `single rule test hook rejects work when the bounded executor is full`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val timeout = RegexTimeout<RegexReplacementsProcessor.MatcherKey>(workerCount = 1, timeoutMs = 2_000)
        val processor = RegexReplacementsProcessor.Processor(timeout = timeout)
        val holder = thread(start = true) {
            timeout.run(RegexReplacementsProcessor.MatcherKey("occupied", true, false, false)) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                "done"
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertThrows(RegexCapacityException::class.java) {
                processor.testRule(RegexReplacement(title = "test", pattern = "a", replacement = "b"), "a")
            }
        } finally {
            release.countDown()
            holder.join(2_000)
            timeout.close()
        }
    }

    @Test
    fun `single rule test hook fails safely for invalid patterns and replacements`() {
        val processor = RegexReplacementsProcessor.Processor()
        assertThrows(IllegalArgumentException::class.java) {
            processor.testRule(
                RegexReplacement(title = "invalid pattern", pattern = "[", replacement = "x", isRegex = true),
                "input",
            )
        }
        assertThrows(IndexOutOfBoundsException::class.java) {
            processor.testRule(
                RegexReplacement(title = "invalid replacement", pattern = "(a)", replacement = "$2", isRegex = true),
                "a",
            )
        }
    }

    @Test
    fun `single rule test hook allows stack overflow to become a safe preview failure`() {
        val processor = RegexReplacementsProcessor.Processor(
            replace = { _, _, _ -> throw StackOverflowError("synthetic test failure") },
        )
        assertThrows(StackOverflowError::class.java) {
            processor.testRule(RegexReplacement(title = "test", pattern = "a", replacement = "b"), "a")
        }
    }

    @Test
    fun `timed out rule is skipped and a later rule still applies`() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val skipped = mutableListOf<RegexReplacementsProcessor.SkipReason>()
        val timeout = RegexTimeout<RegexReplacementsProcessor.MatcherKey>(workerCount = 2, timeoutMs = 50)
        val processor = RegexReplacementsProcessor.Processor(
            timeout = timeout,
            replace = { rule, text, regex ->
                if (rule.pattern == "slow") {
                    entered.countDown()
                    while (!release.await(10, TimeUnit.MILLISECONDS)) Unit
                }
                rule.replace(text, regex)
            },
        )
        val rules = rulesJson(rule("slow", "ignored"), rule("foo", "bar"))
        try {
            assertEquals(
                "bar",
                processor.apply("foo", prefs(rules)) { skipped += it },
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(RegexReplacementsProcessor.SkipReason.TIMED_OUT in skipped)
            release.countDown()
        } finally {
            release.countDown()
            timeout.close()
        }
    }

    @Test
    fun `capacity saturation leaves text unchanged and reports each skipped rule`() {
        val timeout = RegexTimeout<RegexReplacementsProcessor.MatcherKey>(workerCount = 1, timeoutMs = 2_000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread(start = true) {
            timeout.run(RegexReplacementsProcessor.MatcherKey("occupy", true, false, false)) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                "done"
            }
        }
        val skipped = mutableListOf<RegexReplacementsProcessor.SkipReason>()
        val processor = RegexReplacementsProcessor.Processor(timeout)
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(
                "foo",
                processor.apply("foo", prefs(rulesJson(rule("foo", "bar"), rule("bar", "baz")))) {
                    skipped += it
                },
            )
            assertEquals(
                listOf(
                    RegexReplacementsProcessor.SkipReason.CAPACITY,
                    RegexReplacementsProcessor.SkipReason.CAPACITY,
                ),
                skipped,
            )
        } finally {
            release.countDown()
            holder.join(2_000)
            timeout.close()
        }
    }

    @Test
    fun `status survives a throwing reporting hook and is an immutable invocation snapshot`() {
        ReplacementContainmentTestFixture().use { fixture ->
            val preferences = prefs(rulesJson(rule("foo", "bar"), rule("bar", "baz")))
            val skipped = fixture.processor.applyWithStatus("foo", preferences) {
                throw IllegalStateException("private callback text")
            }
            assertEquals("foo", skipped.text)
            assertEquals(RegexReplacementsProcessor.SkipSummary(capacity = 2), skipped.skips)
            fixture.finishWork()
            val healthy = fixture.processor.applyWithStatus("foo", preferences)
            assertEquals("baz", healthy.text)
            assertEquals(RegexReplacementsProcessor.SkipSummary(), healthy.skips)
            assertEquals(RegexReplacementsProcessor.SkipSummary(capacity = 2), skipped.skips)
            assertTrue(skipped.skips.hasContainmentSkips)
            assertTrue(!skipped.skips.toString().contains("private"))
        }
    }

    @Test
    fun `status reports quarantine after late completion without retaining rule text`() {
        ReplacementContainmentTestFixture(quarantined = true).use { fixture ->
            val result = fixture.processor.applyWithStatus("foo", prefs(rulesJson(rule("foo", "bar"))))
            assertEquals("foo", result.text)
            assertEquals(RegexReplacementsProcessor.SkipSummary(quarantined = 1), result.skips)
            assertTrue(result.skips.hasContainmentSkips)
            assertTrue(!result.skips.toString().contains("foo"))
        }
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(1)
        }
        return condition()
    }
}
