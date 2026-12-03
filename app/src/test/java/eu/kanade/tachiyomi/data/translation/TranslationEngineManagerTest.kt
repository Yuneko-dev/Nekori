package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.model.AIProvider
import tachiyomi.domain.translation.model.AIProviderType
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.NovelAiTask
import tachiyomi.domain.translation.model.NovelGuidelinesChoice
import tachiyomi.domain.translation.model.NovelTarget
import tachiyomi.domain.translation.model.TranslationEngine
import tachiyomi.domain.translation.model.TranslationEngineId
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.model.TranslationTask
import tachiyomi.domain.translation.model.UserGuidelines
import tachiyomi.domain.translation.service.TranslationPreferences

class TranslationEngineManagerTest {
    private val preferences = TranslationPreferences(InMemoryPreferenceStore())
    private val aiSettings = AiSettingsStore(preferences, Json)
    private val llm = FakeEngine(
        id = TranslationEngineId.LLM,
        configured = { it?.provider != null },
    )
    private val free = FakeEngine(TranslationEngineId.GOOGLE_FREE)
    private val manager = TranslationEngineManager(preferences, aiSettings, listOf(llm, free))

    @Test
    fun `each purpose resolves its own engine`() {
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)
        useEngine(TranslationPurpose.BROWSE_TITLE, TranslationEngineId.GOOGLE_FREE)

