package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.model.TranslationTask

class TranslationCheckpointTest {
    private val source = List(8) { "source $it" }
    private val counts = listOf(3, 3, 2)
    private val task = TranslationTask(chapterId = 1, mangaId = 2, sourceLanguage = "en", targetLanguage = "vi")
        .copy(forceRetranslate = true)

    private fun checkpoint(covered: Int) = TranslationCheckpoint(
        runId = task.runId,
        sourceParagraphs = covered,
        sourceHash = translationFingerprint(listOf("Title") + source.take(covered)),
        recipeHash = "recipe",
        title = "Translated title",
        paragraphs = List(covered) { "translated $it" },
    )

    private fun resume(partial: TranslationCheckpoint, run: TranslationTask = task) =
        partial.resumeChunkCount(run, "Title", source, counts, "recipe")

    @Test
    fun `only exact source boundaries with one output per source slot resume`() {
        listOf(0, 3, 6, 8).map { resume(checkpoint(it)) } shouldBe listOf(0, 1, 2, 3)
        listOf(1, 2, 4, 5, 7, 9, 20).forEach { resume(checkpoint(it)) shouldBe null }
        resume(checkpoint(3).copy(paragraphs = listOf("one"))) shouldBe null
        resume(checkpoint(3).copy(paragraphs = List(7) { "one" })) shouldBe null
    }

    @Test
    fun `retry and reorder keep ownership but a new force in the same millisecond does not`() {
        val retry = task.copy(id = -100, retryCount = 1)
        resume(checkpoint(3), retry) shouldBe 1
        val newForce = TranslationTask(
            chapterId = task.chapterId,
            mangaId = task.mangaId,
            sourceLanguage = task.sourceLanguage,
            targetLanguage = task.targetLanguage,
            createdAt = task.createdAt,
            forceRetranslate = true,
        )
        (newForce.runId == task.runId) shouldBe false
        resume(checkpoint(3), newForce) shouldBe null
    }

    @Test
    fun `a new non forced task can resume a matching partial`() {
        val partial = checkpoint(3)
        val ordinaryRetry = task.copy(forceRetranslate = false, runId = "new-queue-item")
        resume(partial, ordinaryRetry) shouldBe 1
    }

    @Test
    fun `same size source changes title changes recipe drift and changed chunking restart`() {
        val partial = checkpoint(3)
        partial.resumeChunkCount(task, "Title", source.reversed(), counts, "recipe") shouldBe null
        partial.resumeChunkCount(task, "Changed title", source, counts, "recipe") shouldBe null
        partial.resumeChunkCount(task, "Title", source, counts, "new recipe") shouldBe null
        partial.resumeChunkCount(task, "Title", source, listOf(4, 4), "recipe") shouldBe null
    }

    @Test
    fun `private envelope round trips HTML slots newlines entities and blank slots verbatim`() {
        val partial = checkpoint(3).copy(
            title = "A & <B>\nTitle",
            paragraphs = listOf(" <strong>A &amp; B</strong><br>\n\nC ", "", "  &lt;literal&gt;  "),
        )
        TranslationCheckpoint.decode(partial.encode()) shouldBe partial
    }

    @Test
    fun `legacy truncated malformed and trailing data are not resumable`() {
        val encoded = checkpoint(3).encode()
        TranslationCheckpoint.decode("<h1>Title</h1><p>one</p>") shouldBe null
        TranslationCheckpoint.decode(encoded.dropLast(1)) shouldBe null
        TranslationCheckpoint.decode(encoded + "extra") shouldBe null
        TranslationCheckpoint.decode(encoded.replace("\"sourceParagraphs\":3", "\"sourceParagraphs\":null")) shouldBe
            null
    }

    @Test
    fun `hash preserves slot boundaries and distinguishes null from empty`() {
        (translationFingerprint(listOf("a\u0000b", "c")) == translationFingerprint(listOf("a", "b\u0000c"))) shouldBe
            false
        (translationFingerprint(listOf(null)) == translationFingerprint(listOf(""))) shouldBe false
    }
}
