package mihon.presentation.source

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mihon.source.model.PluginHomepage
import mihon.source.model.PluginHomepageAction
import mihon.source.model.PluginHomepageEntry
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun PluginHomepageActions(
    homepage: PluginHomepage,
    selectedAction: PluginHomepageAction?,
    enabled: Boolean,
    onClick: (PluginHomepageAction) -> Unit,
) {
    homepage.entries.forEach { entry ->
        key(entry.action) {
            val (title, icon) = when (entry) {
                PluginHomepageEntry.Popular -> stringResource(MR.strings.popular) to Icons.Filled.Favorite
                PluginHomepageEntry.Latest -> stringResource(MR.strings.latest) to Icons.Outlined.NewReleases
                is PluginHomepageEntry.Custom -> entry.title to Icons.AutoMirrored.Outlined.Label
            }
            FilterChip(
                selected = entry.action == selectedAction,
                onClick = { onClick(entry.action) },
                modifier = Modifier.widthIn(max = 240.dp),
                enabled = enabled,
                leadingIcon = {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
                label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}
