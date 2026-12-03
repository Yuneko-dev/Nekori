package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.translation.model.TranslationTask
import java.security.MessageDigest

/** Private resume data, never a complete chapter. JSON preserves each HTML slot's bytes and whitespace. */
@Serializable
internal data class TranslationCheckpoint(
    val runId: String,
    val sourceParagraphs: Int,
    val sourceHash: String,
    val recipeHash: String,
    val title: String?,
    val paragraphs: List<String>,
) {
    fun encode(): String = START + Json.encodeToString(this) + END

    /** Null means invalid; zero is a valid title-only checkpoint. Never round a partial chunk down. */
    fun resumeChunkCount(
        task: TranslationTask,
        sourceTitle: String,
        source: List<String>,
        chunkParagraphCounts: List<Int>,
        recipe: String,
    ): Int? {
        // A forced task owns its checkpoint; a normal retry may reuse a matching partial regardless
        // of queue-item identity, preserving the existing non-forced resume behavior.
        if (runId.isBlank() || (task.forceRetranslate && runId != task.runId)) return null
        if (recipeHash != recipe || sourceParagraphs !in 0..source.size) return null
        if (paragraphs.size != sourceParagraphs || chunkParagraphCounts.any { it <= 0 }) return null
        val offsets = chunkParagraphCounts.runningFold(0) { sum, count -> sum + count }
        if (offsets.last() != source.size) return null
        val count = offsets.indexOf(sourceParagraphs).takeIf { it >= 0 } ?: return null
        if (sourceHash != translationFingerprint(listOf(sourceTitle) + source.take(sourceParagraphs))) return null
        return count
    }

    companion object {
        private const val START = "<!--nekori-partial:v1-->\n"
        private const val END = "\n<!--nekori-partial:end-->"

        fun decode(content: String): TranslationCheckpoint? {
            // Legacy/truncated partials have no verifiable source boundary. Do not guess or migrate them.
            if (!content.startsWith(START) || !content.endsWith(END)) return null
            return try {
                Json.decodeFromString<TranslationCheckpoint>(
                    content.substring(START.length, content.length - END.length),
                )
            } catch (_: Exception) {
                // Parser exceptions may contain authored text. Never log them.
                null
            }
        }
    }
}

/** Length-delimited UTF-8, not delimiter-joined text (a slot may itself contain any delimiter). */
internal fun translationFingerprint(values: List<String?>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    values.forEach { value ->
        val bytes = value?.toByteArray(Charsets.UTF_8)
        val length = bytes?.size ?: -1
        repeat(4) { byte -> digest.update((length ushr (24 - byte * 8)).toByte()) }
        if (bytes != null) digest.update(bytes)
    }
    return digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
