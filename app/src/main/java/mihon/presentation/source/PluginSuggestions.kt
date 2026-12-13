package mihon.presentation.source

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValues

/** One focused field/request, bounded source/schema/context/value-keyed cache; no settings/revision store. */
internal class PluginSuggestions(
    private val scope: CoroutineScope,
    private val sourceIdentity: Any,
    private val sessionId: String?,
    private val kind: PluginInputSchemaKind,
    private val contextStamp: () -> Long,
    private val read: suspend (String, String, PluginInputValues) -> PersistentList<PluginInputOption>,
) {
    private data class Key(
        val source: Any,
        val sessionId: String?,
        val stamp: Long,
        val kind: PluginInputSchemaKind,
        val schema: CanonicalPluginInputs,
        val values: PluginInputValues,
        val field: String,
        val query: String,
    )
    private val cache = object : LinkedHashMap<Key, PluginInputSuggestions>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, PluginInputSuggestions>?): Boolean =
            size > 200
    }
    private val mutableState = MutableStateFlow<Map<String, PluginInputSuggestions>>(emptyMap())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var failures = 0

    fun clear() {
        cancelPending()
        cache.clear()
        failures = 0
    }

    fun cancelPending() {
        job?.cancel()
        job = null
        mutableState.value = emptyMap()
    }

    fun query(inputs: CanonicalPluginInputs, values: PluginInputValues, field: String, query: String) {
        job?.cancel()
        mutableState.value = emptyMap()
        val trimmed = query.trim()
        if (trimmed.length < 2) return
        val stamp = try {
            contextStamp()
        } catch (_: Exception) {
            return // Replaced/closed source contexts cannot reuse cached suggestions.
        }
        val key = Key(sourceIdentity, sessionId, stamp, kind, inputs, values, field, trimmed)
        cache[key]?.let {
            failures = 0
            mutableState.value = mapOf(field to it)
            return
        }
        job = scope.launch {
            delay((250L * (1L shl failures.coerceAtMost(5))).coerceAtMost(8_000))
            try {
                val options = withTimeout(5_000) { read(field, trimmed, values) }
                currentCoroutineContext().ensureActive()
                if (contextStamp() != key.stamp) return@launch
                val result = PluginInputSuggestions(trimmed, options.take(6).toPersistentList())
                failures = 0
                cache[key] = result
                mutableState.value = mapOf(field to result)
            } catch (_: TimeoutCancellationException) {
                // A suggestion deadline is not an editor/session failure. Do not cache it as a success.
                currentCoroutineContext().ensureActive()
                failures++
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Free text remains usable; failed requests are not cached or logged with authored values.
                currentCoroutineContext().ensureActive()
                failures++
            }
        }
    }
}
