package eu.kanade.presentation.webview

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Cookie
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tab
import androidx.compose.material.icons.outlined.TabUnselected
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.util.system.copyToClipboard
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun BrowserSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        content = content,
    )
}

@Composable
internal fun BrowserLinkMenu(window: BrowserWindow, url: String) {
    val context = LocalContext.current
    val browser = window.tab.browser
    fun dismiss() {
        window.link = null
    }
    BrowserSheet(::dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
            Text(
                url,
                Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            BrowserMenuItem(Icons.Outlined.Tab, TDMR.strings.browser_open_new_tab) {
                dismiss()
                browser.newTab(url)
            }
            BrowserMenuItem(Icons.Outlined.TabUnselected, TDMR.strings.browser_open_background_tab) {
                dismiss()
                browser.newTab(url, background = true)
            }
            BrowserMenuItem(Icons.Outlined.ContentCopy, MR.strings.action_copy_link) {
                dismiss()
                context.copyToClipboard(url, url)
            }
            BrowserMenuItem(Icons.Outlined.Share, MR.strings.action_share) {
                dismiss()
                browser.shareWebpage(context, url)
            }
        }
    }
}

@Composable
internal fun BrowserMenu(tab: BrowserTab, dismiss: () -> Unit) {
    val context = LocalContext.current
    val browser = tab.browser
    val url = tab.window?.url?.let(BrowserUrl::parse)
    BrowserSheet(dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
            BrowserMenuItem(Icons.Outlined.DesktopWindows, TDMR.strings.browser_desktop_site, tab.desktop) {
                dismiss()
                tab.changeDesktop(!tab.desktop)
            }
            BrowserMenuItem(Icons.Outlined.Block, TDMR.strings.browser_strict_mode, browser.strict) {
                browser.changeStrict(!browser.strict)
            }
            BrowserMenuItem(Icons.Outlined.Shield, TDMR.strings.browser_ad_block, browser.adBlock) {
                browser.changeAdBlock(!browser.adBlock)
            }
            if (url != null) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                BrowserMenuItem(Icons.Outlined.Share, MR.strings.action_share) {
                    dismiss()
                    browser.shareWebpage(context, url)
                }
                BrowserMenuItem(Icons.AutoMirrored.Outlined.OpenInNew, MR.strings.action_open_in_browser) {
                    dismiss()
                    browser.openInBrowser(context, url)
                }
                BrowserMenuItem(Icons.Outlined.Cookie, MR.strings.pref_clear_cookies) {
                    dismiss()
                    browser.clearCookies(url)
                }
            }
        }
    }
}

@Composable
private fun BrowserMenuItem(icon: ImageVector, label: StringResource, checked: Boolean? = null, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.semantics {
            if (checked != null) {
                toggleableState = ToggleableState(checked)
                role = Role.Switch
            }
        },
        color = Color.Transparent,
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = if (checked == null) null else ({ Switch(checked, onCheckedChange = null) }),
        ) { Text(stringResource(label)) }
    }
}
