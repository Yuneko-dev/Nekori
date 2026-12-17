package tachiyomi.source.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull

/** Lossless source metadata, separate from native display fields, user overrides and chapter policy. */
object SourceMetadata {
    const val WORK_KEY = "nekori.source.work.v1"
    const val CHAPTER_KEY = "nekori.source.chapter.v1"

    private val contentTypes = setOf("novel", "mixed", "image", "video")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Serializable
    data class Work(
        val title: String? = null,
        val cover: String? = null,
        val summary: String? = null,
        val status: String? = null,
        val statusLabel: String? = null,
        val alternativeNames: List<String>? = null,
        val authors: List<String>? = null,
        val artists: List<String>? = null,
        val genres: List<String>? = null,
        val ratingOutOfFive: Double? = null,
        val contentType: String? = null,
    ) {
        init {
            require(contentType == null || contentType in contentTypes) { "Invalid source content type" }
            require(ratingOutOfFive == null || (ratingOutOfFive.isFinite() && ratingOutOfFive in 0.0..5.0)) {
                "Invalid source rating"
            }
        }
    }

    @Serializable
    data class Chapter(
        val title: String? = null,
        val cover: String? = null,
        val releasedAt: String? = null,
        val releaseLabel: String? = null,
        val page: String? = null,
        val scanlators: List<String>? = null,
        val number: Double? = null,
        val contentType: String? = null,
    ) {
        init {
            require(contentType == null || contentType in contentTypes) { "Invalid source content type" }
            require(number == null || number.isFinite()) { "Invalid source chapter number" }
        }
    }

    data class ContentHints(
        val workContentType: String? = null,
        val chapterContentType: String? = null,
    ) {
        init {
            require(workContentType == null || workContentType in contentTypes) { "Invalid source content type" }
            require(chapterContentType == null || chapterContentType in contentTypes) { "Invalid source content type" }
        }
    }

    /** Zero-allocation O(1) lookup of stored work contentType without decoding all Work fields. */
    fun workContentType(memo: JsonObject): String? {
        val work = memo[WORK_KEY] as? JsonObject ?: return null
        val primitive = work["contentType"] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content.takeIf { it in contentTypes }
    }

    /** Reads never repair malformed/unknown stored data or expose authored values in a log. */
    fun work(memo: JsonObject): Work? = try {
        (memo[WORK_KEY] as? JsonObject)?.let { value ->
            requireShape(
                value,
                strings = setOf("title", "cover", "summary", "status", "statusLabel", "contentType"),
                arrays = setOf("alternativeNames", "authors", "artists", "genres"),
                numbers = setOf("ratingOutOfFive"),
            )
            json.decodeFromJsonElement(Work.serializer(), value)
        }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun chapter(memo: JsonObject): Chapter? = try {
        (memo[CHAPTER_KEY] as? JsonObject)?.let { value ->
            requireShape(
                value,
                strings = setOf("title", "cover", "releasedAt", "releaseLabel", "page", "contentType"),
                arrays = setOf("scanlators"),
                numbers = setOf("number"),
            )
            json.decodeFromJsonElement(Chapter.serializer(), value)
        }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Null/omitted properties do not update. Empty arrays/strings and numeric zero are supplied values. */
    fun mergeWork(baseMemo: JsonObject, patch: Work): JsonObject =
        merge(
            baseMemo,
            WORK_KEY,
            json.encodeToJsonElement(Work.serializer(), patch) as JsonObject,
            replace = "statusLabel".takeIf { patch.status != null },
        )

    fun mergeChapter(baseMemo: JsonObject, patch: Chapter): JsonObject = merge(
        baseMemo,
        CHAPTER_KEY,
        json.encodeToJsonElement(Chapter.serializer(), patch) as JsonObject,
        replace = when {
            patch.releasedAt != null -> "releaseLabel"
            patch.releaseLabel != null -> "releasedAt"
            else -> null
        },
    )

    /** Caller must supply hydrated owning rows; an unloaded lean row is not authoritative absence. */
    fun contentHints(workMemo: JsonObject, chapterMemo: JsonObject): ContentHints = ContentHints(
        workContentType = work(workMemo)?.contentType,
        chapterContentType = chapter(chapterMemo)?.contentType,
    )

    private fun merge(base: JsonObject, key: String, patch: JsonObject, replace: String? = null): JsonObject {
        if (patch.isEmpty()) return base
        return buildJsonObject {
            base.forEach { (name, value) -> put(name, value) }
            put(
                key,
                buildJsonObject {
                    (base[key] as? JsonObject)?.forEach { (name, value) -> if (name != replace) put(name, value) }
                    patch.forEach { (name, value) -> put(name, value) }
                },
            )
        }
    }

    private fun requireShape(
        value: JsonObject,
        strings: Set<String>,
        arrays: Set<String>,
        numbers: Set<String>,
    ) {
        strings.forEach { key ->
            if (key in value) require((value[key] as? JsonPrimitive)?.isString == true) { "Invalid source string" }
        }
        arrays.forEach { key ->
            if (key in value) {
                val items = value[key] as? JsonArray ?: throw IllegalArgumentException("Invalid source array")
                require(items.all { (it as? JsonPrimitive)?.isString == true }) { "Invalid source array item" }
            }
        }
        numbers.forEach { key ->
            if (key in value) {
                val number = value[key] as? JsonPrimitive
                require(number != null && !number.isString && number.doubleOrNull?.isFinite() == true) {
                    "Invalid source number"
                }
            }
        }
    }
}
