package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.engine.GoogleTranslateEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.TranslationRequest
import tachiyomi.domain.translation.model.TranslationResult
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.IOException
import java.io.InterruptedIOException

class GoogleTranslateEngineTest {

    private val request = TranslationRequest(listOf("<b>a & b</b>", "second"), "auto", "en-gb")

    private fun engine(key: String, reply: (Request) -> Pair<Int, String>): GoogleTranslateEngine {
        val preferences = mockk<TranslationPreferences>()
        every { preferences.googleApiKey().get() } returns key
        every { preferences.translationTimeoutMs().get() } returns 10_000L
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            val (status, body) = reply(sent)
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1)
                .code(status).message("Test").body(body.toResponseBody()).build()
        }.build()
        return GoogleTranslateEngine(network, preferences)
    }

    @Test
    fun `auto detection preserves batch order and returns the first detected language`() = runTest {
        val calls = mutableListOf<Request>()
        val engine = engine("test") {
            calls.add(it)
            val items = """{"translatedText":"first","detectedSourceLanguage":"fr"},{"translatedText":"last"}"""
            200 to """{"data":{"translations":[$items]}}"""
        }

        engine.translate(request) shouldBe TranslationResult.Success(listOf("first", "last"), "fr")
        val sent = calls.single()
        sent.url.toString() shouldBe "https://translation.googleapis.com/language/translate/v2?key=test"
        sent.method shouldBe "POST"
        val payload = Buffer().apply { requireNotNull(sent.body).writeTo(this) }.readUtf8()
        Json.parseToJsonElement(payload) shouldBe
            Json.parseToJsonElement("""{"q":["<b>a & b</b>","second"],"target":"en-gb"}""")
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
            402 to AiErrorCode.QUOTA_EXCEEDED,
            503 to AiErrorCode.SERVICE_UNAVAILABLE,
        )) {
            val body = when (status) {
                503 -> "temporarily unavailable"
                429 -> "{}"
                else -> """{"error":{"code":$status,"message":"provider detail"}}"""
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
    fun `missing key fails before contacting Google`() = runTest {
        val engine = engine(" ") { throw AssertionError("Unexpected translation request") }
        engine.isConfigured(null) shouldBe false
        (engine.translate(request) as TranslationResult.Error).errorCode shouldBe AiErrorCode.API_KEY_MISSING
    }
}
