package eu.kanade.presentation.webview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun BrowserToolbar(
    tab: BrowserTabItem,
    userTab: BrowserTab?,
    onClose: () -> Unit,
    onNavigate: (String) -> Unit,
) {
    val window = userTab?.window
    val popup = userTab != null && userTab.windows.size > 1
    val focusManager = LocalFocusManager.current
    var editing by remember(tab.id) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (editing) {
            IconButton(onClick = { focusManager.clearFocus() }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(MR.strings.action_cancel))
            }
        } else {
            IconButton(onClick = onClose) {
                val label = if (popup) MR.strings.action_webview_close_tab else TDMR.strings.browser_close
                Icon(Icons.Outlined.Close, stringResource(label))
            }
        }
        when {
            userTab == null -> {
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        tab.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        tab.url ?: stringResource(tab.pluginStatus()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            window == null && userTab.pendingUrl == null -> {
                Text(
                    stringResource(TDMR.strings.browser_title),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            else -> BrowserAddressField(
                tab,
                userTab,
                onNavigate,
                Modifier.weight(1f).padding(end = 8.dp).onFocusChanged { editing = it.isFocused },
            )
        }
    }
}

@Composable
internal fun BrowserAddressField(
    tab: BrowserTabItem,
    userTab: BrowserTab,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val label = stringResource(TDMR.strings.browser_address)
    var draft by remember(tab.id) { mutableStateOf<TextFieldValue?>(null) }
    var invalid by remember(tab.id) { mutableStateOf(false) }
    val url = tab.url.orEmpty()
    val value = draft ?: TextFieldValue()
    val display = remember(url) {
        BrowserUrl.origin(url)?.removePrefix("https://") ?: url
    }
    val window = userTab.window
    val editing = draft != null
    fun submit() {
        val destination = BrowserUrl.fromAddress(value.text)
        if (destination == null) {
            invalid = true
        } else {
            focusManager.clearFocus()
            draft = null
            onNavigate(destination)
        }
    }
    if (editing) BackHandler { focusManager.clearFocus() }
    TextField(
        value = value,
        onValueChange = {
            draft = it
            invalid = false
        },
        modifier = modifier.semantics { contentDescription = label }.onFocusChanged {
            if (!it.isFocused) {
                draft = null
                invalid = false
            } else if (draft == null) {
                draft = TextFieldValue(url, TextRange(url.length, 0))
            }
        },
        leadingIcon = {
            val icon = when {
                editing || window == null -> Icons.Outlined.Search
                userTab.desktop -> Icons.Outlined.DesktopWindows
                else -> Icons.Outlined.Language
            }
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        },
        trailingIcon = if (editing && value.text.isNotBlank()) {
            {
                IconButton(onClick = {
                    draft = TextFieldValue()
                    invalid = false
                }) {
                    Icon(Icons.Outlined.Close, stringResource(TDMR.strings.browser_clear_address))
                }
            }
        } else if (window != null && !editing) {
            {
                val loading = window.progress < 100
                IconButton(onClick = { if (loading) window.view.stopLoading() else window.view.reload() }) {
                    Icon(
                        if (loading) Icons.Outlined.Close else Icons.Outlined.Refresh,
                        stringResource(if (loading) MR.strings.action_cancel else MR.strings.action_webview_refresh),
                    )
                }
            }
        } else {
            null
        },
        placeholder = {
            val showingHost = !editing && display.isNotEmpty()
            Text(
                if (showingHost) display else label,
                color = if (showingHost) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = if (showingHost) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
            )
        },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        singleLine = true,
        isError = invalid,
        supportingText = if (invalid) ({ Text(stringResource(TDMR.strings.browser_address_invalid)) }) else null,
        shape = CircleShape,
        textStyle = MaterialTheme.typography.bodyMedium,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onGo = { submit() }),
    )
}
