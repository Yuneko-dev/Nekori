@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.model

import kotlinx.serialization.Serializable

/** Catalog download locations, deliberately distinct from authored runtime asset output paths. */
@Serializable
data class JsPluginAssets(
    val iconUrl: String = "",
    val customJSUrl: String? = null,
    val customCSSUrl: String? = null,
)

/** The normalized runtime exposes string headers, not a source's raw RequestInit graph. */
@Serializable
data class JsRuntimeImageRequestInit(
    val method: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

/** Authored output paths are not catalog download URLs or native installed filenames. */
@Serializable
data class JsRuntimeAssets(
    val icon: String? = null,
    val customJS: String? = null,
    val customCSS: String? = null,
)

/** Exact V3 runtime metadata; this DTO cannot overwrite catalog download URLs. */
@Serializable
data class JsRuntimeMetadata(
    val apiVersion: Int,
    val id: String,
    val name: String,
    val version: String,
    val lang: String = "",
    val baseUrl: String,
    val defaultContentType: String,
    val contentWarning: Int,
    val imageRequestInit: JsRuntimeImageRequestInit,
    val assets: JsRuntimeAssets? = null,
    val hostPermissions: List<String>? = null,
    val isLNReader: Boolean? = null,
) {
    fun toPlugin(): JsPlugin = JsPlugin(
        id = id,
        name = name,
        version = version,
        lang = lang,
        baseUrl = baseUrl,
        defaultContentType = defaultContentType,
        contentWarning = contentWarning,
        apiVersion = apiVersion,
    )
}

@Serializable
data class JsPluginHostFiles(
    val customJSFile: String? = null,
    val customCSSFile: String? = null,
    val repositoryUrl: String? = null,
)

@Serializable
data class JsPluginCatalogLocations(
    val url: String = "",
    val assets: JsPluginAssets = JsPluginAssets(),
)

/** Versioned cached canonical data remains readable when the JavaScript runtime is unavailable. */
@Serializable
data class JsPluginMetadataCache(
    val schemaVersion: Int,
    val metadata: JsRuntimeMetadata,
    val catalog: JsPluginCatalogLocations? = null,
    val host: JsPluginHostFiles = JsPluginHostFiles(),
)

@Serializable
data class JsPluginCatalogCache(
    val schemaVersion: Int,
    val items: List<JsPlugin>,
)

/**
 * Android-only plugin_list_cache.json:
 * { catalog: { schemaVersion: 1, items: [...] }, host: { pluginId: repositoryUrl } }.
 * Host keys are exact plugin ids; catalog entries remain canonical and contain no native repository bookkeeping.
 * This wrapper is not a package catalog schema and must never be passed to the API normalizer.
 */
@Serializable
internal data class JsPluginAvailableCache(
    val catalog: JsPluginCatalogCache,
    val host: Map<String, String>,
)
