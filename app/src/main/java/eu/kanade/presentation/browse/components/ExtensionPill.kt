package eu.kanade.presentation.browse.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun ExtensionPill(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text = text,
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), MaterialTheme.shapes.small)
            .padding(horizontal = MaterialTheme.padding.small, vertical = 2.dp),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.labelSmall,
    )
}

@Composable
internal fun PluginTypePill(contentType: String) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val (label, color) = when (contentType) {
        "image" -> TDMR.strings.plugin_type_image to if (dark) Color(0xFFA7F3D0) else Color(0xFF064E3B)
        "video" -> TDMR.strings.plugin_type_video to if (dark) Color(0xFFDDD6FE) else Color(0xFF4C1D95)
        "mixed" -> TDMR.strings.plugin_type_mixed to if (dark) Color(0xFFA5F3FC) else Color(0xFF164E63)
        else -> return
    }
    ExtensionPill(stringResource(label), color)
}
