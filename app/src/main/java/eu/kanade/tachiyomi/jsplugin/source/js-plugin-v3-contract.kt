@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.source

import eu.kanade.tachiyomi.source.model.ChapterContent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** The runtime validates V3 capabilities; this boundary maps its canonical policy to native reader state. */
internal fun parseV3ChapterContent(result: JsonObject): ChapterContent {
    val state = result["state"].canonicalString()
    require(state == "ready" || state == "checkpoint") { "Invalid chapter state" }
    val contentType = result["contentType"].canonicalString()
    require(contentType in setOf("novel", "mixed", "image", "video")) { "Invalid chapter content type" }
    val message = result["message"]?.canonicalString()
    require(state != "checkpoint" || !message.isNullOrBlank()) { "Missing canonical checkpoint message" }
    val noCache = result["noCache"]?.canonicalBoolean() ?: false
    val noPrefetch = result["noPrefetch"]?.canonicalBoolean() ?: false
    return ChapterContent(
        state = state,
        type = contentType,
        html = result["html"].canonicalString(),
        noCache = state == "checkpoint" || noCache,
        noPrefetch = state == "checkpoint" || noPrefetch,
        checkpointMessage = message,
        origin = result["origin"]?.takeUnless { it == JsonNull }?.canonicalString(),
        injectDocumentStartJavaScript = result["injectDocumentStartJavaScript"]?.canonicalString(),
    )
}
