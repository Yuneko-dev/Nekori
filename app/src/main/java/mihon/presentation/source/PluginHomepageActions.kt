package mihon.presentation.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
            when (entry) {
                is PluginHomepageEntry.Custom -> OutlinedCard(
                    onClick = { onClick(entry.action) },
                    modifier = Modifier.semantics { selected = entry.action == selectedAction },
                    enabled = enabled,
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = if (entry.action ==
                            selectedAction
                        ) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                    ),
                ) {
                    Row(
                        Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Label, null, Modifier.size(FilterChipDefaults.IconSize))
                        Text(entry.title, style = MaterialTheme.typography.labelLarge)
                    }
                }
                else -> FilterChip(
                    selected = entry.action == selectedAction,
                    enabled = enabled,
                    onClick = { onClick(entry.action) },
                    leadingIcon = {
                        Icon(
                            if (entry ==
                                PluginHomepageEntry.Popular
                            ) {
                                Icons.Outlined.Favorite
                            } else {
                                Icons.Outlined.NewReleases
                            },
                            null,
                            Modifier.size(FilterChipDefaults.IconSize),
                        )
                    },
                    label = {
                        Text(
                            stringResource(
                                if (entry ==
                                    PluginHomepageEntry.Popular
                                ) {
                                    MR.strings.popular
                                } else {
                                    MR.strings.latest
                                },
                            ),
                        )
                    },
                )
            }
        }
    }
}
