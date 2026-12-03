package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import eu.kanade.tachiyomi.ui.reader.setting.ReplacementTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import logcat.LogPriority
import logcat.logcat
import java.util.concurrent.CancellationException

object RegexReplacementsProcessor {
    private val processor = Processor()

    enum class SkipReason { TIMED_OUT, QUARANTINED, CAPACITY, INVALID }

    /** Per-invocation counts only: safe to retain or report without authored rule/content data. */
    data class SkipSummary(
        val timedOut: Int = 0,
        val quarantined: Int = 0,
        val capacity: Int = 0,
        val invalid: Int = 0,
    ) {
        val hasContainmentSkips: Boolean get() = timedOut > 0 || quarantined > 0 || capacity > 0
        val hasSkips: Boolean get() = hasContainmentSkips || invalid > 0

        internal fun withSkipped(reason: SkipReason): SkipSummary = when (reason) {
            SkipReason.TIMED_OUT -> copy(timedOut = timedOut + 1)
            SkipReason.QUARANTINED -> copy(quarantined = quarantined + 1)
            SkipReason.CAPACITY -> copy(capacity = capacity + 1)
            SkipReason.INVALID -> copy(invalid = invalid + 1)
        }
    }

    data class Applied(val text: String, val skips: SkipSummary)

    /**
     * Fail-open replacement processing, shared by the reader, pretranslation and original EPUB export.
     * [onSkipped] is a sanitized UI hook; no pattern, input, replacement or exception message is logged.
     * The wait limit is per rule, not per chapter. Call from a worker, using [applyCancellable] or
     * runInterruptible when coroutine cancellation must also interrupt the synchronous waiter.
     */
    fun apply(
        content: String,
        preferences: ReaderPreferences,
        target: ReplacementTarget? = null,
        onSkipped: (SkipReason) -> Unit = {},
    ): String = processor.apply(content, preferences, target, onSkipped)

    fun applyWithStatus(
        content: String,
        preferences: ReaderPreferences,
        target: ReplacementTarget? = null,
        onSkipped: (SkipReason) -> Unit = {},
    ): Applied = processor.applyWithStatus(content, preferences, target, onSkipped)

    suspend fun applyCancellable(
        content: String,
        preferences: ReaderPreferences,
        target: ReplacementTarget? = null,
        onSkipped: (SkipReason) -> Unit = {},
    ): String = runInterruptible(Dispatchers.Default) { apply(content, preferences, target, onSkipped) }

    /**
     * Editor preview deliberately tests even disabled/unassigned drafts. Matching, compilation,
     * timeout and quarantine are identical to production, including process-wide cross-novel state.
     * Throws typed skip exceptions so the editor can distinguish them from invalid syntax.
     */
    suspend fun testRule(rule: RegexReplacement, sample: String): String = runInterruptible(Dispatchers.Default) {
        processor.testRule(rule, sample)
    }

    // Key only the matcher configuration: changing title/replacement/id/scope or toggling enabled
    // cannot re-arm a timed-out matcher. Whole-word has no effect in native regex mode.
    internal data class MatcherKey(
        val pattern: String,
        val isRegex: Boolean,
        val wholeWord: Boolean,
        val caseSensitive: Boolean,
    ) {
        constructor(rule: RegexReplacement) : this(
            rule.pattern,
            rule.isRegex,
            !rule.isRegex && rule.matchWholeWord,
            rule.caseSensitive,
        )
    }

