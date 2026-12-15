package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.FilterSuggestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.core.common.preference.TriState
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.CollapsibleBox
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SelectItem
import tachiyomi.presentation.core.components.SortItem
import tachiyomi.presentation.core.components.TextItem
import tachiyomi.presentation.core.components.TriStateItem
import tachiyomi.presentation.core.components.material.Button
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

private const val SUGGESTION_DEBOUNCE_MS = 250L
private const val SUGGESTION_MIN_QUERY_LENGTH = 2
private const val SUGGESTION_TIMEOUT_MS = 5_000L
private const val SUGGESTION_LIMIT = 6
private const val SUGGESTION_MAX_BACKOFF_MS = 8_000L
private const val SUGGESTION_MAX_CACHED_QUERIES = 200

/** Session cache so retyping a query does not ask the plugin again. */
private val filterSuggestionCache = object :
    LinkedHashMap<String, List<FilterSuggestion>>(16, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, List<FilterSuggestion>>?,
    ): Boolean = size > SUGGESTION_MAX_CACHED_QUERIES
}

typealias FilterSuggestionsFetcher = suspend (filterKey: String, query: String) -> List<FilterSuggestion>

@Composable
fun SourceFilterDialog(
    onDismissRequest: () -> Unit,
    filters: FilterList,
    onReset: () -> Unit,
    onFilter: () -> Unit,
    onUpdate: (FilterList) -> Unit,
    onOpenPresets: (() -> Unit)? = null,
    currentSearchQuery: String? = null,
    findDuplicatePreset: (name: String, setAsDefault: Boolean, includeSearchText: Boolean) -> FilterPreset? =
        { _, _, _ -> null },
    onSavePreset: ((name: String, setAsDefault: Boolean, includeSearchText: Boolean, favorite: Boolean) -> Unit)? =
        null,
    onFetchFilterSuggestions: FilterSuggestionsFetcher? = null,
) {
    SourceFilterSheet(
        onDismiss = onDismissRequest,
        onReset = {
            onReset()
            true
        },
        onApply = {
            onFilter()
            onDismissRequest()
        },
        onOpenPresets = onOpenPresets,
        findDuplicatePreset = findDuplicatePreset,
        onSavePreset = onSavePreset,
        currentQuery = currentSearchQuery,
    ) { resetVersion ->
        itemsIndexed(
            items = filters,
            key = { index, filter -> "$resetVersion:${filter.name}:$index" },
        ) { index, filter ->
            FilterItem(
                filter = filter,
                filterPosition = listOf(index),
                resetVersion = resetVersion,
                onFetchFilterSuggestions = onFetchFilterSuggestions,
                onUpdate = { onUpdate(filters) },
            )
        }
    }
}

@Composable
internal fun SourceFilterSheet(
    onDismiss: () -> Unit,
    onReset: () -> Boolean,
    onApply: () -> Unit,
    onOpenPresets: (() -> Unit)? = null,
    findDuplicatePreset: (name: String, setAsDefault: Boolean, includeSearchText: Boolean) -> FilterPreset? =
        { _, _, _ -> null },
    onSavePreset: ((name: String, setAsDefault: Boolean, includeSearchText: Boolean, favorite: Boolean) -> Unit)? =
        null,
    currentQuery: String? = null,
    canSubmit: Boolean = true,
    content: LazyListScope.(reset: Int) -> Unit,
) {
    var save by rememberSaveable { mutableStateOf(false) }
    var reset by rememberSaveable { mutableIntStateOf(0) }
    AdaptiveSheet(onDismissRequest = onDismiss) {
        LazyColumn {
            stickyHeader {
                Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { if (onReset()) reset++ }) {
                            Text(stringResource(MR.strings.action_reset))
                        }
                        if (onSavePreset != null) {
                            IconButton(onClick = { save = true }, enabled = canSubmit) {
                                Icon(Icons.Outlined.Save, stringResource(TDMR.strings.browse_filter_save_preset_cd))
                            }
                        }
                        if (onOpenPresets != null) {
                            IconButton(onClick = onOpenPresets) {
                                Icon(
                                    Icons.Outlined.BookmarkBorder,
                                    stringResource(TDMR.strings.browse_filter_presets_cd),
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Button(onClick = onApply, enabled = canSubmit) {
                            Text(stringResource(MR.strings.action_filter))
                        }
                    }
                    HorizontalDivider()
                }
            }
            content(reset)
        }
    }
    if (save && onSavePreset != null) {
        SavePresetDialog(
            hasSearchText = !currentQuery.isNullOrBlank(),
            findDuplicate = findDuplicatePreset,
            onDismiss = { save = false },
            onSave = { name, default, query, favorite ->
                onSavePreset(name, default, query, favorite)
                save = false
            },
        )
    }
}

