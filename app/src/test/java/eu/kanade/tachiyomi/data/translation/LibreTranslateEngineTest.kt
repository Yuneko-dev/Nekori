package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.engine.LibreTranslateEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

class LibreTranslateEngineTest {

    private class Fixture(endpoint: String, key: String, status: Int, body: String) {
        private val requests = mutableListOf<Request>()
        val request get() = requests.single()
        val payload get() = Buffer().apply { request.body!!.writeTo(this) }.readUtf8().let {
            Json.parseToJsonElement(it).jsonObject
        }

        val engine: LibreTranslateEngine

        init {
            val preferences = mockk<TranslationPreferences>()
            every { preferences.libreTranslateUrl().get() } returns "https://libre.test/api/$endpoint"
            every { preferences.libreTranslateApiKey().get() } returns key
            every { preferences.translationTimeoutMs().get() } returns 10_000L
            val network = mockk<NetworkHelper>()
            every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
                requests.add(chain.request())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("Test").body(body.toResponseBody()).build()
            }.build()
            engine = LibreTranslateEngine(network, preferences)
        }
    }

    @Test
    fun `batch translation preserves paragraph order and sends configured key`() = runTest {
        val fixture = Fixture("translate", "test-key", 200, """{"translatedText":["deux","un"]}""")
        val input = TranslationRequest(listOf("<b>two</b>", "one"), "auto", "fr")

        fixture.engine.translate(input) shouldBe TranslationResult.Success(listOf("deux", "un"), null)
        fixture.request.method shouldBe "POST"
        fixture.request.url.encodedPath shouldBe "/api/translate"
        fixture.payload["q"] shouldBe Json.parseToJsonElement("""["<b>two</b>","one"]""")
        fixture.payload["source"] shouldBe JsonPrimitive("auto")
        fixture.payload["target"] shouldBe JsonPrimitive("fr")
        fixture.payload["api_key"] shouldBe JsonPrimitive("test-key")
    }

    @Test
    fun `single string response is accepted without an API key`() = runTest {
        val fixture = Fixture("translate", " ", 200, """{"translatedText":"bonjour"}""")
        fixture.engine.translate(TranslationRequest(listOf("hello"), "en", "fr")) shouldBe
            TranslationResult.Success(listOf("bonjour"), null)
        fixture.payload.containsKey("api_key") shouldBe false
    }

    @Test
    fun `provider and non JSON errors retain message and failure classification`() = runTest {
        val input = TranslationRequest(listOf("hello"), "en", "fr")
        Fixture("translate", "", 429, """{"error":"slow down"}""").engine.translate(input) shouldBe
            TranslationResult.Error("slow down", AiErrorCode.RATE_LIMITED)
        Fixture("translate", "", 503, "offline").engine.translate(input) shouldBe
            TranslationResult.Error("HTTP 503: offline", AiErrorCode.SERVICE_UNAVAILABLE)
    }

    @Test
    fun `detection resolves endpoint and selects most confident language`() = runTest {
        for (endpoint in listOf("translate", "detect", "")) {
            val fixture = Fixture(
                endpoint,
                "",
                200,
                """[{"language":"es","confidence":10},{"language":"fr","confidence":95}]""",
            )
            fixture.engine.detectLanguage("bonjour") shouldBe "fr"
            fixture.request.url.encodedPath shouldBe "/api/detect"
            fixture.payload shouldBe Json.parseToJsonElement("""{"q":"bonjour"}""")
        }
    }

    @Test
    fun `unavailable or unusable detection has no language`() = runTest {
        for ((status, body) in listOf(200 to "[]", 200 to "invalid", 503 to "unavailable")) {
            Fixture("detect", "", status, body).engine.detectLanguage("bonjour") shouldBe null
        }
    }
}
