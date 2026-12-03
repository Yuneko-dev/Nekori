package eu.kanade.tachiyomi.data.translation

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.TranslatedChapter
import tachiyomi.domain.translation.model.TranslationEngine
import tachiyomi.domain.translation.model.TranslationEngineId
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.model.TranslationProgress
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.model.TranslationTask
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.io.IOException

class TranslationDocumentResumeTest {
    @Test
    fun `forced retry resumes its own checkpoint while retaining the previous complete`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.seedPartial()
            fixture.complete shouldBe fixture.originalComplete
            fixture.checkpoint().paragraphs shouldBe listOf("translated one")
            fixture.checkpoint().title shouldBe "translated Title"
            fixture.checkpoint().runId shouldBe fixture.task.runId
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }

            fixture.translate(task = fixture.task.copy(retryCount = 1))

            fixture.requestTexts() shouldBe listOf(listOf("two"), listOf("three"))
            fixture.complete.translatedContent shouldBe
                "<h1>translated Title</h1><p>translated one</p><p>translated two</p><p>translated three</p>"
            fixture.partial shouldBe null
            coVerify(exactly = 0) { fixture.repository.deleteTranslation(any(), any()) }
        }
    }

    @Test
    fun `checkpoint recipe stays aligned with resolved settings when preferences change mid-run`(@TempDir dir: File) =
        runTest {
            Fixture(dir).use { fixture ->
                fixture.preferences.structuredOutput().set(false)
                fixture.preferences.requestRetryCount().set(0)
                fixture.beforeReply = { request ->
                    if (request.texts == listOf("Title")) {
                        fixture.preferences.structuredOutput().set(true)
                        fixture.preferences.requestRetryCount().set(4)
                    }
                }
                fixture.seedPartial()
                fixture.beforeReply = {}

                fixture.translate(task = fixture.task.copy(retryCount = 1))

                fixture.requestTexts() shouldBe listOf(listOf("two"), listOf("three"))
            }
        }

    @Test
    fun `a new forced run never reuses the previous forced checkpoint`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.seedPartial()
            val newForce = fixture.task.copy(runId = "force-C", createdAt = fixture.task.createdAt)

            fixture.translate(task = newForce)

            fixture.requestTexts() shouldBe listOf(listOf("Title"), listOf("one"), listOf("two"), listOf("three"))
        }
    }

    @Test
    fun `changed source with the same slot count restarts instead of splicing a prefix`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.seedPartial()

            fixture.translate(content = CONTENT.replace("one", "changed"))

            fixture.requestTexts() shouldBe
                listOf(listOf("Title"), listOf("changed"), listOf("two"), listOf("three"))
            Jsoup.parse(fixture.complete.translatedContent).select("p").map { it.text() } shouldBe
                listOf("translated changed", "translated two", "translated three")
        }
    }

    @Test
    fun `truncated checkpoint restarts from title and the first body slot`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.seedPartial()
            fixture.partial = fixture.partial!!.let { it.copy(translatedContent = it.translatedContent.dropLast(1)) }

            fixture.translate()

            fixture.requestTexts() shouldBe listOf(listOf("Title"), listOf("one"), listOf("two"), listOf("three"))
        }
    }

    @Test
    fun `checkpoint with a mismatched output slot count restarts at a valid source boundary`(@TempDir dir: File) =
        runTest {
            Fixture(dir).use { fixture ->
                fixture.seedPartial()
                val invalid = fixture.checkpoint().copy(paragraphs = listOf("translated one", "extra output"))
                fixture.partial = fixture.partial!!.copy(translatedContent = invalid.encode())

                fixture.translate()

                fixture.requestTexts() shouldBe
                    listOf(listOf("Title"), listOf("one"), listOf("two"), listOf("three"))
            }
        }

    @Test
    fun `final save failure checkpoints every slot and retry makes no provider requests`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.failCompleteWrite = true

            assertThrows<IOException> { fixture.translate() }

            fixture.complete shouldBe fixture.originalComplete
            fixture.checkpoint().sourceParagraphs shouldBe 3
            fixture.checkpoint().paragraphs shouldBe listOf("translated one", "translated two", "translated three")
            fixture.checkpoint().title shouldBe "translated Title"
            fixture.failCompleteWrite = false
            fixture.requests.clear()

            fixture.translate(task = fixture.task.copy(retryCount = 1))

            fixture.requestTexts() shouldBe emptyList()
            fixture.complete.translatedContent shouldBe
                "<h1>translated Title</h1><p>translated one</p><p>translated two</p><p>translated three</p>"
            fixture.partial shouldBe null
        }
    }

    @Test
    fun `title cancellation propagates and checkpoints the already resumed prefix`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.failTitle = true
            fixture.seedPartial()
            fixture.checkpoint().title shouldBe null
            val previousWrites = fixture.checkpointWrites.size
            val cancelled = CancellationException("cancel title")
            fixture.beforeReply = { request ->
                if (request.texts == listOf("Title")) {
                    currentCoroutineContext().cancel(cancelled)
                    throw cancelled
                }
            }
            fixture.failTitle = false

            val translation = async { fixture.translate(task = fixture.task.copy(retryCount = 1)) }
            assertThrows<CancellationException> { translation.await() }

            translation.isCancelled shouldBe true
            fixture.requestTexts() shouldBe listOf(listOf("Title"))
            // The repository mock suspends before storing: a cancelled caller must still finish this write.
            fixture.checkpointWrites.size shouldBe previousWrites + 1
            fixture.checkpoint().paragraphs shouldBe listOf("translated one")
            fixture.checkpoint().sourceParagraphs shouldBe 1
            fixture.checkpoint().title shouldBe null
            fixture.complete shouldBe fixture.originalComplete
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
        }
    }

    @Test
    fun `cancel during a failing chunk checkpoints without returning a retryable failure`(
        @TempDir dir: File,
    ) = runTest {
        Fixture(dir).use { fixture ->
            fixture.failAt = "two"
            fixture.beforeReply = { request ->
                if (request.texts == listOf("two")) fixture.requestCancel()
            }

            assertThrows<CancellationException> { fixture.translate() }

            fixture.requestTexts() shouldBe listOf(listOf("Title"), listOf("one"), listOf("two"))
            fixture.checkpoint().paragraphs shouldBe listOf("translated one")
            fixture.complete shouldBe fixture.originalComplete
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
        }
    }

    @Test
    fun `resumed output preserves container attributes inline HTML entities and sibling media`(@TempDir dir: File) =
        runTest {
            Fixture(dir).use { fixture ->
                val content =
                    """<div class="chapter"><p style="color:red">one <strong>bold</strong><br>line &amp; tail</p>""" +
                        """<figure><img src="cover.jpg"></figure><p>two</p>""" +
                        """<video controls><source src="clip.mp4"></video><p>three</p></div>"""
                fixture.seedPartial(content)

                fixture.translate(content)

                fixture.requestTexts() shouldBe listOf(listOf("two"), listOf("three"))
                val document = Jsoup.parse(fixture.complete.translatedContent)
                document.selectFirst("h1")!!.text() shouldBe "translated Title"
                document.select(".chapter").size shouldBe 1
                val paragraphs = document.select(".chapter > p")
                paragraphs.size shouldBe 3
                paragraphs[0].attr("style") shouldBe "color:red"
                paragraphs[0].html().replace(Regex("\\s*<br>\\s*"), "<br>") shouldBe
                    "translated one <strong>bold</strong><br>line &amp; tail"
                paragraphs[1].text() shouldBe "translated two"
                paragraphs[2].text() shouldBe "translated three"
                document.selectFirst("figure > img")!!.attr("src") shouldBe "cover.jpg"
                document.selectFirst("video > source")!!.attr("src") shouldBe "clip.mp4"
                document.selectFirst("video")!!.hasAttr("controls") shouldBe true
            }
        }

    private class Fixture(dir: File) : AutoCloseable {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            translationEnabled().set(false) // Do not restore/start a real background queue in these document tests.
            splitLargeChapters().set(true)
            translationChunkMode().set("paragraphs")
            translationChunkSize().set(1)
            maxParallelTranslations().set(1)
        }
        val task = TranslationTask(
            chapterId = 1,
            mangaId = 2,
            sourceLanguage = "en",
            targetLanguage = "vi",
            forceRetranslate = true,
            runId = "force-B",
        )
        val locator = TranslationLocator("Source (JS)", "Novel", "Title", "/chapter#raw")
        val originalComplete = TranslatedChapter(1, 2, "vi", "old-engine", "<p>Complete A</p>")
        var complete = originalComplete
        var partial: TranslatedChapter? = null
        val checkpointWrites = mutableListOf<TranslatedChapter>()
        val requests = mutableListOf<TranslationRequest>()
        var failAt: String? = null
        var failTitle = false
        var failCompleteWrite = false
        var beforeReply: suspend (TranslationRequest) -> Unit = {}
        val repository = mockk<TranslatedChapterRepository>()
        private val manager = mockk<TranslationEngineManager>()
        private val engine = mockk<TranslationEngine> { every { id } returns TranslationEngineId.LLM }
        private val resolved = TranslationEngineManager.Resolved(engine, AiExecutionConfig(guidelines = "snapshot"))
        private val service: TranslationService

        init {
            coEvery { repository.getTmpTranslation(locator, "vi") } answers { partial }
            coEvery { repository.getTranslatedChapter(locator, "vi") } answers { complete }
            coEvery { repository.upsertTmpTranslation(locator, any()) } coAnswers {
                delay(1)
                val saved = secondArg<TranslatedChapter>()
                partial = saved
                checkpointWrites += saved
                Unit
            }
            coEvery { repository.upsertTranslation(locator, any()) } coAnswers {
                if (failCompleteWrite) throw IOException("complete write failed")
                complete = secondArg()
                partial = null
                Unit
            }
            coEvery { manager.translate(any<TranslationEngineManager.Resolved>(), any()) } coAnswers {
                assertSame(resolved, firstArg<TranslationEngineManager.Resolved>())
                val request = secondArg<TranslationRequest>()
                requests += request
                beforeReply(request)
                if (failTitle && request.texts == listOf("Title")) {
                    TranslationResult.Error("title failed")
                } else {
                    if (failAt != null && request.texts == listOf(failAt)) error("body request failed")
                    TranslationResult.Success(request.texts.map { "translated $it" })
                }
            }
            service = TranslationService(
                context = mockk<Context> { every { filesDir } returns dir },
                sourceManager = mockk(),
                translationPreferences = preferences,
                translationEngineManager = manager,
                downloadProvider = mockk(),
                downloadCache = mockk(),
                translatedChapterRepository = repository,
                getManga = mockk(),
                getChapter = mockk(),
                updateChapter = mockk(),
            )
        }

        suspend fun translate(content: String = CONTENT, task: TranslationTask = this.task) {
            service.translateDocument(content, "Title", locator, task, resolved)
        }

        suspend fun seedPartial(content: String = CONTENT) {
            failAt = "two"
            assertThrows<IllegalStateException> { translate(content) }
            failAt = null
            requests.clear()
        }

        fun checkpoint(): TranslationCheckpoint = checkNotNull(
            TranslationCheckpoint.decode(partial!!.translatedContent),
        )

        fun requestTexts(): List<List<String>> = requests.map { it.texts }

        fun requestCancel() {
            // Document tests bypass the queue, so set the same state that cancel() updates for an
            // active queued chapter, without starting process-lifetime background work.
            val field = TranslationService::class.java.getDeclaredField("_progressState").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val progress = field.get(service) as MutableStateFlow<TranslationProgress>
            progress.update { it.copy(isCancelling = true) }
        }

        override fun close() {
            // The production singleton owns a process-lifetime scope without a destroy API. Cancel
            // this test instance's collectors without changing production just to add a test seam.
            val field = TranslationService::class.java.getDeclaredField("scope").apply { isAccessible = true }
            (field.get(service) as CoroutineScope).cancel()
        }
    }

    private companion object {
        const val CONTENT = "<p>one</p><p>two</p><p>three</p>"
    }
}
