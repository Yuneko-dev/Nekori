package eu.kanade.tachiyomi.ui.browse.source.check

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.util.system.LocaleHelper
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

class SourceCheckScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = metroViewModel<SourceCheckViewModel>()
        val state by viewModel.state.collectAsState()

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(TDMR.strings.source_check_title),
                    navigateUp = navigator::pop,
                    actions = {
                        if (!state.loading) {
                            if (state.running) {
                                TextButton(onClick = viewModel::stop) {
                                    Text(stringResource(TDMR.strings.source_check_stop))
                                }
                            } else {
                                TextButton(onClick = viewModel::start, enabled = state.entries.isNotEmpty()) {
                                    Text(stringResource(TDMR.strings.source_check_start))
                                }
                            }
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { paddingValues ->
            if (state.loading) {
                LoadingScreen()
                return@Scaffold
            }
            LazyColumn(contentPadding = paddingValues) {
                item(key = "summary") {
                    Text(
                        text = when {
                            state.entries.isEmpty() -> stringResource(TDMR.strings.source_check_none)
                            state.running || state.finished -> stringResource(
                                TDMR.strings.source_check_counts,
                                state.okCount,
                                state.problemCount,
                                state.entries.size,
                            )
                            else -> stringResource(TDMR.strings.source_check_explanation, state.entries.size)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                    )
                }
                items(state.shown, key = { it.sourceId }) { entry ->
                    SourceCheckRow(
                        entry = entry,
                        onClick = { navigator.push(BrowseSourceScreen(entry.sourceId, null)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceCheckRow(entry: SourceCheckViewModel.Entry, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = LocaleHelper.getLocalizedDisplayName(entry.lang),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val detail = statusDetail(entry.status)
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.status is SourceCheckStatus.Problem) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }
        Text(
            text = statusLabel(entry.status),
            style = MaterialTheme.typography.labelMedium,
            color = when (entry.status) {
                is SourceCheckStatus.Problem -> MaterialTheme.colorScheme.error
                is SourceCheckStatus.Ok -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(start = MaterialTheme.padding.small),
        )
    }
}

@Composable
private fun statusLabel(status: SourceCheckStatus): String = stringResource(
    when (status) {
        SourceCheckStatus.Waiting -> TDMR.strings.source_check_waiting
        SourceCheckStatus.Checking -> TDMR.strings.source_check_checking
        SourceCheckStatus.NotChecked -> TDMR.strings.source_check_not_checked
        is SourceCheckStatus.Ok -> TDMR.strings.source_check_ok
        is SourceCheckStatus.Problem -> TDMR.strings.source_check_problem
    },
)

@Composable
private fun statusDetail(status: SourceCheckStatus): String? {
    fun seconds(millis: Long) = "%.1f".format(millis / 1000.0)
    return when (status) {
        is SourceCheckStatus.Ok -> stringResource(
            TDMR.strings.source_check_ok_detail,
            status.novels,
            status.chapters,
            seconds(status.millis),
        )
        is SourceCheckStatus.NoNovels -> stringResource(TDMR.strings.source_check_no_novels)
        is SourceCheckStatus.NoChapters -> stringResource(TDMR.strings.source_check_no_chapters, status.title)
        is SourceCheckStatus.Failed -> status.message
        is SourceCheckStatus.TimedOut -> stringResource(
            when (status.step) {
                SourceCheckStatus.Step.FIRST_PAGE -> TDMR.strings.source_check_timeout_list
                SourceCheckStatus.Step.CHAPTERS -> TDMR.strings.source_check_timeout_chapters
            },
            seconds(status.millis),
        )
        else -> null
    }
}
