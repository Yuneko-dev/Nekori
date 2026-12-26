package eu.kanade.tachiyomi.data.library.ai

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.translation.AiRetryPolicy
import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.data.translation.LlmGenerator
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.LlmGenerationRequest
import tachiyomi.domain.translation.model.LlmOutputFormat
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.service.TranslationPreferences

/** Runs a [LibrarySortTask] over any number of novels, a batch per request. */
@Inject
class LibrarySorter(
    private val generator: LlmGenerator,
    private val aiSettings: AiSettingsStore,
    private val preferences: TranslationPreferences,
) {
    /**
     * @property unanswered novels the AI gave no usable answer for, even when asked again
     * @property failure why the run ended early, or null when every novel was asked for
     */
    internal data class Outcome(val unanswered: Set<Long>, val failure: LlmResult.Failure? = null)

    /** @throws IllegalArgumentException when the saved guidelines can't be read */
    fun resolveConfig(): AiExecutionConfig = aiSettings.resolveConfig(
        preferences.librarySortProviderId().get(),
        preferences.librarySortGuidelinesId().get(),
    )

    /**
     * Batches run one after the other: a task may build on what earlier batches answered.
     *
     * @param loadNovels reads the text of a batch, so that a large library is never held in memory at once
     * @param onBatch receives the usable answers of a batch, and how many novels have been asked for so far
     */
    internal suspend fun <T> run(
        config: AiExecutionConfig,
        task: LibrarySortTask<T>,
        novelIds: List<Long>,
        loadNovels: suspend (List<Long>) -> List<Manga>,
        onBatch: suspend (answers: Map<Long, T>, done: Int) -> Unit,
    ): Outcome {
        val unanswered = LinkedHashSet<Long>()
        var done = 0
        var lastWasUnreadable = false

        suspend fun ask(ids: List<Long>, isRepeat: Boolean): LlmResult.Failure? {
            val novels = loadNovels(ids)
            val answers = if (novels.isEmpty()) {
                emptyMap()
            } else {
                val answer = request(config, task, novels)
                // One garbled answer is asked for again later. Two in a row are a model that can't do this.
                val isUnreadable = (answer as? Answer.Failed)?.failure?.code == AiErrorCode.STRUCTURED_OUTPUT_INVALID
                if (answer is Answer.Failed && (!isUnreadable || lastWasUnreadable)) return answer.failure
                lastWasUnreadable = isUnreadable
                (answer as? Answer.Read)?.values.orEmpty()
            }
            if (!isRepeat) done += ids.size
            unanswered += ids
            unanswered -= answers.keys
            onBatch(answers, done)
            return null
        }

        var open = novelIds
        var batchSize = BATCH_SIZE
        while (open.isNotEmpty()) {
            val ids = open.take(batchSize)
            val failure = ask(ids, isRepeat = false)
            when {
                failure == null -> open = open.drop(ids.size)
                // A model on the user's own computer may need minutes for a full batch.
                isTooSlow(failure.code, ids.size) -> batchSize = ids.size / 2
                else -> return Outcome(unanswered + open, failure)
            }
        }
        // A model that loses count in a long list usually manages a short one.
        unanswered.toList().chunked(REPEAT_BATCH_SIZE).forEach { ids ->
            ask(ids, isRepeat = true)?.let { return Outcome(unanswered, it) }
        }
        return Outcome(unanswered)
    }

    private sealed interface Answer<out T> {
        data class Read<T>(val values: Map<Long, T>) : Answer<T>
        data class Failed(val failure: LlmResult.Failure) : Answer<Nothing>
    }

    private suspend fun <T> request(
        config: AiExecutionConfig,
        task: LibrarySortTask<T>,
        novels: List<Manga>,
    ): Answer<T> {
        val request = LlmGenerationRequest(
            systemPrompt = task.systemPrompt(config.guidelines.orEmpty()),
            input = sortInput(novels),
            outputFormat = when {
                preferences.librarySortStructuredOutput().get() -> task.outputFormat
                else -> LlmOutputFormat.Text
            },
        )
        val result = AiRetryPolicy.execute(
            retries = preferences.requestRetryCount().get(),
            failureCode = { result ->
                // The same batch would only be too slow again.
                (result as? LlmResult.Failure)?.code?.takeUnless { isTooSlow(it, novels.size) }
            },
        ) { generator.generate(config, request) }
        return when (result) {
            is LlmResult.Failure -> Answer.Failed(result)
            is LlmResult.Success -> try {
                val novelBySortId = novels.withIndex().associate { (index, novel) -> FIRST_SORT_ID + index to novel.id }
                Answer.Read(task.parse(result.text, novelBySortId.keys).mapKeys { novelBySortId.getValue(it.key) })
            } catch (e: InvalidSortAnswerException) {
                Answer.Failed(LlmResult.Failure(e.message.orEmpty(), AiErrorCode.STRUCTURED_OUTPUT_INVALID))
            }
        }
    }

    private fun isTooSlow(code: AiErrorCode, novelCount: Int) =
        code == AiErrorCode.TIMEOUT && novelCount > REPEAT_BATCH_SIZE

    companion object {
        const val BATCH_SIZE = 20
        private const val REPEAT_BATCH_SIZE = 5

        fun requestCount(novelCount: Int): Int = (novelCount + BATCH_SIZE - 1) / BATCH_SIZE
    }
}