    internal class Processor(
        private val timeout: RegexTimeout<MatcherKey> = RegexTimeout(),
        private val replace: (RegexReplacement, String, Regex) -> String = { rule, text, regex ->
            rule.replace(text, regex)
        },
    ) {
        private data class CacheKey(val json: String, val target: ReplacementTarget?)
        private class CachedRule(val rule: RegexReplacement) {
            private sealed interface Compilation {
                data object Uncompiled : Compilation
                data class Compiled(val regex: Regex) : Compilation
                data class Failed(val error: Exception) : Compilation
            }

            @Volatile private var compilation: Compilation = Compilation.Uncompiled
            val matcherKey = MatcherKey(rule)

            @Synchronized
            fun regex(): Regex = when (val current = compilation) {
                Compilation.Uncompiled -> try {
                    rule.compile().also { compilation = Compilation.Compiled(it) }
                } catch (error: Exception) {
                    compilation = Compilation.Failed(error)
                    throw error
                }
                is Compilation.Compiled -> current.regex
                is Compilation.Failed -> throw current.error
            }
        }

        private val cache = object : LinkedHashMap<CacheKey, List<CachedRule>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, List<CachedRule>>) = size > 16
        }

        fun applyWithStatus(
            content: String,
            preferences: ReaderPreferences,
            target: ReplacementTarget? = null,
            onSkipped: (SkipReason) -> Unit = {},
        ): Applied {
            var skips = SkipSummary()
            val text = apply(content, preferences, target) { reason ->
                // Record before reporting: ordinary reporting-hook exceptions are intentionally swallowed.
                skips = skips.withSkipped(reason)
                onSkipped(reason)
            }
            return Applied(text, skips)
        }

        fun apply(
            content: String,
            preferences: ReaderPreferences,
            target: ReplacementTarget? = null,
            onSkipped: (SkipReason) -> Unit = {},
        ): String {
            checkCancellation()
            val key = CacheKey(preferences.novelRegexReplacements.get(), target)
            val rules = synchronized(cache) { cache[key] } ?: try {
                // Filter before compiling, keep exact target identity and stable Global -> Novel order.
                // Decode outside the cache lock; potentially slow compilation happens only on workers.
                RegexReplacement.decode(key.json)
                    .filter { it.enabled && it.appliesTo(target) }
                    .sortedBy { if (it.scope == RegexReplacement.GLOBAL) 0 else 1 }
                    .map(::CachedRule)
                    .also { synchronized(cache) { cache[key] = it } }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                notifySkipped(onSkipped, SkipReason.INVALID)
                logcat(LogPriority.WARN) { "Could not decode replacement rules; leaving content unchanged" }
                emptyList()
            }
            var text = content
            for (cached in rules) {
                checkCancellation()
                try {
                    text = execute(cached, text)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: RegexTimeoutException) {
                    notifySkipped(onSkipped, SkipReason.TIMED_OUT)
                    logcat(LogPriority.WARN) { "Replacement rule result skipped after its wait limit" }
                } catch (_: RegexQuarantinedException) {
                    notifySkipped(onSkipped, SkipReason.QUARANTINED)
                } catch (_: RegexCapacityException) {
                    notifySkipped(onSkipped, SkipReason.CAPACITY)
                } catch (_: Exception) {
                    notifySkipped(onSkipped, SkipReason.INVALID)
                    logcat(LogPriority.WARN) { "Could not apply replacement rule" }
                } catch (_: StackOverflowError) {
                    notifySkipped(onSkipped, SkipReason.INVALID)
                    logcat(LogPriority.WARN) { "Replacement rule exceeded the worker stack" }
                }
            }
            checkCancellation()
            return text
        }

        fun testRule(rule: RegexReplacement, sample: String): String = execute(CachedRule(rule), sample)

        private fun execute(cached: CachedRule, text: String): String = timeout.run(cached.matcherKey) {
            replace(cached.rule, text, cached.regex())
        }

        private fun notifySkipped(callback: (SkipReason) -> Unit, reason: SkipReason) {
            try {
                callback(reason)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // UI/reporting hooks must not turn a fail-open replacement into a chapter failure.
            }
        }

        private fun checkCancellation() {
            if (Thread.currentThread().isInterrupted) {
                throw CancellationException("Replacement processing interrupted")
            }
        }
    }
}
