@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin.source

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import tachiyomi.source.model.SourceMetadata

/** Canonical transport data only: no display decoding, source-object spreads or arbitrary memo input. */
internal fun canonicalWorkMetadata(result: JsonObject): SourceMetadata.Work = SourceMetadata.Work(
    title = result["title"]?.canonicalString(),
    cover = result["cover"]?.canonicalString(),
    summary = result["summary"]?.canonicalString(),
    status = result["status"]?.canonicalString(),
    statusLabel = result["statusLabel"]?.canonicalString()?.takeIf(String::isNotBlank),
    alternativeNames = result["alternativeNames"]?.canonicalStringList(),
    authors = result["authors"]?.canonicalStringList(),
    artists = result["artists"]?.canonicalStringList(),
    genres = result["genres"]?.canonicalStringList(),
    ratingOutOfFive = result["ratingOutOfFive"]?.sourceMetadataNumber(),
    contentType = result["contentType"]?.canonicalString(),
)

internal fun canonicalChapterMetadata(result: JsonObject): SourceMetadata.Chapter = SourceMetadata.Chapter(
    title = result["title"]?.canonicalString(),
    cover = result["cover"]?.canonicalString(),
    releasedAt = result["releasedAt"]?.canonicalString(),
    releaseLabel = result["releaseLabel"]?.canonicalString()?.takeIf(String::isNotBlank),
    page = result["page"]?.canonicalString(),
    scanlators = result["scanlators"]?.canonicalStringList(),
    number = result["number"]?.sourceMetadataNumber(),
    contentType = result["contentType"]?.canonicalString(),
)

private fun JsonElement.sourceMetadataNumber(): Double =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf(Double::isFinite)
        ?: throw IllegalArgumentException("Invalid canonical source number")
