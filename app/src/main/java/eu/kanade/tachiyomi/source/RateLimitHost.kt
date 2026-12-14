package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.jsplugin.source.JsSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun Source?.rateLimitBaseUrl(): String? = (this as? JsSource)?.baseUrl

/**
 * The host used to key rate-limit pacing/bypass state for this source.
 */
fun Source?.rateLimitHost(): String? = rateLimitBaseUrl()?.toHttpUrlOrNull()?.host
