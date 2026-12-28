package eu.kanade.presentation.webview

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

data class BrowserTabItem(
    val id: String,
    val title: String,
    val url: String? = null,
    val requested: Boolean = false,
    val visible: Boolean = false,
    val favicon: Bitmap? = null,
)

internal fun BrowserTabItem.pluginStatus(): StringResource = when {
    visible -> TDMR.strings.browser_plugin_visible
    requested -> TDMR.strings.browser_plugin_waiting
    else -> TDMR.strings.browser_plugin_hidden
}

@Composable
fun BrowserTabsSheet(
    userTabs: List<BrowserTabItem>,
    pluginTabs: List<BrowserTabItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onDismiss: () -> Unit,
) {
    BrowserSheet(onDismiss) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(TDMR.strings.browser_tabs, userTabs.size + pluginTabs.size),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, stringResource(MR.strings.action_close)) }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onNewTab()
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(stringResource(TDMR.strings.browser_new_tab))
                }
            }
            item { BrowserTabHeading(TDMR.strings.browser_user_tabs) }
            items(userTabs, key = { "user:${it.id}" }) { tab ->
                BrowserTabRow(tab, false, tab.id == selectedId, {
                    onDismiss()
                    onSelect(tab.id)
                }, { onClose(tab.id) })
            }
            item { BrowserTabHeading(TDMR.strings.browser_plugin_tabs) }
            if (pluginTabs.isEmpty()) {
                item {
                    Text(
                        stringResource(TDMR.strings.browser_no_plugin_tabs),
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(pluginTabs, key = { "plugin:${it.id}" }) { tab ->
                BrowserTabRow(tab, true, tab.id == selectedId, {
                    onDismiss()
                    onSelect(tab.id)
                }, { onClose(tab.id) })
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun BrowserTabHeading(label: StringResource) {
    Text(
        stringResource(label),
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun BrowserTabRow(
    tab: BrowserTabItem,
    isPlugin: Boolean,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        onClick = onSelect,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { selected = isSelected },
        shape = MaterialTheme.shapes.large,
        color = if (isSelected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (tab.favicon != null) {
                Image(tab.favicon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(24.dp))
            } else {
                Icon(if (isPlugin) Icons.Outlined.Extension else Icons.Outlined.Language, contentDescription = null)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    tab.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isPlugin) {
                    Text(
                        stringResource(tab.pluginStatus()),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (tab.requested) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                } else if (!tab.url.isNullOrBlank()) {
                    Text(
                        tab.url,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Outlined.Close, stringResource(TDMR.strings.browser_close_named_tab, tab.title))
            }
        }
    }
}
