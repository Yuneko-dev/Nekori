package tachiyomi.presentation.core.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DisabledByDefault
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import tachiyomi.core.common.preference.TriState
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.DISABLED_ALPHA
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun LabeledCheckbox(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    LabeledCheckboxRow(label, ToggleableState(checked), { onCheckedChange(!checked) }, modifier, enabled)
}

@Composable
fun LabeledCheckbox(
    label: String,
    state: TriState,
    onStateChange: (TriState) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val (toggle, description) = when (state) {
        TriState.DISABLED -> ToggleableState.Off to MR.strings.not_selected
        TriState.ENABLED_IS -> ToggleableState.On to TDMR.strings.duplicate_blank_include
        TriState.ENABLED_NOT -> ToggleableState.Indeterminate to TDMR.strings.duplicate_blank_exclude
    }
    val spokenState = stringResource(description)
    LabeledCheckboxRow(
        label,
        toggle,
        { onStateChange(state.next()) },
        modifier.semantics { stateDescription = spokenState },
        enabled,
    )
}

@Composable
private fun LabeledCheckboxRow(
    label: String,
    state: ToggleableState,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
) {
    Row(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .triStateToggleable(state = state, enabled = enabled, role = Role.Checkbox, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        val indicator = Modifier.size(24.dp)
        if (state == ToggleableState.Indeterminate) {
            Icon(
                Icons.Rounded.DisabledByDefault,
                contentDescription = null,
                modifier = indicator,
                tint = if (enabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
                },
            )
        } else {
            Checkbox(state == ToggleableState.On, onCheckedChange = null, modifier = indicator, enabled = enabled)
        }
        Text(text = label)
    }
}
