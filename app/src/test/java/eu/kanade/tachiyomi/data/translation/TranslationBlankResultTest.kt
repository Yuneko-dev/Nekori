package eu.kanade.tachiyomi.data.translation

import android.content.Context
import eu.kanade.tachiyomi.data.translation.engine.GoogleTranslateScraperEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.jsoup.Jsoup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.model.TranslatedChapter
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.model.TranslationPurpose
import tachiyomi.domain.translation.model.TranslationTask
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File

/** Real non-LLM engine + manager + service; HTTP alone is intercepted. */
class TranslationBlankResultTest {
    private lateinit var previousInjekt: InjektScope

    @BeforeEach
    fun setup() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
    }

    @AfterEach
    fun teardown() {
        Injekt = previousInjekt
    }

    @Test
    fun `blank non LLM chunk cannot replace completed translation or enter its resumable prefix`(@TempDir dir: File) =
        runTest {
            Fixture(dir).use { fixture ->
                assertThrows<IllegalStateException> {
                    fixture.service.translateDocument(
                        "<p>one</p><p>two</p><p>three</p>",
                        "Title",
                        fixture.locator,
                        TranslationTask(
                            chapterId = 1,
                            mangaId = 2,
                            sourceLanguage = "en",
                            targetLanguage = "vi",
                            forceRetranslate = true,
                        ),
                        fixture.resolved,
                    )
                }

                fixture.complete shouldBe fixture.original
                val checkpoint = TranslationCheckpoint.decode(checkNotNull(fixture.partial).translatedContent)!!
                checkpoint.paragraphs shouldBe listOf("translated one")
                checkpoint.sourceParagraphs shouldBe 1
                coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
            }
        }

    @Test
    fun `blank non LLM inline result fails before any persistent cache write`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            assertThrows<IllegalStateException> {
                fixture.service.translateChapterContent(
                    "<p>two</p>",
                    fixture.locator,
                    "en",
                    "vi",
                    forceRetranslate = true,
                )
            }
            fixture.complete shouldBe fixture.original
            fixture.partial shouldBe null
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
            coVerify(exactly = 0) { fixture.repository.upsertTmpTranslation(any(), any()) }
        }
    }

    @Test
    fun `mixed nonblank chunk keeps positional slots HTML and media without filtering`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            fixture.preferences.translationChunkSize().set(10)
            val output = fixture.service.translateChapterContent(
                "<div class='prose'><p>one</p><figure><img src='cover.jpg'></figure><p>two</p></div>",
                fixture.locator,
                "en",
                "vi",
                forceRetranslate = true,
            )
            val document = Jsoup.parse(output)
            document.select(".prose > p").map { it.text() } shouldBe listOf("translated one", "")
            document.selectFirst("figure img")!!.attr("src") shouldBe "cover.jpg"
            fixture.complete.translatedContent shouldBe output
        }
    }

    @Test
    fun `uncacheable inline content neither reads nor replaces an existing translation`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            val output = fixture.service.translateChapterContent(
                content = "<p>one</p>",
                locator = fixture.locator,
                sourceLanguage = "en",
                targetLanguage = "vi",
                cacheAllowed = false,
            )

            Jsoup.parse(output).select("p").map { it.text() } shouldBe listOf("translated one")
            fixture.complete shouldBe fixture.original
            fixture.partial shouldBe null
            coVerify(exactly = 0) { fixture.repository.getTranslatedChapter(any(), any()) }
            coVerify(exactly = 0) { fixture.repository.getTmpTranslation(any(), any()) }
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
            coVerify(exactly = 0) { fixture.repository.upsertTmpTranslation(any(), any()) }
        }
    }

    @Test
    fun `cacheable inline content still reuses an existing translation`(@TempDir dir: File) = runTest {
        Fixture(dir).use { fixture ->
            val output = fixture.service.translateChapterContent(
                content = "<p>one</p>",
                locator = fixture.locator,
                sourceLanguage = "en",
                targetLanguage = "vi",
            )

            output shouldBe fixture.original.translatedContent
            coVerify(exactly = 1) { fixture.repository.getTranslatedChapter(fixture.locator, "vi") }
            coVerify(exactly = 0) { fixture.repository.upsertTranslation(any(), any()) }
        }
    }

    private class Fixture(dir: File) : AutoCloseable {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            translationEnabled().set(false)
            splitLargeChapters().set(true)
            translationChunkMode().set("paragraphs")
            translationChunkSize().set(1)
            maxParallelTranslations().set(1)
            sourceLanguage().set("en")
            targetLanguage().set("vi")
        }
        val repository = mockk<TranslatedChapterRepository>()
        val locator = TranslationLocator("Source (JS)", "Novel", "Title", "/chapter#raw")
        val original = TranslatedChapter(1, 2, "vi", "old-engine", "<p>Existing translation</p>")
        var complete = original
        var partial: TranslatedChapter? = null
        val resolved: TranslationEngineManager.Resolved
        val service: TranslationService

        init {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val buffer = Buffer()
                chain.request().body!!.writeTo(buffer)
                val texts = Json.parseToJsonElement(buffer.readUtf8()).jsonArray[0].jsonArray[0].jsonArray
                val translated = texts.map { text ->
                    val source = text.jsonPrimitive.content
                    kotlinx.serialization.json.JsonPrimitive(if (source == "two") "  " else "translated $source")
                }
                val payload = JsonArray(listOf(JsonArray(translated))).toString()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(payload.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val network = mockk<NetworkHelper>()
            every { network.client } returns client
            Injekt.addSingleton(network)
            Injekt.addSingleton(preferences)
            val manager = TranslationEngineManager(
                preferences,
                AiSettingsStore(preferences, Json),
                listOf(GoogleTranslateScraperEngine()),
            )
            resolved = manager.resolve(TranslationPurpose.CHAPTER)
            coEvery { repository.getTranslatedChapter(locator, "vi") } answers { complete }
            coEvery { repository.getTmpTranslation(locator, "vi") } answers { partial }
            coEvery { repository.upsertTranslation(locator, any()) } answers {
                complete = secondArg()
                Unit
            }
            coEvery { repository.upsertTmpTranslation(locator, any()) } answers {
                partial = secondArg()
                Unit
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
            preferences.translationEnabled().set(true)
        }

        override fun close() {
            val scope = TranslationService::class.java.getDeclaredField("scope").apply { isAccessible = true }
            (scope.get(service) as CoroutineScope).cancel()
        }
    }
}
