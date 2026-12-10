package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.engine.DeepLTranslateEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.IOException
import java.io.InterruptedIOException

class DeepLTranslateEngineTest {

    private val request = TranslationRequest(listOf("<b>a & b</b>", "second"), "auto", "en-gb")

    private fun engine(key: String, reply: (Request) -> Pair<Int, String>): DeepLTranslateEngine {
        val preferences = mockk<TranslationPreferences>()
        every { preferences.deepLApiKey().get() } returns key
        every { preferences.translationTimeoutMs().get() } returns 10_000L
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            val (status, body) = reply(sent)
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1)
                .code(status).message("Test").body(body.toResponseBody()).build()
        }.build()
        return DeepLTranslateEngine(network, preferences)
    }

    @Test
    fun `batch preserves HTML and paragraph order for free and paid accounts`() = runTest {
        for ((key, source, host) in listOf(
            Triple("test:fx", "auto", "api-free.deepl.com"),
            Triple("test", "fr", "api.deepl.com"),
        )) {
            val calls = mutableListOf<Request>()
            val engine = engine(key) {
                calls.add(it)
                200 to """{"translations":[{"text":"first","detected_source_language":"FR"},{"text":"last"}]}"""
            }

            engine.translate(request.copy(sourceLanguage = source)) shouldBe
                TranslationResult.Success(listOf("first", "last"), "fr")
            val sent = calls.single()
            sent.url.toString() shouldBe "https://$host/v2/translate"
            sent.header("Authorization") shouldBe "DeepL-Auth-Key $key"
            val form = sent.body as FormBody
            fun values(name: String) = (0 until form.size).filter { form.name(it) == name }.map { form.value(it) }
            values("text") shouldBe request.texts
            values("target_lang") shouldBe listOf("EN-GB")
            values("source_lang") shouldBe if (source == "auto") emptyList() else listOf("FR")
            values("tag_handling") shouldBe listOf("html")
            values("preserve_formatting") shouldBe listOf("1")
        }
    }

    @Test
    fun `provider status determines failure code independently of error body format`() = runTest {
        for ((status, expected) in mapOf(
            400 to AiErrorCode.REQUEST_INVALID,
            401 to AiErrorCode.API_KEY_INVALID,
            403 to AiErrorCode.API_KEY_INVALID,
            408 to AiErrorCode.TIMEOUT,
            425 to AiErrorCode.RATE_LIMITED,
            429 to AiErrorCode.RATE_LIMITED,
            456 to AiErrorCode.QUOTA_EXCEEDED,
            503 to AiErrorCode.SERVICE_UNAVAILABLE,
        )) {
            val body = when (status) {
                503 -> "temporarily unavailable"
                429 -> "{}"
                else -> """{"message":"provider detail"}"""
            }
            val message = when (status) {
                503 -> "HTTP 503: temporarily unavailable"
                429 -> "HTTP 429"
                else -> "provider detail"
            }
            engine("test") { status to body }.translate(request) shouldBe TranslationResult.Error(message, expected)
        }
    }

    @Test
    fun `interceptor transport failures surface as network errors`() = runTest {
        engine("test") { throw InterruptedIOException("deadline") }.translate(request) shouldBe
            TranslationResult.Error("deadline", AiErrorCode.NETWORK_ERROR)
        engine("test") { throw IOException("offline") }.translate(request) shouldBe
            TranslationResult.Error("offline", AiErrorCode.NETWORK_ERROR)
    }

    @Test
    fun `missing key fails before contacting DeepL`() = runTest {
        val engine = engine(" ") { throw AssertionError("Unexpected translation request") }
        engine.isConfigured(null) shouldBe false
        (engine.translate(request) as TranslationResult.Error).errorCode shouldBe AiErrorCode.API_KEY_MISSING
    }
}
