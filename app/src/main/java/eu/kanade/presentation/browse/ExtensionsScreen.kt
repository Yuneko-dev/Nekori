package eu.kanade.presentation.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GetApp
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.browse.components.BaseBrowseItem
import eu.kanade.presentation.browse.components.ExtensionIcon
import eu.kanade.presentation.browse.components.ExtensionPill
import eu.kanade.presentation.browse.components.PluginTypePill
import eu.kanade.presentation.browse.components.contentWarningLabel
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionScreenState
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionUiModel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.components.material.topSmallPaddingValues
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.header
import tachiyomi.presentation.core.util.plus

@Composable
fun ExtensionScreen(
    state: ExtensionScreenState,
    contentPadding: PaddingValues,
    onOpenWebView: (Extension.JsPlugin) -> Unit,
    onInstallOrUpdate: (Extension.JsPlugin) -> Unit,
    onUninstallExtension: (Extension.JsPlugin) -> Unit,
    onOpenExtension: (Extension.JsPlugin) -> Unit,
    onClickUpdateAll: () -> Unit,
    onRefresh: () -> Unit,
    onEmptyReposAction: () -> Unit,
) {
    PullRefresh(
        refreshing = state.isRefreshing,
        onRefresh = onRefresh,
        enabled = !state.isLoading,
    ) {
        when {
            state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
            state.isEmpty -> {
                val msg = if (!state.searchQuery.isNullOrEmpty()) {
                    MR.strings.no_results_found
                } else {
                    MR.strings.empty_screen
                }
                EmptyScreen(
                    stringRes = msg,
                    modifier = Modifier.padding(contentPadding),
                    actions = listOf(
                        EmptyScreenAction(
                            stringRes = MR.strings.extensionStores,
                            icon = Icons.Outlined.Settings,
                            onClick = onEmptyReposAction,
                        ),
                    ),
                )
            }
            else -> FastScrollLazyColumn(
                contentPadding = contentPadding + topSmallPaddingValues,
            ) {
                state.items.forEach { (header, items) ->
                    item(
                        contentType = "header",
                        key = "extensionHeader-${header.hashCode()}",
                    ) {
                        ExtensionHeader(header, onClickUpdateAll, Modifier.animateItem())
                    }

                    items(
                        items = items,
                        contentType = { "item" },
                        key = { it.key },
                    ) { item ->
                        ExtensionItem(
                            modifier = Modifier.animateItem(),
                            item = item,
                            onOpenWebView = onOpenWebView,
                            onInstallOrUpdate = onInstallOrUpdate,
                            onUninstallExtension = onUninstallExtension,
                            onOpenExtension = onOpenExtension,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtensionItem(
    item: ExtensionUiModel.Item,
    onOpenWebView: (Extension.JsPlugin) -> Unit,
    onInstallOrUpdate: (Extension.JsPlugin) -> Unit,
    onUninstallExtension: (Extension.JsPlugin) -> Unit,
    onOpenExtension: (Extension.JsPlugin) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (extension, installStep) = item
    BaseBrowseItem(
        modifier = modifier,
        onClickItem = {
            if (extension.isInstalled) onOpenExtension(extension) else onInstallOrUpdate(extension)
        },
        onLongClickItem = {
            if (extension.isInstalled) onUninstallExtension(extension) else onInstallOrUpdate(extension)
        },
        icon = {
            if (installStep.isCompleted()) {
                ExtensionIcon(extension, Modifier.size(40.dp))
            } else {
                Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(40.dp), strokeWidth = 2.dp)
                    ExtensionIcon(extension, Modifier.size(24.dp))
                }
            }
        },
        action = {
            ExtensionItemActions(
                extension = extension,
                installStep = installStep,
                onOpenWebView = onOpenWebView,
                onInstallOrUpdate = onInstallOrUpdate,
                onOpenExtension = onOpenExtension,
            )
        },
    ) {
        ExtensionItemContent(
            item = item,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ExtensionItemContent(
    item: ExtensionUiModel.Item,
    modifier: Modifier = Modifier,
) {
    val (extension, installStep, facts) = item
    Column(
        modifier = modifier.padding(start = MaterialTheme.padding.medium),
    ) {
        Text(
            text = extension.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
        val repoName = extension.repoName
        if (!repoName.isNullOrBlank()) {
            Text(
                text = repoName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (facts.isNotEmpty()) {
                Text(
                    text = facts,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val status = when (installStep) {
                InstallStep.Pending -> MR.strings.ext_pending
                InstallStep.Downloading -> MR.strings.ext_downloading
                InstallStep.Idle, InstallStep.Error -> null
            }
            if (status != null) ExtensionPill(stringResource(status), MaterialTheme.colorScheme.primary)
            PluginTypePill(extension.defaultContentType)
            if (extension.isObsolete) {
                ExtensionPill(stringResource(MR.strings.ext_obsolete), MaterialTheme.colorScheme.error)
            }
            extension.contentWarning.contentWarningLabel?.let { label ->
                ExtensionPill(stringResource(label.title), label.color)
            }
        }
    }
}

@Composable
private fun ExtensionItemActions(
    extension: Extension.JsPlugin,
    installStep: InstallStep,
    onOpenWebView: (Extension.JsPlugin) -> Unit,
    onInstallOrUpdate: (Extension.JsPlugin) -> Unit,
    onOpenExtension: (Extension.JsPlugin) -> Unit,
) {
    if (!installStep.isCompleted()) return

    if (installStep == InstallStep.Error && (!extension.isInstalled || extension.hasUpdate)) {
        IconButton(onClick = { onInstallOrUpdate(extension) }) {
            Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = stringResource(MR.strings.action_retry),
            )
        }
        return
    }

    Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
        if (extension.isInstalled) {
            IconButton(onClick = { onOpenExtension(extension) }) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = stringResource(MR.strings.action_settings),
                )
            }
        }
        if (extension.sources.isNotEmpty()) {
            IconButton(onClick = { onOpenWebView(extension) }) {
                Icon(
                    imageVector = Icons.Outlined.Public,
                    contentDescription = stringResource(MR.strings.action_open_in_web_view),
                )
            }
        }
        if (!extension.isInstalled || extension.hasUpdate) {
            IconButton(onClick = { onInstallOrUpdate(extension) }) {
                Icon(
                    imageVector = Icons.Outlined.GetApp,
                    contentDescription = stringResource(
                        if (extension.isInstalled) MR.strings.ext_update else MR.strings.ext_install,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ExtensionHeader(
    header: ExtensionUiModel.Header,
    onClickUpdateAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = MaterialTheme.padding.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when (header) {
                is ExtensionUiModel.Header.Resource -> stringResource(header.textRes)
                is ExtensionUiModel.Header.Text -> header.text
            },
            modifier = Modifier
                .padding(vertical = 8.dp)
                .weight(1f),
            style = MaterialTheme.typography.header,
        )
        if (header is ExtensionUiModel.Header.Resource && header.textRes == MR.strings.ext_updates_pending) {
            Button(onClick = onClickUpdateAll) {
                Text(stringResource(MR.strings.ext_update_all))
            }
        }
    }
}
