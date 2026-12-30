package eu.kanade.tachiyomi.data.library.ai

import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.data.translation.LlmGenerator
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.model.AIProvider
import tachiyomi.domain.translation.model.AIProviderType
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.LlmGenerationRequest
import tachiyomi.domain.translation.model.LlmOutputFormat
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.service.TranslationPreferences

class LibrarySorterTest {
    private val preferences = TranslationPreferences(InMemoryPreferenceStore())
    private val aiSettings = AiSettingsStore(preferences, Json)
    private val generator = mockk<LlmGenerator>()
    private val sorter = LibrarySorter(generator, aiSettings, preferences)
    private val requests = mutableListOf<LlmGenerationRequest>()
    private val found = mutableMapOf<Long, List<String>>()
    private val progress = mutableListOf<Int>()

    @Test
    fun `a library is asked for in batches of 20`() = runTest {
        answer { ids -> success(ids) }
        run(45) shouldBe LibrarySorter.Outcome(emptySet())
        requests.map { it.ids().size } shouldBe listOf(20, 20, 5)
        progress shouldBe listOf(20, 40, 45)
        found.keys shouldBe (1L..45L).toSet()
        LibrarySorter.requestCount(45) shouldBe 3
        LibrarySorter.requestCount(40) shouldBe 2
        LibrarySorter.requestCount(0) shouldBe 0
    }

    @Test
    fun `novels the AI left out are asked for once more, in small batches`() = runTest {
        answer { ids -> success(ids.filter { it > 7 || (requests.size > 1 && it != 3L) }) }
        run(20) shouldBe LibrarySorter.Outcome(setOf(3))
        requests.map { it.ids().size } shouldBe listOf(20, 5, 2)
        progress shouldBe listOf(20, 20, 20)
        found.keys shouldBe (1L..20L).toSet() - 3
    }

    @Test
    fun `a failure ends the run and keeps what came before it`() = runTest {
        val failure = LlmResult.Failure("No credit", AiErrorCode.QUOTA_EXCEEDED)
        answer { ids -> if (requests.size == 2) failure else success(ids) }
        run(60) shouldBe LibrarySorter.Outcome((21L..60L).toSet(), failure)
        requests shouldHaveSize 2
        found.keys shouldBe (1L..20L).toSet()
    }

    @Test
    fun `a busy provider is asked again`() = runTest {
        preferences.requestRetryCount().set(2)
        answer { ids -> if (requests.size < 3) LlmResult.Failure("Busy", AiErrorCode.RATE_LIMITED) else success(ids) }
        run(5) shouldBe LibrarySorter.Outcome(emptySet())
        requests shouldHaveSize 3
    }

    @Test
    fun `one garbled answer is repeated later, two in a row end the run`() = runTest {
        answer { ids -> if (requests.size == 1) LlmResult.Success("oops") else success(ids) }
        run(25) shouldBe LibrarySorter.Outcome(emptySet())
        requests.map { it.ids().size } shouldBe listOf(20, 5, 5, 5, 5, 5)

        requests.clear()
        answer { LlmResult.Success("oops") }
        val outcome = run(100)
        outcome.failure?.code shouldBe AiErrorCode.STRUCTURED_OUTPUT_INVALID
        outcome.unanswered shouldHaveSize 100
        requests shouldHaveSize 2
    }

    @Test
    fun `a slow model gets smaller batches instead of the same one again`() = runTest {
        preferences.requestRetryCount().set(2)
        val timeout = LlmResult.Failure("timeout", AiErrorCode.TIMEOUT)
        answer { ids -> if (ids.size > 7) timeout else success(ids) }
        run(12) shouldBe LibrarySorter.Outcome(emptySet())
        requests.map { it.ids().size } shouldBe listOf(12, 6, 6)

        requests.clear()
        answer { timeout }
        run(20) shouldBe LibrarySorter.Outcome((1L..20L).toSet(), timeout)
        // Only the smallest batch is worth the usual retries.
        requests.map { it.ids().size } shouldBe listOf(20, 10, 5, 5, 5)
    }

    @Test
    fun `a model that counts from 1 names no novel`() = runTest {
        val counted = (1..20).joinToString(",", """{"novels":[""", "]}") { """{"id":$it,"moods":["Cozy"]}""" }
        answer { LlmResult.Success(counted) }
        run(20) shouldBe LibrarySorter.Outcome((1L..20L).toSet())
        found shouldBe emptyMap()
    }

    @Test
    fun `the answer format is only enforced when the provider can do it`() = runTest {
        answer { ids -> success(ids) }
        run(1)
        preferences.librarySortStructuredOutput().set(false)
        run(1)
        requests[0].outputFormat.shouldBeInstanceOf<LlmOutputFormat.JsonSchema>()
        requests[1].outputFormat shouldBe LlmOutputFormat.Text
    }

    @Test
    fun `sorting has a provider of its own and otherwise takes the first`() {
        aiSettings.saveProvider(provider("a"), "key-a")
        aiSettings.saveProvider(provider("b"), "key-b")
        sorter.resolveConfig().provider?.id shouldBe "a"
        preferences.librarySortProviderId().set("b")
        sorter.resolveConfig().provider?.id shouldBe "b"
        sorter.resolveConfig().apiKey shouldBe "key-b"
    }

    private suspend fun run(count: Int): LibrarySorter.Outcome {
        progress.clear()
        return sorter.run(
            config = AiExecutionConfig(provider("a"), "key"),
            task = MoodSortTask(listOf("Cozy")),
            novelIds = (1L..count).toList(),
            loadNovels = { ids -> ids.map { Manga.create().copy(id = it, title = "Novel $it") } },
            onBatch = { answers, done ->
                found += answers
                progress += done
            },
        )
    }

    /** [result] works with the ids of the library, which a request does not contain. */
    private fun answer(result: (List<Long>) -> LlmResult) {
        coEvery { generator.generate(any(), any()) } answers {
            val request = secondArg<LlmGenerationRequest>()
            requests += request
            result(request.ids())
        }
    }

    private fun LlmGenerationRequest.sortIds(): Map<Long, Long> =
        Json.parseToJsonElement(input.substringAfter('\n')).jsonObject.getValue("novels").jsonArray.associate {
            val title = it.jsonObject.getValue("title").jsonPrimitive.content
            title.removePrefix("Novel ").toLong() to it.jsonObject.getValue("id").jsonPrimitive.long
        }

    private fun LlmGenerationRequest.ids() = sortIds().keys.toList()

    private fun success(ids: List<Long>): LlmResult {
        val sortIds = requests.last().sortIds()
        return LlmResult.Success(
            ids.joinToString(",", """{"novels":[""", "]}") { """{"id":${sortIds[it]},"moods":["Cozy"]}""" },
        )
    }

    private fun provider(id: String) =
        AIProvider(id, id, AIProviderType.OPENAI, "https://example.org/v1", "model")
}
