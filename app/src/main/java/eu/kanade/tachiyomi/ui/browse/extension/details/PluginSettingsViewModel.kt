package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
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
import mihon.source.model.inputFields
import tachiyomi.core.common.util.lang.withIOContext

@AssistedInject
internal class PluginSettingsViewModel(
    @Assisted private val source: JsSource,
    @Assisted private val inheritedSessionId: String?,
    private val sessions: PluginWorkflowSessions,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(source: JsSource, inheritedSessionId: String?): PluginSettingsViewModel
    }
    data class Draft(
        val key: String,
        val value: PluginInputValue,
        val valid: Boolean = true,
        val error: Boolean = false,
    )
    data class Choice(val field: PluginInputNode.Field, val value: PluginInputValue)

    data class State(
        val inputs: CanonicalPluginInputs? = null,
        val loading: Boolean = true,
        val loadError: Boolean = false,
        val draft: Draft? = null,
        val saving: Boolean = false,
        val resetting: Boolean = false,
        val resetFailed: Boolean = false,
        val choices: Map<String, Choice> = emptyMap(),
        val choiceErrorKey: String? = null,
        val savedRefreshFailed: Boolean = false,
        val baseUrl: String? = null,
    ) {
        private val ready: Boolean get() = inputs != null && !loadError && !savedRefreshFailed && !resetting
        val canEdit: Boolean get() = ready && !loading && !saving
        val canChoose: Boolean get() = ready && draft == null
        val canReset: Boolean get() = canEdit && draft == null && choices.isEmpty()
        val resetRequiresRestart: Boolean
            get() = inputs?.definitions?.inputFields()?.any {
                it.requiresRestart == true && inputs.values[it.key] != it.defaultValue
            } == true

        fun displayed(field: PluginInputNode.Field): PluginInputValue =
            choices[field.key]?.takeIf { it.field == field }?.value ?: requireNotNull(inputs).values.getValue(field.key)

        fun remainingChoices(key: String, attempted: PluginInputValue): Map<String, Choice> =
            if (choices[key]?.value == attempted) choices - key else choices
    }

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
        if (state.value.saving || state.value.resetting) return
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
                writeNextChoice()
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
                choiceErrorKey = it.choiceErrorKey?.takeIf(inputs.values::containsKey),
                draft = null,
                baseUrl = url,
            )
        }
        // Forwarding uses the same workflow's resolved URL, never a different session's last result.
    }

    private fun editableValue(field: PluginInputNode.Field): PluginInputValue? {
        val current = state.value
        if (!current.canEdit || current.draft != null) return null
        val inputs = current.inputs ?: return null
        if (field !in inputs.definitions.inputFields()) return null
        return inputs.values[field.key]
    }

    fun reset() {
        val active = lease ?: return
        if (!state.value.canReset) return
        mutableState.update { it.copy(resetting = true, resetFailed = false, choiceErrorKey = null) }
        job = viewModelScope.launch {
            try {
                source.resetSettings(active.sessionId)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(resetting = false, resetFailed = true) }
                return@launch
            }
            refreshAfterWrite(active.sessionId)
            mutableState.update { it.copy(resetting = false) }
        }
    }

    fun commitChoice(field: PluginInputNode.Field, value: PluginInputValue) {
        val current = state.value
        if (!current.canChoose || field !in requireNotNull(current.inputs).definitions.inputFields()) return
        if (value == current.displayed(field)) return
        // Display each tap now; serialize writes against freshly resolved definitions.
        mutableState.update {
            it.copy(
                choices = (it.choices - field.key) + (field.key to Choice(field, value)),
                choiceErrorKey = it.choiceErrorKey.takeUnless { key -> key == field.key },
            )
        }
        writeNextChoice()
    }

    private fun writeNextChoice() {
        while (state.value.canEdit && state.value.draft == null) {
            val current = state.value
            val (field, value) = current.choices.values.firstOrNull() ?: return
            val inputs = requireNotNull(current.inputs)
            val stillAvailable = field in inputs.definitions.inputFields()
            if (stillAvailable && inputs.values[field.key] != value) {
                write(field.key, value)
                return
            }
            // A newer setting can remove a field or change its allowed options. Never write the stale choice.
            mutableState.update {
                it.copy(
                    choices = it.choices - field.key,
                    choiceErrorKey = if (stillAvailable) it.choiceErrorKey else field.key,
                )
            }
        }
    }

    fun edit(field: PluginInputNode.Field) {
        val value = editableValue(field) ?: return
        suggestionController?.clear()
        mutableState.update { it.copy(draft = Draft(field.key, value), choiceErrorKey = null) }
    }

    fun change(value: PluginInputValue) {
        if (state.value.saving) return
        suggestionController?.cancelPending()
        mutableState.update { it.copy(draft = it.draft?.copy(value = value, error = false)) }
    }

    fun valid(valid: Boolean) {
        if (state.value.saving) return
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
        if (state.value.inputs?.values?.get(draft.key) == draft.value) return
        write(draft.key, draft.value)
    }

    private fun write(key: String, value: PluginInputValue) {
        val active = lease ?: return
        if (!state.value.canEdit) return
        mutableState.update { it.copy(saving = true, resetFailed = false, draft = it.draft?.copy(error = false)) }
        job = viewModelScope.launch {
            try {
                source.setSetting(key, value, active.sessionId)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.update {
                    val remaining = it.remainingChoices(key, value)
                    it.copy(
                        saving = false,
                        draft = it.draft?.copy(error = true),
                        choices = remaining,
                        choiceErrorKey = if (it.draft == null && key !in remaining) key else it.choiceErrorKey,
                    )
                }
                writeNextChoice()
                return@launch
            }
            mutableState.update {
                val inputs = it.inputs
                it.copy(
                    inputs = inputs?.copy(values = inputs.values.put(key, value)),
                    choices = it.remainingChoices(key, value),
                    choiceErrorKey = it.choiceErrorKey.takeUnless { failed -> failed == key },
                    draft = null,
                    saving = false,
                    loading = true,
                )
            }
            if (refreshAfterWrite(active.sessionId)) writeNextChoice()
        }
    }

    // Retry only the read after a successful save or reset.
    private suspend fun refreshAfterWrite(sessionId: String): Boolean = try {
        readAfterAck(sessionId)
        true
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        mutableState.update { it.copy(loading = false, savedRefreshFailed = true, choices = emptyMap()) }
        false
    }

    override fun onCleared() {
        suggestionController?.clear()
        lease?.close()
        super.onCleared()
    }
}
