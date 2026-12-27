package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Native offline data, never a permission grant. HTML bytes and historical downloads stay unchanged. */
internal object ChapterPolicySidecar {
    const val FILE_NAME = "nekori-chapter-policy.json"

    @Serializable
    private data class Envelope(val schemaVersion: Int, val pages: List<Entry>)

    @Serializable
    data class Entry(val file: String, val policy: ChapterContentPolicy)

    fun encode(entries: List<Entry>): String {
        validate(entries)
        return Json.encodeToString(Envelope(1, entries))
    }

    fun decode(text: String): Map<String, ChapterContentPolicy> {
        val envelope = try {
            Json.decodeFromString<Envelope>(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid offline chapter policy")
        }
        require(envelope.schemaVersion == 1) { "Unsupported offline chapter policy version" }
        validate(envelope.pages)
        return envelope.pages.associate { it.file to it.policy }
    }

    fun read(files: List<UniFile>): Map<String, ChapterContentPolicy>? {
        val sidecars = files.filter { it.name == FILE_NAME }
        require(sidecars.size <= 1) { "Duplicate offline chapter policy" }
        return sidecars.singleOrNull()?.openInputStream()?.use { decode(it.bufferedReader().readText()) }
    }

    fun content(
        file: String,
        html: String,
        policies: Map<String, ChapterContentPolicy>?,
        defaultContentType: String? = null,
    ): ChapterContent {
        if (policies == null) return ChapterContent.fromLegacy(html, defaultContentType)
        val policy = requireNotNull(policies[file]) { "Missing offline chapter page policy" }
        return policy.withHtml(html)
    }

    fun write(directory: UniFile, entries: List<Entry>): Int {
        val bytes = encode(entries).toByteArray(Charsets.UTF_8)
        val file = directory.findFile(FILE_NAME) ?: checkNotNull(directory.createFile(FILE_NAME)) {
            "Unable to create offline chapter policy"
        }
        check(file.name == FILE_NAME) { "Unable to preserve offline chapter policy filename" }
        file.openOutputStream().use { it.write(bytes) }
        check(file.openInputStream().use { it.readBytes() }.contentEquals(bytes)) {
            "Offline chapter policy did not persist"
        }
        return bytes.size
    }

    private fun validate(entries: List<Entry>) {
        require(entries.isNotEmpty() && entries.map { it.file }.distinct().size == entries.size) {
            "Invalid offline chapter policy entries"
        }
        entries.forEach { entry ->
            require(
                entry.file.isNotBlank() && entry.file !in setOf(".", "..", FILE_NAME) &&
                    entry.file.none { it == '/' || it == '\\' || it == '\u0000' },
            ) { "Invalid offline chapter policy filename" }
            val policy = entry.policy
            require(policy.state == "ready" && policy.type in setOf("novel", "mixed", "image", "video")) {
                "Invalid offline chapter policy state"
            }
            require(!policy.isCheckpoint) { "Chapter policy forbids offline storage" }
        }
    }
}