        manager.resolve(TranslationPurpose.CHAPTER).engine shouldBe llm
        manager.resolve(TranslationPurpose.BROWSE_TITLE).engine shouldBe free
    }

    @Test
    fun `an unset purpose falls back to the free engine`() {
        manager.resolve(TranslationPurpose.METADATA).engine shouldBe free
    }

    @Test
    fun `the llm engine receives the translation provider`() {
        val provider = provider("chosen")
        aiSettings.saveProvider(provider)
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)
        preferences.translationProviderId().set(provider.id)

        manager.resolve(TranslationPurpose.CHAPTER).config?.provider shouldBe provider
    }

    @Test
    fun `an unnamed provider resolves to the only one configured`() {
        val only = provider("only")
        aiSettings.saveProvider(only)
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)

        manager.resolve(TranslationPurpose.CHAPTER).config?.provider shouldBe only
    }

    @Test
    fun `a deleted provider leaves the engine unconfigured`() {
        aiSettings.saveProvider(provider("kept"))
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)
        preferences.translationProviderId().set("deleted")

        manager.getEngine(TranslationPurpose.CHAPTER) shouldBe null
    }

    @Test
    fun `non LLM engines receive no config`() {
        manager.getEngine(TranslationPurpose.CHAPTER) shouldBe free
        free.configurationChecks shouldBe 1
        free.configChecked shouldBe null
        manager.resolve(TranslationPurpose.CHAPTER).config shouldBe null
    }

    @Test
    fun `translate injects the resolved config`() = runTest {
        val provider = provider("active")
        aiSettings.saveProvider(provider)
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)

        manager.translate(
            TranslationPurpose.CHAPTER,
            TranslationRequest(listOf("text"), "en", "vi"),
        )

        llm.lastRequest?.config?.provider shouldBe provider
    }

    private fun useEngine(purpose: TranslationPurpose, engineId: TranslationEngineId) {
        preferences.engineId(purpose).set(engineId.key)
    }

    @Test
    fun `chapter snapshot keeps novel guidelines and engine after settings change`() = runTest {
        aiSettings.saveProvider(provider("active"))
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.LLM)
        preferences.requestRetryCount().set(1)
        preferences.structuredOutput().set(true)
        val target = NovelTarget(Long.MAX_VALUE, "/novel/a#part")
        aiSettings.saveChoice(target, NovelAiTask.TRANSLATION, NovelGuidelinesChoice("custom", text = "For A"), "[]")
        val snapshot = manager.resolve(TranslationPurpose.CHAPTER, target)
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.GOOGLE_FREE)
        preferences.novelGuidelinesJson().set("[]")
        preferences.requestRetryCount().set(0)
        preferences.structuredOutput().set(false)
        manager.translate(snapshot, TranslationRequest(listOf("title"), "en", "vi"))
        llm.lastRequest?.config?.guidelines shouldBe "For A"
        llm.lastRequest?.structuredOutput shouldBe true
        snapshot.requestRetries shouldBe 1
        manager.translate(snapshot, TranslationRequest(listOf("chunk"), "en", "vi"))
        llm.lastRequest?.config?.guidelines shouldBe "For A"
        llm.lastRequest?.structuredOutput shouldBe true
        free.lastRequest shouldBe null
    }

    @Test
    fun `request retry count stays fixed after resolving the chapter`() = runTest {
        useEngine(TranslationPurpose.CHAPTER, TranslationEngineId.GOOGLE_FREE)
        preferences.requestRetryCount().set(1)
        val snapshot = manager.resolve(TranslationPurpose.CHAPTER)
        preferences.requestRetryCount().set(0)
        var calls = 0
        free.translateBlock = { request ->
            calls++
            if (calls == 1) {
                TranslationResult.Error("retry once", AiErrorCode.RATE_LIMITED)
            } else {
                TranslationResult.Success(request.texts)
            }
        }

        manager.translate(snapshot, TranslationRequest(listOf("text"), "en", "vi"))

        calls shouldBe 2
    }

    @Test
    fun `active dependency cancellation restores the exact task identity without replacing a newer task`() {
        val task = TranslationTask(
            chapterId = 9,
            mangaId = 3,
            sourceLanguage = "en",
            targetLanguage = "vi",
            forceRetranslate = true,
            runId = "active-run",
        )
        val pending = java.util.concurrent.ConcurrentHashMap<Long, TranslationTask>()

        preserveTaskForQueueCancellation(
            queueMap = pending,
            task = task,
            queueJobActive = true,
            userRequestedCancel = false,
            completed = false,
        ) shouldBe QueueCancellationDisposition.PROPAGATE

        pending[task.chapterId] shouldBe task
        pending[task.chapterId]?.runId shouldBe "active-run"

        val newer = task.copy(runId = "newer-force")
        pending[task.chapterId] = newer
        preserveTaskForQueueCancellation(
            queueMap = pending,
            task = task,
            queueJobActive = true,
            userRequestedCancel = false,
            completed = false,
        ) shouldBe QueueCancellationDisposition.PROPAGATE
        pending[task.chapterId] shouldBe newer
    }

    @Test
    fun `queue cancellation handling retains stop semantics and consumes only explicit cancel`() {
        val task = TranslationTask(chapterId = 10, mangaId = 3, sourceLanguage = "en", targetLanguage = "vi")
        val pending = java.util.concurrent.ConcurrentHashMap<Long, TranslationTask>()

        preserveTaskForQueueCancellation(
            pending,
            task,
            queueJobActive = true,
            userRequestedCancel = true,
            completed = false,
        ) shouldBe QueueCancellationDisposition.CONSUME_USER_CANCEL
        pending.isEmpty() shouldBe true

        preserveTaskForQueueCancellation(
            pending,
            task,
            queueJobActive = false,
            userRequestedCancel = false,
            completed = false,
        ) shouldBe QueueCancellationDisposition.PROPAGATE
        pending[task.chapterId] shouldBe task

        pending.clear()
        preserveTaskForQueueCancellation(
            pending,
            task,
            queueJobActive = false,
            userRequestedCancel = false,
            completed = true,
        ) shouldBe QueueCancellationDisposition.PROPAGATE
        pending.isEmpty() shouldBe true
    }

    @Test
    fun `metadata and browsing ignore corrupt novel assignments`() {
        aiSettings.saveProvider(provider("active"))
        aiSettings.saveGuidelines(UserGuidelines("global", "Global", "Global instructions"))
        preferences.translationGuidelinesId().set("global")
        preferences.novelGuidelinesJson().set("broken")
        useEngine(TranslationPurpose.METADATA, TranslationEngineId.LLM)
        manager.resolve(TranslationPurpose.METADATA, NovelTarget(1, "/a")).config?.guidelines shouldBe
            "Global instructions"
        manager.selectedEngine(TranslationPurpose.CHAPTER) shouldBe free
    }

    private fun provider(id: String) = AIProvider(
        id = id,
        alias = id,
        type = AIProviderType.CUSTOM_OPENAI,
        endpoint = "https://example.com/v1",
        model = "model",
    )

    private class FakeEngine(
        override val id: TranslationEngineId,
        private val configured: (AiExecutionConfig?) -> Boolean = { true },
    ) : TranslationEngine {
        override val name = id.key
        override val requiresApiKey = false
        override val isRateLimited = false
        override val supportedLanguages = emptyList<Pair<String, String>>()
        var configChecked: AiExecutionConfig? = null
        var lastRequest: TranslationRequest? = null
        var configurationChecks = 0
        var translateBlock: (TranslationRequest) -> TranslationResult = { request ->
            TranslationResult.Success(request.texts)
        }

        override fun isConfigured(config: AiExecutionConfig?): Boolean {
            configurationChecks++
            configChecked = config
            return configured(config)
        }

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            lastRequest = request
            return translateBlock(request)
        }
    }
}
