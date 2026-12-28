package eu.kanade.presentation.webview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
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
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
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
        Modifier
            .fillMaxWidth()
            .heightIn(min = TopAppBarDefaults.TopAppBarExpandedHeight)
            .padding(horizontal = 6.dp),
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
                compact = true,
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
    compact: Boolean = false,
) {
    val focusManager = LocalFocusManager.current
    val label = stringResource(TDMR.strings.browser_address)
    val draft = remember(tab.id) { TextFieldState() }
    var editing by remember(tab.id) { mutableStateOf(false) }
    var invalid by remember(tab.id, draft.text) { mutableStateOf(false) }
    val url = tab.url.orEmpty()
    val display = remember(url) {
        BrowserUrl.origin(url)?.removePrefix("https://") ?: url
    }
    val window = userTab.window
    fun submit() {
        val destination = BrowserUrl.fromAddress(draft.text.toString())
        if (destination == null) {
            invalid = true
        } else {
            focusManager.clearFocus()
            onNavigate(destination)
        }
    }
    if (editing) BackHandler { focusManager.clearFocus() }
    val interactions = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val errorMessage = if (invalid) stringResource(TDMR.strings.browser_address_invalid) else null
    BasicTextField(
        state = draft,
        modifier = modifier
            .heightIn(min = if (compact) 48.dp else 56.dp)
            .semantics {
                contentDescription = label
                if (errorMessage != null) error(errorMessage)
            }
            .onFocusChanged {
                if (it.isFocused && !editing) {
                    draft.edit {
                        replace(0, length, url)
                        selection = TextRange(url.length, 0)
                    }
                } else if (!it.isFocused) {
                    draft.clearText()
                    invalid = false
                }
                editing = it.isFocused
            },
        lineLimits = TextFieldLineLimits.SingleLine,
        interactionSource = interactions,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = false),
        onKeyboardAction = { submit() },
        decorator = TextFieldDefaults.decorator(
            state = draft,
            enabled = true,
            lineLimits = TextFieldLineLimits.SingleLine,
            interactionSource = interactions,
            outputTransformation = null,
            contentPadding = TextFieldDefaults.contentPaddingWithoutLabel(top = 6.dp, bottom = 6.dp),
            isError = invalid,
            supportingText = errorMessage?.let { { Text(it) } },
            container = {
                val color = when {
                    invalid -> colors.errorContainer
                    editing -> colors.surfaceContainerHighest
                    else -> colors.surfaceContainerHigh
                }
                Box(Modifier.padding(vertical = if (compact) 4.dp else 0.dp).background(color, CircleShape))
            },
            leadingIcon = {
                val icon = when {
                    editing || window == null -> Icons.Outlined.Search
                    userTab.desktop -> Icons.Outlined.DesktopWindows
                    else -> Icons.Outlined.Language
                }
                Icon(icon, null, Modifier.size(20.dp), tint = colors.primary)
            },
            trailingIcon = if (editing && draft.text.isNotBlank()) {
                {
                    IconButton(onClick = {
                        draft.clearText()
                        invalid = false
                    }) {
                        Icon(
                            Icons.Outlined.Close,
                            stringResource(TDMR.strings.browser_clear_address),
                            Modifier.size(20.dp),
                        )
                    }
                }
            } else if (window != null && !editing) {
                {
                    val loading = window.progress < 100
                    val action = if (loading) MR.strings.action_cancel else MR.strings.action_webview_refresh
                    IconButton(onClick = { if (loading) window.view.stopLoading() else window.view.reload() }) {
                        Icon(
                            if (loading) Icons.Outlined.Close else Icons.Outlined.Refresh,
                            stringResource(action),
                            Modifier.size(20.dp),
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
                        colors.onSurface
                    } else {
                        colors.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = if (showingHost) TextOverflow.StartEllipsis else TextOverflow.Ellipsis,
                )
            },
        ),
    )
}
