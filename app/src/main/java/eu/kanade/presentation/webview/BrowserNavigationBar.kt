package eu.kanade.presentation.webview

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.Badge
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.webview.WebViewViewModel
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun BrowserNavigationBar(browser: WebViewViewModel, onBack: () -> Unit, tabsButton: @Composable () -> Unit) {
    val tab = browser.current
    val window = tab?.window
    var menu by remember(tab) { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(Modifier.fillMaxWidth().navigationBarsPadding(), contentAlignment = Alignment.Center) {
            Row(
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = if (tab != null) Arrangement.SpaceBetween else Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tab != null) {
                    IconButton(onClick = onBack, enabled = window?.canGoBack == true || tab.windows.size > 1) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(MR.strings.action_webview_back))
                    }
                    IconButton(onClick = { window?.view?.goForward() }, enabled = window?.canGoForward == true) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowForward,
                            stringResource(MR.strings.action_webview_forward),
                        )
                    }
                }
                FilledTonalIconButton(onClick = { browser.newTab() }) {
                    Icon(Icons.Outlined.Add, stringResource(TDMR.strings.browser_new_tab))
                }
                tabsButton()
                if (tab != null) {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Outlined.MoreVert, stringResource(MR.strings.action_menu_overflow_description))
                    }
                }
            }
        }
    }
    if (menu && tab != null) BrowserMenu(tab) { menu = false }
}

@Composable
internal fun BrowserTabsButton(count: Int, requests: Int, onClick: () -> Unit) {
    val label = stringResource(TDMR.strings.browser_tabs, count)
    val pending = stringResource(TDMR.strings.browser_request_count, requests)
    Box {
        IconButton(
            onClick = onClick,
            modifier = Modifier.semantics { contentDescription = if (requests > 0) "$label. $pending" else label },
        ) {
            Box(
                Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, MaterialTheme.shapes.extraSmall)
                    .sizeIn(minWidth = 23.dp, minHeight = 23.dp).padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (count > 99) "99+" else count.toString(), style = MaterialTheme.typography.labelMedium)
            }
        }
        if (requests > 0) {
            Badge(Modifier.align(Alignment.TopEnd).padding(top = 4.dp).clearAndSetSemantics {}) {
                Text(requests.toString())
            }
        }
    }
}
