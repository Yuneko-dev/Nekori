package eu.kanade.presentation.library.sort

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.tachiyomi.data.library.ai.CategoryPlan
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.Task
import eu.kanade.tachiyomi.ui.library.sort.LibrarySortViewModel.Scope
import eu.kanade.tachiyomi.ui.library.sort.LibrarySortViewModel.State
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import eu.kanade.tachiyomi.data.library.ai.LibrarySortManager.State as RunState

@Composable
fun LibrarySortScreenContent(
    state: State,
    run: RunState,
    navigateUp: () -> Unit,
    onChange: ((State) -> State) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit,
    onEditPlan: ((CategoryPlan) -> CategoryPlan) -> Unit,
    onApplyPlan: () -> Unit,
    onUndo: () -> Unit,
    onSortByRanking: () -> Unit,
    onDeleteRanking: () -> Unit,
    onDeleteMoods: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(TDMR.strings.ai_sort_title),
                navigateUp = navigateUp,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        when (run) {
            RunState.Idle -> Setup(
                state = state,
                contentPadding = contentPadding,
                onChange = onChange,
                onStart = onStart,
                onSortByRanking = onSortByRanking,
                onDeleteRanking = onDeleteRanking,
                onDeleteMoods = onDeleteMoods,
                onOpenSettings = onOpenSettings,
            )
            is RunState.Running -> Message(
                text = stringResource(TDMR.strings.ai_sort_progress, run.done, run.total),
                contentPadding = contentPadding,
                progress = { if (run.total == 0) 0f else run.done.toFloat() / run.total },
            ) {
                OutlinedButton(onClick = onStop) { Text(stringResource(TDMR.strings.ai_sort_stop)) }
            }
            is RunState.Review -> CategoryPlanReview(
                plan = run.plan,
                error = run.error,
                unanswered = run.unanswered,
                contentPadding = contentPadding,
                onEdit = onEditPlan,
                onApply = onApplyPlan,
                onDiscard = onReset,
            )
            is RunState.Applying -> Message(stringResource(TDMR.strings.ai_sort_applying), contentPadding) {
                CircularProgressIndicator()
            }
            is RunState.Applied -> Message(
                text = pluralStringResource(
                    TDMR.plurals.ai_sort_applied,
                    run.change.novelCount,
                    run.change.novelCount,
                ),
                contentPadding = contentPadding,
            ) {
                OutlinedButton(onClick = onUndo) { Text(stringResource(MR.strings.action_undo)) }
                Button(onClick = onReset) { Text(stringResource(MR.strings.action_ok)) }
            }
            is RunState.Saved -> Message(
                text = listOfNotNull(
                    pluralStringResource(TDMR.plurals.ai_sort_saved, run.novelCount, run.novelCount),
                    run.unanswered.takeIf { it > 0 }
                        ?.let { pluralStringResource(TDMR.plurals.ai_sort_unanswered, it, it) },
                    run.error,
                ).joinToString("\n\n"),
                contentPadding = contentPadding,
            ) {
                Button(onClick = onReset) { Text(stringResource(TDMR.strings.ai_sort_show_results)) }
            }
            is RunState.Failed -> Message(run.message, contentPadding) {
                Button(onClick = onReset) { Text(stringResource(MR.strings.action_ok)) }
            }
        }
    }
}

@Composable
private fun Message(
    text: String,
    contentPadding: PaddingValues,
    progress: (() -> Float)? = null,
    actions: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(MaterialTheme.padding.large),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, textAlign = TextAlign.Center)
        if (progress != null) LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
        actions()
    }
}