@Composable
private fun FilterItem(
    filter: Filter<*>,
    filterPosition: List<Int>,
    resetVersion: Int,
    onFetchFilterSuggestions: FilterSuggestionsFetcher?,
    onUpdate: () -> Unit,
) {
    when (filter) {
        is Filter.Header -> {
            HeadingItem(filter.name)
        }
        is Filter.Separator -> {
            HorizontalDivider()
        }
        is Filter.CheckBox -> {
            CheckboxItem(
                label = filter.name,
                checked = filter.state,
            ) {
                filter.state = !filter.state
                onUpdate()
            }
        }
        is Filter.TriState -> {
            TriStateItem(
                label = filter.name,
                state = filter.state.toTriStateFilter(),
            ) {
                filter.state = filter.state.toTriStateFilter().next().toTriStateInt()
                onUpdate()
            }
        }
        is Filter.Text -> {
            val filterKey = filter.key
            if (filter.autocomplete && filterKey != null && onFetchFilterSuggestions != null) {
                AutocompleteTextItem(
                    filter = filter,
                    filterKey = filterKey,
                    fetch = onFetchFilterSuggestions,
                    resetVersion = resetVersion,
                    onUpdate = onUpdate,
                )
            } else {
                TextItem(
                    label = filter.name,
                    value = filter.state,
                ) {
                    filter.state = it
                    onUpdate()
                }
            }
        }
        is Filter.MultiText -> {
            MultiTextFilterItem(
                filter = filter,
                fetch = onFetchFilterSuggestions,
                resetVersion = resetVersion,
                onUpdate = onUpdate,
            )
        }
        is Filter.Select<*> -> {
            SelectItem(
                label = filter.name,
                options = filter.values,
                selectedIndex = filter.state,
            ) {
                filter.state = it
                onUpdate()
            }
        }
        is Filter.Sort -> {
            CollapsibleBox(
                heading = filter.name,
            ) {
                Column {
                    filter.values.mapIndexed { index, item ->
                        val sortAscending = filter.state?.ascending
                            ?.takeIf { index == filter.state?.index }
                        SortItem(
                            label = item,
                            sortDescending = if (sortAscending != null) !sortAscending else null,
                            onClick = {
                                val ascending = if (index == filter.state?.index) {
                                    !filter.state!!.ascending
                                } else {
                                    filter.state?.ascending ?: true
                                }
                                filter.state = Filter.Sort.Selection(
                                    index = index,
                                    ascending = ascending,
                                )
                                onUpdate()
                            },
                        )
                    }
                }
            }
        }
        is Filter.Group<*> -> {
            CollapsibleBox(
                heading = filter.name,
            ) {
                val children = filter.indexedFilterChildren()
                var query by remember(resetVersion, filterPosition) { mutableStateOf("") }
                Column {
                    if (shouldShowFilterGroupSearch(children)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            placeholder = { Text(stringResource(MR.strings.action_search)) },
                            singleLine = true,
                        )
                    }
                    filterGroupSearchResults(children, query).forEach { child ->
                        key(resetVersion, child.originalIndex) {
                            FilterItem(
                                filter = child.filter,
                                filterPosition = filterPosition + child.originalIndex,
                                resetVersion = resetVersion,
                                onFetchFilterSuggestions = onFetchFilterSuggestions,
                                onUpdate = onUpdate,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutocompleteTextItem(
    filter: Filter.Text,
    filterKey: String,
    fetch: FilterSuggestionsFetcher,
    resetVersion: Int,
    onUpdate: () -> Unit,
) {
    // Keyed on resetVersion too, so Reset clears a draft that never reached filter.state.
    var text by remember(resetVersion, filter.key) { mutableStateOf(filter.state) }
    var fieldBounds by remember { mutableStateOf<Rect?>(null) }
    val autocomplete = rememberAutocompleteField(
        filterKey = filterKey,
        query = text,
        enabled = true,
        fetch = fetch,
    ) { suggestion ->
        text = suggestion.value
        filter.state = suggestion.value
        onUpdate()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { fieldBounds = it.boundsInWindow() },
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { value ->
                    autocomplete.onEdit()
                    text = value
                    filter.state = value
                    onUpdate()
                },
                label = { Text(text = filter.name) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused) {
                            autocomplete.onFocus()
                        } else {
                            autocomplete.onBlur()
                        }
                    },
            )
        }
        FilterSuggestionPopup(
            visible = autocomplete.suggestions.isNotEmpty(),
            suggestions = autocomplete.suggestions,
            label = { it.label },
            onSelect = autocomplete.select,
            onDismiss = autocomplete.dismiss,
            anchorBounds = fieldBounds,
        )
    }
}

@Composable
private fun MultiTextFilterItem(
    filter: Filter.MultiText,
    fetch: FilterSuggestionsFetcher?,
    resetVersion: Int,
    onUpdate: () -> Unit,
) {
    var input by remember(resetVersion, filter.key ?: filter.name) { mutableStateOf("") }
    var fieldBounds by remember { mutableStateOf<Rect?>(null) }

    fun commit(rawText: String) {
        val next = addMultiTextValues(filter.state, rawText.split('\n'))
        if (next != filter.state) {
            filter.state = next
            onUpdate()
        }
        input = ""
    }

    val autocomplete = rememberAutocompleteField(
        filterKey = filter.key,
        query = input,
        enabled = filter.autocomplete,
        fetch = fetch,
    ) { suggestion ->
        commit(suggestion.value)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 4.dp),
    ) {
        if (filter.state.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                filter.state.forEach { chip ->
                    SourceMultiTextChip(
                        label = chip,
                        onEdit = {
                            input = chip
                            filter.state = filter.state - chip
                            onUpdate()
                        },
                        onRemove = {
                            filter.state = filter.state - chip
                            onUpdate()
                        },
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { fieldBounds = it.boundsInWindow() },
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { value ->
                    autocomplete.onEdit()
                    // A newline only arrives via paste, so split it into chips now.
                    if ('\n' in value) {
                        commit(value)
                    } else {
                        input = value
                    }
                },
                label = { Text(text = filter.name) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit(input) }),
                trailingIcon = {
                    IconButton(
                        onClick = { commit(input) },
                        enabled = input.isNotBlank(),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(MR.strings.action_add),
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused) {
                            autocomplete.onFocus()
                        } else {
                            autocomplete.onBlur()
                        }
                    },
            )
        }
        FilterSuggestionPopup(
            visible = autocomplete.suggestions.isNotEmpty(),
            suggestions = autocomplete.suggestions,
            label = { it.label },
            onSelect = autocomplete.select,
            onDismiss = autocomplete.dismiss,
            anchorBounds = fieldBounds,
        )
    }
}

@Composable
internal fun SourceMultiTextChip(
    label: String,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    enabled: Boolean = true,
    selected: Boolean = false,
    editEnabled: Boolean = true,
) {
    InputChip(
        selected = selected,
        enabled = enabled && editEnabled,
        onClick = onEdit,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = {
            Icon(
                Icons.Filled.Close,
                stringResource(MR.strings.action_remove),
                modifier = Modifier.clickable(enabled = enabled, onClick = onRemove).padding(4.dp),
            )
        },
    )
}

private fun addMultiTextValues(
    current: List<String>,
    rawValues: List<String>,
): List<String> {
    val next = current.toMutableList()
    rawValues.forEach { rawValue ->
        val value = rawValue.trim()
        if (value.isNotEmpty() && value !in next) {
            next.add(value)
        }
    }
    return next
}

internal data class IndexedFilterChild(
    val originalIndex: Int,
    val filter: Filter<*>,
)

internal fun Filter.Group<*>.indexedFilterChildren(): List<IndexedFilterChild> =
    state.mapIndexedNotNull { index, child ->
        (child as? Filter<*>)?.let { IndexedFilterChild(index, it) }
    }

internal fun shouldShowFilterGroupSearch(children: List<IndexedFilterChild>): Boolean =
    children.size > FILTER_GROUP_SEARCH_THRESHOLD

internal fun filterGroupSearchResults(
    children: List<IndexedFilterChild>,
    query: String,
): List<IndexedFilterChild> {
    val needle = query.trim()
    if (needle.isEmpty()) return children

    return children.filter { child ->
        child.filter.name.contains(needle, ignoreCase = true) || child.filter.isSet()
    }
}

private const val FILTER_GROUP_SEARCH_THRESHOLD = 15

private fun Filter<*>.isSet(): Boolean =
    when (this) {
        is Filter.TriState -> state != Filter.TriState.STATE_IGNORE
        is Filter.CheckBox -> state
        is Filter.Select<*> -> true
        is Filter.Text -> state.isNotBlank()
        is Filter.MultiText -> state.isNotEmpty()
        is Filter.Sort -> state != null
        // Preserve a group when any nested option is active, without pinning empty groups.
        is Filter.Group<*> ->
            state
                .filterIsInstance<Filter<*>>()
                .any { it.isSet() }
        is Filter.Header, is Filter.Separator -> false
    }

@Composable
internal fun <T> FilterSuggestionPopup(
    visible: Boolean,
    suggestions: List<T>,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    anchorBounds: Rect?,
) {
    if (!visible || anchorBounds == null || suggestions.isEmpty()) return
    val anchor = anchorBounds
    val density = LocalDensity.current
    val gapPx = with(density) { 4.dp.roundToPx() }
    val popupWidth = with(density) { anchor.width.toDp() }
    val positionProvider = remember(anchor, gapPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val left = anchor.left.roundToInt()
                    .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
                val belowTop = anchor.bottom.roundToInt() + gapPx
                val spaceBelow = windowSize.height - belowTop
                val spaceAbove = anchor.top.roundToInt() - gapPx
                val top = if (spaceBelow >= popupContentSize.height || spaceBelow >= spaceAbove) {
                    belowTop
                } else {
                    (anchor.top.roundToInt() - gapPx - popupContentSize.height).coerceAtLeast(0)
                }
                return IntOffset(left, top)
            }
        }
    }

    Popup(
        popupPositionProvider = positionProvider,
        properties = PopupProperties(focusable = false),
        onDismissRequest = onDismiss,
    ) {
        FilterSuggestionList(
            suggestions = suggestions,
            label = label,
            onSelect = onSelect,
            modifier = Modifier.width(popupWidth),
        )
    }
}

@Composable
private fun <T> FilterSuggestionList(
    suggestions: List<T>,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .shadow(4.dp, MaterialTheme.shapes.small)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = MaterialTheme.shapes.small,
            ),
    ) {
        suggestions.forEach { suggestion ->
            Text(
                text = label(suggestion),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(suggestion) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

private class AutocompleteFieldState(
    val suggestions: List<FilterSuggestion>,
    val onFocus: () -> Unit,
    val onBlur: () -> Unit,
    val onEdit: () -> Unit,
    val dismiss: () -> Unit,
    val select: (FilterSuggestion) -> Unit,
)

/**
 * Debounced, stale-safe autocomplete for one filter field.
 *
 * Mirrors the LNReader sheet: suggestions only show while the input is focused, a pick hides them
 * until the next edit or focus, failures back off progressively, and a request that hangs times out
 * into plain free text.
 */
@Composable
private fun rememberAutocompleteField(
    filterKey: String?,
    query: String,
    enabled: Boolean,
    fetch: FilterSuggestionsFetcher?,
    onSelect: (FilterSuggestion) -> Unit,
): AutocompleteFieldState {
    var suggestions by remember(filterKey) { mutableStateOf(emptyList<FilterSuggestion>()) }
    var isFocused by remember(filterKey) { mutableStateOf(false) }
    // A pick closes the list without blurring the input, so only an edit reopens it.
    var isSuppressed by remember(filterKey) { mutableStateOf(false) }
    var consecutiveFailures by remember(filterKey) { mutableIntStateOf(0) }

    val trimmedQuery = query.trim()
    val isActive = enabled && filterKey != null && fetch != null &&
        trimmedQuery.length >= SUGGESTION_MIN_QUERY_LENGTH
    val cacheKey = "$filterKey\u0000$trimmedQuery"

    LaunchedEffect(filterKey, trimmedQuery, enabled) {
        if (!isActive || filterKey == null || fetch == null) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        filterSuggestionCache[cacheKey]?.let {
            suggestions = it
            consecutiveFailures = 0
            return@LaunchedEffect
        }

        val backoffMultiplier = 1L shl consecutiveFailures.coerceAtMost(5)
        delay((SUGGESTION_DEBOUNCE_MS * backoffMultiplier).coerceAtMost(SUGGESTION_MAX_BACKOFF_MS))

        val result = withTimeoutOrNull(SUGGESTION_TIMEOUT_MS) {
            try {
                fetch(filterKey, trimmedQuery)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        if (result == null) {
            consecutiveFailures++
            suggestions = emptyList()
        } else {
            consecutiveFailures = 0
            val limited = result.take(SUGGESTION_LIMIT)
            filterSuggestionCache[cacheKey] = limited
            suggestions = limited
        }
    }

    return AutocompleteFieldState(
        suggestions = if (isFocused && !isSuppressed) suggestions else emptyList(),
        onFocus = {
            isFocused = true
            isSuppressed = false
        },
        onBlur = { isFocused = false },
        onEdit = { isSuppressed = false },
        dismiss = { isSuppressed = true },
        select = { suggestion ->
            onSelect(suggestion)
            isSuppressed = true
        },
    )
}

private fun Int.toTriStateFilter(): TriState {
    return when (this) {
        Filter.TriState.STATE_IGNORE -> TriState.DISABLED
        Filter.TriState.STATE_INCLUDE -> TriState.ENABLED_IS
        Filter.TriState.STATE_EXCLUDE -> TriState.ENABLED_NOT
        else -> TriState.DISABLED
    }
}

private fun TriState.toTriStateInt(): Int {
    return when (this) {
        TriState.DISABLED -> Filter.TriState.STATE_IGNORE
        TriState.ENABLED_IS -> Filter.TriState.STATE_INCLUDE
        TriState.ENABLED_NOT -> Filter.TriState.STATE_EXCLUDE
    }
}
