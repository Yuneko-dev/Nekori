package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.presentation.source.PluginSuggestions
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal class PluginSettingsViewModel(
    private val source: JsSource,
    private val inheritedSessionId: String?,
    private val sessions: PluginWorkflowSessions = Injekt.get(),
) : ViewModel() {
    data class Draft(
        val key: String,
        val value: PluginInputValue,
        val valid: Boolean = true,
        val error: Boolean = false,
    )
    data class State(
        val inputs: CanonicalPluginInputs? = null,
        val loading: Boolean = true,
        val loadError: Boolean = false,
        val draft: Draft? = null,
        val saving: Boolean = false,
        val savedRefreshFailed: Boolean = false,
        val baseUrl: String? = null,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private var lease: PluginWorkflowSessions.Lease? = null
    private var job: Job? = null
    private var suggestionController: PluginSuggestions? = null
    val suggestions = MutableStateFlow<Map<String, mihon.presentation.source.PluginInputSuggestions>>(emptyMap())

    init {
        reload()
    }

    fun reload() {
        if (state.value.saving) return
        job?.cancel()
        job = viewModelScope.launch {
            val savedRefreshFailed = state.value.savedRefreshFailed
            mutableState.update { it.copy(loading = true, loadError = false) }
            try {
                val active = lease ?: sessions.acquire(source, inheritedSessionId).also { lease = it }
                if (suggestionController == null) {
                    suggestionController = PluginSuggestions(
                        viewModelScope,
                        source,
                        active.sessionId,
                        PluginInputSchemaKind.SETTING,
                        contextStamp = { source.contextStamp(active.sessionId) },
                        read = { key, query, values ->
                            source.readSuggestions(PluginInputSchemaKind.SETTING, key, query, values, active.sessionId)
                        },
                    ).also { controller ->
                        viewModelScope.launch { controller.state.collect { suggestions.value = it } }
                    }
                }
                readAfterAck(active.sessionId)
            } catch (_: Exception) {
                // A cancelled plugin operation is recoverable only while the screen is still active.
                currentCoroutineContext().ensureActive()
                mutableState.update {
                    it.copy(loading = false, loadError = !savedRefreshFailed, savedRefreshFailed = savedRefreshFailed)
                }
            }
        }
    }

    private suspend fun readAfterAck(sessionId: String) {
        suggestionController?.clear()
        val (inputs, url) = withIOContext {
            val stamp = source.contextStamp(sessionId)
            val inputs = source.readInputs(PluginInputSchemaKind.SETTING, sessionId)
            val url = lease?.source?.getCurrentBaseUrl()
            check(stamp == source.contextStamp(sessionId)) { "Source context changed during settings loading" }
            inputs to url
        }
        currentCoroutineContext().ensureActive()
        mutableState.update {
            it.copy(
                inputs = inputs,
                loading = false,
                loadError = false,
                savedRefreshFailed = false,
                draft = null,
                baseUrl = url,
            )
        }
        // Forwarding uses the same workflow's resolved URL, never a different session's last result.
    }

    fun edit(field: PluginInputNode.Field) {
        val value = state.value.inputs?.values?.get(field.key) ?: return
        suggestionController?.clear()
        mutableState.update { it.copy(draft = Draft(field.key, value)) }
    }

    fun change(value: PluginInputValue) {
        suggestionController?.cancelPending()
        mutableState.update { it.copy(draft = it.draft?.copy(value = value, error = false)) }
    }

    fun valid(valid: Boolean) {
        mutableState.update { it.copy(draft = it.draft?.copy(valid = valid)) }
    }

    fun dismiss() {
        if (state.value.saving) return
        suggestionController?.clear()
        mutableState.update { it.copy(draft = null) }
    }

    fun suggest(query: String) {
        val inputs = state.value.inputs ?: return
        val draft = state.value.draft ?: return
        suggestionController?.query(inputs, inputs.values.put(draft.key, draft.value), draft.key, query)
    }

    fun save() {
        val draft = state.value.draft?.takeIf { it.valid } ?: return
        val active = lease ?: return
        if (state.value.saving) return
        job = viewModelScope.launch {
            mutableState.update { it.copy(saving = true, draft = draft.copy(error = false)) }
            try {
                source.setSetting(draft.key, draft.value, active.sessionId)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(saving = false, draft = draft.copy(error = true)) }
                return@launch
            }
            // Ack is terminal. Later reads fail independently and must never send this Save again.
            mutableState.update {
                val inputs = it.inputs
                it.copy(
                    inputs = inputs?.copy(values = inputs.values.put(draft.key, draft.value)),
                    draft = null,
                    saving = false,
                    loading = true,
                )
            }
            try {
                readAfterAck(active.sessionId)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(loading = false, savedRefreshFailed = true) }
            }
        }
    }

    override fun onCleared() {
        suggestionController?.clear()
        lease?.close()
        super.onCleared()
    }
}