@Composable
private fun Setup(
    state: State,
    contentPadding: PaddingValues,
    onChange: ((State) -> State) -> Unit,
    onStart: () -> Unit,
    onSortByRanking: () -> Unit,
    onDeleteRanking: () -> Unit,
    onDeleteMoods: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    LazyColumnWithAction(
        contentPadding = contentPadding,
        actionLabel = stringResource(
            when (state.task) {
                Task.CATEGORIES -> TDMR.strings.ai_sort_suggest
                Task.RANKING -> TDMR.strings.ai_sort_rank
                Task.MOODS -> TDMR.strings.ai_sort_find_moods
            },
        ),
        actionEnabled = state.canStart,
        onClickAction = onStart,
    ) {
        item(key = "task") { TaskPicker(state.task) { task -> onChange { it.copy(task = task) } } }
        item(key = "provider") {
            Column(modifier = Modifier.padding(horizontal = MaterialTheme.padding.large)) {
                Text(
                    text = if (state.isConfigured) {
                        stringResource(
                            TDMR.strings.ai_sort_requests,
                            state.openCount,
                            state.requestCount,
                            state.providerName,
                        )
                    } else {
                        stringResource(TDMR.strings.ai_sort_not_configured)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onOpenSettings) { Text(stringResource(TDMR.strings.pref_category_ai)) }
            }
        }
        item(key = "scope") { ScopePicker(state) { scope -> onChange { it.copy(scope = scope) } } }
        when (state.task) {
            Task.CATEGORIES -> item(key = "categories") { CategoryOptions(state, onChange) }
            Task.RANKING -> ranking(state, onChange, onSortByRanking, onDeleteRanking)
            Task.MOODS -> moods(state, onChange, onDeleteMoods)
        }
    }
}

@Composable
private fun TaskPicker(selected: Task, onSelect: (Task) -> Unit) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
    ) {
        Task.entries.forEachIndexed { index, task ->
            SegmentedButton(
                selected = task == selected,
                onClick = { onSelect(task) },
                shape = SegmentedButtonDefaults.itemShape(index, Task.entries.size),
            ) {
                Text(
                    stringResource(
                        when (task) {
                            Task.CATEGORIES -> MR.strings.categories
                            Task.RANKING -> TDMR.strings.ai_sort_task_ranking
                            Task.MOODS -> TDMR.strings.ai_sort_task_moods
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun ScopePicker(state: State, onSelect: (Scope) -> Unit) {
    Column {
        HeadingItem(TDMR.strings.ai_sort_scope)
        state.novelsByScope.forEach { (scope, novels) ->
            val name = when (scope) {
                Scope.SELECTION -> stringResource(TDMR.strings.ai_sort_scope_selection)
                Scope.UNCATEGORIZED -> stringResource(TDMR.strings.ai_sort_scope_uncategorized)
                Scope.CATEGORY -> state.categoryName
                Scope.LIBRARY -> stringResource(TDMR.strings.ai_sort_scope_library)
            }
            RadioItem(label = "$name (${novels.size})", selected = scope == state.scope) { onSelect(scope) }
        }
    }
}

@Composable
private fun CategoryOptions(state: State, onChange: ((State) -> State) -> Unit) {
    Column {
        HeadingItem(MR.strings.categories)
        CheckboxItem(stringResource(TDMR.strings.ai_sort_allow_new), state.allowNewCategories) {
            onChange { it.copy(allowNewCategories = !it.allowNewCategories) }
        }
        if (state.allowNewCategories) {
            SliderItem(
                value = state.maxNewCategories,
                valueRange = 1..15,
                label = stringResource(TDMR.strings.ai_sort_max_new),
                onChange = { value -> onChange { it.copy(maxNewCategories = value) } },
            )
        }
        SliderItem(
            value = state.maxPerNovel,
            valueRange = 1..5,
            label = stringResource(TDMR.strings.ai_sort_max_per_novel),
            onChange = { value -> onChange { it.copy(maxPerNovel = value) } },
        )
        if (state.scope != Scope.UNCATEGORIZED) {
            CheckboxItem(stringResource(TDMR.strings.ai_sort_replace), state.replace) {
                onChange { it.copy(replace = !it.replace) }
            }
        }
        CheckboxItem(stringResource(TDMR.strings.ai_sort_examples), state.withExamples) {
            onChange { it.copy(withExamples = !it.withExamples) }
        }
        TextInput(state.instructions, TDMR.strings.ai_sort_instructions, TDMR.strings.ai_sort_instructions_hint) {
            onChange { state -> state.copy(instructions = it) }
        }
    }
}

private fun LazyListScope.ranking(
    state: State,
    onChange: ((State) -> State) -> Unit,
    onSortByRanking: () -> Unit,
    onDeleteRanking: () -> Unit,
) {
    item(key = "wish") {
        Column {
            TextInput(state.wish, TDMR.strings.ai_sort_wish, TDMR.strings.ai_sort_wish_hint) {
                onChange { state -> state.copy(wish = it) }
            }
            if (state.savedWishes.isNotEmpty()) {
                SettingsChipRow(TDMR.strings.ai_sort_saved_rankings) {
                    state.savedWishes.forEach { wish ->
                        FilterChip(
                            selected = wish == state.wish.trim(),
                            onClick = { onChange { it.copy(wish = wish) } },
                            label = { Text(wish) },
                        )
                    }
                }
            }
            AgainItem(state, onChange)
        }
    }
    val ranked = state.rankedNovels
    if (ranked.isEmpty()) return
    item(key = "ranking-actions") {
        Column(modifier = Modifier.padding(horizontal = MaterialTheme.padding.large)) {
            HorizontalDivider()
            Button(onClick = onSortByRanking, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(TDMR.strings.ai_sort_use_ranking))
            }
            TextButton(onClick = onDeleteRanking, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(TDMR.strings.ai_sort_delete_ranking))
            }
        }
    }
    items(ranked, key = { (novel, _) -> novel.id }) { (novel, rank) ->
        ListItem(
            headlineContent = { Text(novel.title) },
            supportingContent = rank.reason.takeIf(String::isNotEmpty)?.let { { Text(it) } },
            trailingContent = { Text("${rank.score}", style = MaterialTheme.typography.titleMedium) },
        )
    }
}

private fun LazyListScope.moods(
    state: State,
    onChange: ((State) -> State) -> Unit,
    onDeleteMoods: () -> Unit,
) {
    item(key = "moods") {
        Column {
            TextInput(state.moods, TDMR.strings.ai_sort_moods, TDMR.strings.ai_sort_moods_hint) {
                onChange { state -> state.copy(moods = it) }
            }
            AgainItem(state, onChange)
            InfoWidget(stringResource(TDMR.strings.ai_sort_moods_info))
        }
    }
    val novels = state.novels.filter { it.id in state.foundMoods }
    if (novels.isEmpty()) return
    item(key = "mood-actions") {
        TextButton(
            onClick = onDeleteMoods,
            modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.large),
        ) {
            Text(stringResource(TDMR.strings.ai_sort_delete_moods))
        }
    }
    items(novels, key = { it.id }) { novel ->
        ListItem(
            headlineContent = { Text(novel.title) },
            supportingContent = { Text(state.foundMoods.getValue(novel.id).joinToString()) },
        )
    }
}

@Composable
private fun AgainItem(state: State, onChange: ((State) -> State) -> Unit) {
    CheckboxItem(stringResource(TDMR.strings.ai_sort_again), state.again) { onChange { it.copy(again = !it.again) } }
}

@Composable
private fun TextInput(value: String, label: StringResource, hint: StringResource, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        supportingText = { Text(stringResource(hint)) },
        maxLines = 5,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.large, vertical = MaterialTheme.padding.small),
    )
}
