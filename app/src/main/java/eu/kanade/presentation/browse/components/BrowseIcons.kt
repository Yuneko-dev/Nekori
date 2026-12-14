package eu.kanade.presentation.browse.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.error
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private val defaultModifier = Modifier
    .height(40.dp)
    .aspectRatio(1f)

@Composable
fun SourceIcon(
    source: Source,
    modifier: Modifier = Modifier,
    iconUrl: String? = null,
) {
    when {
        source.isStub -> {
            Image(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.error),
                modifier = modifier.then(defaultModifier),
            )
        }
        source.isLocal() -> {
            Image(
                painter = painterResource(R.mipmap.ic_local_source),
                contentDescription = null,
                modifier = modifier.then(defaultModifier),
            )
        }
        else -> {
            val url = iconUrl ?: (Injekt.get<SourceManager>().get(source.id) as? JsSource)?.iconUrl
            if (url.isNullOrBlank()) {
                Image(
                    painter = painterResource(R.mipmap.ic_default_source),
                    contentDescription = null,
                    modifier = modifier.then(defaultModifier),
                )
            } else {
                BrowseIcon(url, modifier.then(defaultModifier), R.mipmap.ic_default_source)
            }
        }
    }
}

@Composable
private fun BrowseIcon(url: String, modifier: Modifier, @DrawableRes errorRes: Int = R.drawable.cover_error) {
    val context = LocalContext.current
    val request = remember(context, url, errorRes) {
        ImageRequest.Builder(context)
            .data(url)
            .crossfade(false)
            // Inflate the fallback only on failure, not when each lazy row enters composition.
            .error(errorRes)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        placeholder = ColorPainter(Color(0x1F888888)),
        modifier = modifier.clip(MaterialTheme.shapes.extraSmall),
    )
}

@Composable
fun ExtensionIcon(
    extension: Extension.JsPlugin,
    modifier: Modifier = Modifier,
) {
    BrowseIcon(extension.iconUrl, modifier)
}
