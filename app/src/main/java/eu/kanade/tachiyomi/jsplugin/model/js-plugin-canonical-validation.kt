@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Check supplied fields before decoding turns an omitted iconUrl into the native empty string.
internal fun validateCanonicalCatalogAssets(element: JsonElement) {
    val envelope = element.canonicalObject()
    val items = requireNotNull(envelope["items"] as? JsonArray) { "Expected canonical catalog items" }
    items.forEach { item ->
        item.canonicalObject()["assets"]?.let(::validateCatalogAssets)
    }
}

private fun validateCatalogAssets(element: JsonElement) {
    val assets = element.canonicalObject()
    assets.onlyKeys("iconUrl", "customJSUrl", "customCSSUrl")
    assets.values.forEach { validateCanonicalDownloadUrl(it.canonicalText()) }
}

/** Canonical-only decoding. Legacy sidecars are opaque input to the API, never interpreted here. */
internal fun decodeCanonicalRuntimeMetadata(body: String): JsRuntimeMetadata {
    val metadata = Json.parseToJsonElement(body).canonicalObject()
    validateRuntimeMetadata(metadata)
    return Json.decodeFromJsonElement(metadata)
}

internal fun decodeCanonicalPluginMetadataCache(body: String): JsPluginMetadataCache {
    val envelope = Json.parseToJsonElement(body).canonicalObject()
    envelope.onlyKeys("schemaVersion", "metadata", "catalog", "host")
    require(envelope["schemaVersion"].canonicalInt() == 1) { "Unsupported plugin metadata cache schema" }
    validateRuntimeMetadata(envelope["metadata"].canonicalObject())
    envelope["catalog"]?.canonicalObject()?.let { catalog ->
        catalog.onlyKeys("url", "assets")
        catalog["url"]?.canonicalText()?.let(::validateCanonicalDownloadUrl)
        catalog["assets"]?.let(::validateCatalogAssets)
    }
    envelope["host"]?.canonicalObject()?.let { host ->
        host.onlyKeys("customJSFile", "customCSSFile", "repositoryUrl")
        host["repositoryUrl"]?.canonicalText()?.takeIf(String::isNotEmpty)?.let(::validateCanonicalDownloadUrl)
        for (field in listOf("customJSFile", "customCSSFile")) {
            host[field]?.canonicalText()?.takeIf(String::isNotEmpty)?.let { path ->
                validateCanonicalAssetPath(path)
                require('/' !in path) { "Host asset reference must be one safe filename" }
            }
        }
    }
    return Json.decodeFromJsonElement(envelope)
}

private fun validateRuntimeMetadata(metadata: JsonObject) {
    metadata.onlyKeys(
        "apiVersion", "id", "name", "version", "lang", "baseUrl", "defaultContentType",
        "contentWarning", "imageRequestInit", "assets", "hostPermissions", "isLNReader",
    )
    require(metadata["apiVersion"].canonicalInt() == 3) { "Unsupported plugin API version" }
    val id = metadata["id"].canonicalText()
    validateCanonicalAssetPath(id)
    require('/' !in id) { "Plugin id must be one safe path component" }
    require(metadata["name"].canonicalText().isNotBlank() && metadata["version"].canonicalText().isNotBlank()) {
        "Missing plugin identity"
    }
    metadata["lang"]?.canonicalText()
    metadata["isLNReader"]?.let { value ->
        require(value == JsonPrimitive(true) || value == JsonPrimitive(false)) { "Expected a canonical boolean" }
    }
    metadata["hostPermissions"]?.let { value ->
        require(value is JsonArray) { "Expected canonical host permissions" }
        value.forEach { require(it.canonicalText().isNotEmpty()) { "Empty host permission" } }
    }
    // Runtime metadata is not an authored Manifest: historical non-HTTP URLs remain exact.
    metadata["baseUrl"].canonicalText()
    require(metadata["defaultContentType"].canonicalText() in setOf("novel", "mixed", "image", "video")) {
        "Invalid plugin content type"
    }
    require(metadata["contentWarning"].canonicalInt() in 0..3) { "Invalid plugin content warning" }
    val request = metadata["imageRequestInit"].canonicalObject()
    request.onlyKeys("method", "headers", "body")
    request["method"]?.canonicalText()
    request["body"]?.canonicalText()
    request["headers"]?.canonicalObject()?.values?.forEach { it.canonicalText() }
    metadata["assets"]?.canonicalObject()?.let { assets ->
        assets.onlyKeys("icon", "customJS", "customCSS")
        assets.values.forEach { validateCanonicalAssetPath(it.canonicalText()) }
    }
}

/** Same lexical artifact-path subset as the API; this does not resolve or rewrite any source path. */
internal fun validateCanonicalAssetPath(path: String) {
    require(
        path.isNotEmpty() &&
            !UNSAFE_ASSET_CHARACTER.containsMatchIn(path) &&
            path.split('/').none { part ->
                part.isEmpty() || part == "." || part == ".." || part.endsWith('.') || part.endsWith(' ') ||
                    RESERVED_ASSET_COMPONENT.containsMatchIn(part)
            },
    ) { "Unsafe plugin-relative asset path" }
}

internal fun validateCanonicalDownloadUrl(value: String) {
    val url = value.toHttpUrlOrNull()
    require(url != null && url.username.isEmpty() && url.password.isEmpty()) {
        "Plugin download URL must be HTTP(S) without credentials"
    }
}

private fun JsonElement?.canonicalObject(): JsonObject =
    this as? JsonObject ?: throw IllegalArgumentException("Expected a canonical object")

private fun JsonElement?.canonicalText(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Expected a canonical string")

private fun JsonElement?.canonicalInt(): Int =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        ?: throw IllegalArgumentException("Expected a canonical integer")

private fun JsonObject.onlyKeys(vararg allowed: String) {
    require(keys.all { it in allowed }) { "Unexpected canonical field" }
}

private val UNSAFE_ASSET_CHARACTER = Regex("""[\u0000-\u001f\u007f<>:"\\|?*#%]""")
private val RESERVED_ASSET_COMPONENT = Regex(
    """^(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)""",
    RegexOption.IGNORE_CASE,
)
