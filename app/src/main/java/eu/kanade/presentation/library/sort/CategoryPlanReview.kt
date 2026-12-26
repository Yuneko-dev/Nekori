package eu.kanade.presentation.library.sort

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import eu.kanade.tachiyomi.data.library.ai.CategoryPlan
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/** Where each novel would move. Nothing changes before the user applies it. */
@Composable
internal fun CategoryPlanReview(
    plan: CategoryPlan,
    error: String?,
    unanswered: Int,
    contentPadding: PaddingValues,
    onEdit: ((CategoryPlan) -> CategoryPlan) -> Unit,
    onApply: () -> Unit,
    onDiscard: () -> Unit,
) {
    var editedNovelId by rememberSaveable { mutableStateOf<Long?>(null) }
    val (moving, staying) = remember(plan) { plan.items.partition(plan::changes) }
    val changeCount = remember(plan) { plan.changes.size }

    Column(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
        LazyColumn(modifier = Modifier.weight(1f)) {
            if (error != null) {
                item(key = "error") {
                    Text(
                        text = stringResource(TDMR.strings.ai_sort_incomplete, error),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(MaterialTheme.padding.large),
                    )
                }
            }
            if (unanswered > 0) {
                item(key = "unanswered") {
                    Text(
                        text = pluralStringResource(TDMR.plurals.ai_sort_unanswered, unanswered, unanswered),
                        modifier = Modifier.padding(MaterialTheme.padding.large),
                    )
                }
            }
            if (plan.newCategories.isNotEmpty()) {
                item(key = "new") {
                    Column(modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium)) {
                        HeadingItem(TDMR.strings.ai_sort_new_categories)
                        plan.newCategories.forEach { name ->
                            val count = plan.items.count { name in it.suggested }
                            LabeledCheckbox(
                                label = "$name ($count)",
                                checked = name !in plan.rejectedCategories,
                                onCheckedChange = { allowed -> onEdit { it.allowNewCategory(name, allowed) } },
                            )
                        }
                    }
                }
            }
            item(key = "moving") {
                Column {
                    HeadingItem(stringResource(TDMR.strings.ai_sort_moving, moving.size))
                    if (moving.isNotEmpty()) {
                        val all = moving.all { it.isSelected }
                        LabeledCheckbox(
                            label = stringResource(MR.strings.action_select_all),
                            checked = all,
                            onCheckedChange = { onEdit { it.selectAll(!all) } },
                            modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium),
                        )
                    }
                }
            }
            items(moving, key = { it.novelId }) { item ->
                PlanItem(plan, item, onClick = { editedNovelId = item.novelId }) { selected ->
                    onEdit { it.select(item.novelId, selected) }
                }
            }
            if (staying.isNotEmpty()) {
                item(key = "staying") {
                    HeadingItem(stringResource(TDMR.strings.ai_sort_staying, staying.size))
                }
                items(staying, key = { it.novelId }) { item ->
                    PlanItem(plan, item, onClick = { editedNovelId = item.novelId }, onSelect = null)
                }
            }
        }
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            OutlinedButton(onClick = onDiscard) { Text(stringResource(TDMR.strings.ai_sort_discard)) }
            Button(onClick = onApply, enabled = changeCount > 0, modifier = Modifier.weight(1f)) {
                Text(pluralStringResource(TDMR.plurals.ai_sort_apply, changeCount, changeCount))
            }
        }
    }

    plan.items.find { it.novelId == editedNovelId }?.let { item ->
        CategoryPicker(
            item = item,
            categories = plan.availableCategories,
            initial = plan.targetOf(item),
            onDismiss = { editedNovelId = null },
            onConfirm = { categories ->
                editedNovelId = null
                onEdit { it.setCategories(item.novelId, categories) }
            },
        )
    }
}

@Composable
private fun PlanItem(
    plan: CategoryPlan,
    item: CategoryPlan.Item,
    onClick: () -> Unit,
    onSelect: ((Boolean) -> Unit)?,
) {
    val none = stringResource(MR.strings.label_default)
    val current = item.current.joinToString().ifEmpty { none }
    val target = (if (plan.replace) plan.targetOf(item) else item.current + plan.targetOf(item)).joinToString()
    ListItem(
        headlineContent = { Text(item.title) },
        supportingContent = { Text(if (onSelect != null) "$current → $target" else current) },
        leadingContent = onSelect?.let { { Checkbox(checked = item.isSelected, onCheckedChange = it) } },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun CategoryPicker(
    item: CategoryPlan.Item,
    categories: List<String>,
    initial: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    var selected by remember(item.novelId) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                categories.forEach { name ->
                    LabeledCheckbox(
                        label = name,
                        checked = name in selected,
                        onCheckedChange = { selected = if (it) selected + name else selected - name },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) { Text(stringResource(MR.strings.action_ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}
