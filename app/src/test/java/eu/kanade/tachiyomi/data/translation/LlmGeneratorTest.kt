package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.translation.model.AIApiMode
import tachiyomi.domain.translation.model.AIHeader
import tachiyomi.domain.translation.model.AIProvider
import tachiyomi.domain.translation.model.AIProviderType
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.ApiKeyRotation
import tachiyomi.domain.translation.model.LlmGenerationRequest
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class LlmGeneratorTest {

    @Test
    fun `connection test generates text with the selected api and rejects failures`() = runTest {
        val preferences = mockk<TranslationPreferences>()
        every { preferences.translationTimeoutMs().get() } returns 10_000L
        every { preferences.aiRpmLimit().get() } returns 0
        val network = mockk<NetworkHelper>()
        var responseBody = """{"choices":[{"message":{"content":"OK"}}]}"""
        var responseCode = 200
        var calls = 0
        every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val sent = chain.request()
            sent.method shouldBe "POST"
            sent.url.encodedPath shouldBe "/v1/chat/completions"
            sent.header("Authorization") shouldBe "Bearer test-key"
            val body = Buffer().also { sent.body!!.writeTo(it) }.readUtf8()
            val payload = Json.parseToJsonElement(body).toString()
            payload.contains("\"model\":\"model\"") shouldBe true
            payload.contains("Reply with OK.") shouldBe true
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1)
                .code(responseCode).message("Test").body(responseBody.toResponseBody()).build()
        }.build()
        val generator = LlmGenerator(network, Json, preferences)
        val provider = provider(AIProviderType.OPENAI).copy(apiMode = AIApiMode.CHAT_COMPLETIONS)

        generator.testConnection(provider, "test-key")
        calls shouldBe 1
        responseBody = """{"choices":[{"message":{"content":" "}}]}"""
        assertThrows<IOException> { generator.testConnection(provider, "test-key") }
        responseCode = 401
        assertThrows<IOException> { generator.testConnection(provider, "test-key") }
        assertThrows<IOException> { generator.testConnection(provider.copy(model = ""), "test-key") }
        calls shouldBe 3
    }

    @Test
    fun `a provider that does not answer in time is a timeout and not a network error`() = runTest {
        val preferences = mockk<TranslationPreferences>()
        every { preferences.translationTimeoutMs().get() } returns 300L
        every { preferences.aiRpmLimit().get() } returns 0
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient()
        val generator = LlmGenerator(network, Json, preferences)

        // Accepts connections, but never reads or answers.
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val config = AiExecutionConfig(
            provider(AIProviderType.CUSTOM_OPENAI).copy(endpoint = "http://127.0.0.1:${server.localPort}/v1"),
            apiKey = "",
        )
        suspend fun code() = (generator.generate(config, LlmGenerationRequest("", "")) as LlmResult.Failure).code

        server.use { code() shouldBe AiErrorCode.TIMEOUT }
        code() shouldBe AiErrorCode.NETWORK_ERROR
    }

    @Test
    fun `translation timeout applies to the whole LLM request`() {
        val client = OkHttpClient().withTranslationTimeout(12_345)

        client.connectTimeoutMillis shouldBe 12_345
        client.readTimeoutMillis shouldBe 12_345
        client.writeTimeoutMillis shouldBe 12_345
        client.callTimeoutMillis shouldBe 12_345
    }

    @Test
    fun `translation gets its own concurrency budget but keeps the app's dns and sockets`() {
        val appClient = OkHttpClient()
        val client = appClient.withTranslationTimeout(12_345)

        // OkHttp's default per-host cap is 5; chunks all target one provider host, so leaving the
        // app's dispatcher in place held the parallelism slider at 5 no matter what it read.
        client.dispatcher.maxRequestsPerHost shouldBe TranslationService.MAX_PARALLEL_TRANSLATIONS
        (client.dispatcher === appClient.dispatcher) shouldBe false

        // DoH resolver and the DPI-bypass socket factory are user network settings and must still
        // come from the app client. newBuilder() carries them; a bare OkHttpClient() would not.
        (client.dns === appClient.dns) shouldBe true
        (client.socketFactory === appClient.socketFactory) shouldBe true
    }

    @Test
    fun `no provider family puts the api key in the query`() {
        listOf(AIProviderType.GEMINI, AIProviderType.OPENAI).forEach { type ->
            val url = resolveProviderUrl(provider(type), "/models")

            url.toString() shouldBe "https://example.com/v1/models"
            url.queryParameter("key") shouldBe null
        }
    }

    @Test
    fun `model loading parser supports openai and gemini responses`() {
        parseProviderModels(Json, """{"data":[{"id":"z"},{"id":"a"}]}""") shouldContainExactly listOf("a", "z")
        parseProviderModels(
            Json,
            """{"models":[{"name":"models/gemini-pro"},{"name":"models/gemini-flash"}]}""",
        ) shouldContainExactly listOf("gemini-flash", "gemini-pro")
        parseProviderModels(
            Json,
            """
            {
                "models": [
                    {"name": "models/gemini-flash", "supportedGenerationMethods": ["generateContent"]},
                    {"name": "models/embed", "supportedGenerationMethods": ["embedContent"]},
                    {"name": "models/empty", "supportedGenerationMethods": []},
                    {"name": "models/legacy-minimal"}
                ]
            }
            """.trimIndent(),
        ) shouldContainExactly listOf("gemini-flash", "legacy-minimal")
    }

    @Test
    fun `gemini model loading paginates custom endpoint and filters generateContent`() = runTest {
        val requests = mutableListOf<Request>()
        val pages = ArrayDeque(
            listOf(
                """
                {
                    "models": [
                        {
                            "name": "models/gemini-2.5-pro",
                            "supportedGenerationMethods": ["generateContent", "countTokens"]
                        },
                        {
                            "name": "models/text-embedding-004",
                            "supportedGenerationMethods": ["embedContent"]
                        }
                    ],
                    "nextPageToken": "page-2"
                }
                """.trimIndent(),
                """
                {
                    "models": [
                        {
                            "name": "models/gemini-2.5-flash",
                            "supportedGenerationMethods": ["generateContent"]
                        },
                        {
                            "name": "models/empty-methods",
                            "supportedGenerationMethods": []
                        },
                        {
                            "name": "models/minimal-proxy-model"
                        }
                    ]
                }
                """.trimIndent(),
            ),
        )
        val generator = scriptedGenerator(
            onRequest = { sent ->
                requests += sent
                200 to pages.removeFirst()
            },
        )
        val provider = provider(AIProviderType.GEMINI).copy(endpoint = "https://custom-gemini.example.com/proxy")

        val models = generator.loadModels(provider, "gemini-key\nsecond-key")

        models shouldContainExactly listOf("gemini-2.5-flash", "gemini-2.5-pro", "minimal-proxy-model")
        requests.size shouldBe 2
        requests[0].url.toString() shouldBe "https://custom-gemini.example.com/proxy/v1beta/models?pageSize=1000"
        requests[1].url.toString() shouldBe
            "https://custom-gemini.example.com/proxy/v1beta/models?pageSize=1000&pageToken=page-2"
        requests.forEach { it.header("x-goog-api-key") shouldBe "gemini-key" }
    }

    @Test
    fun `gemini model loading guards against repeating page tokens and excessive pages`() = runTest {
        var cycleCalls = 0
        val cyclePages = ArrayDeque(
            listOf(
                """{"models":[{"name":"models/gemini-a"}],"nextPageToken":"loop"}""",
                """{"models":[{"name":"models/gemini-b"}],"nextPageToken":"loop"}""",
            ),
        )
        val cycleGenerator = scriptedGenerator(
            onRequest = {
                cycleCalls++
                200 to cyclePages.removeFirst()
            },
        )

        cycleGenerator.loadModels(provider(AIProviderType.GEMINI), "gemini-key") shouldContainExactly
            listOf("gemini-a", "gemini-b")
        cycleCalls shouldBe 2

        var capCalls = 0
        val capGenerator = scriptedGenerator(
            onRequest = {
                capCalls++
                200 to """{"models":[{"name":"models/gemini-$capCalls"}],"nextPageToken":"token-$capCalls"}"""
            },
        )

        val cappedModels = capGenerator.loadModels(provider(AIProviderType.GEMINI), "gemini-key")
        capCalls shouldBe 20
        cappedModels.size shouldBe 20
    }

    @Test
    fun `openai model loading filters non chat markers while keeping search preview`() = runTest {
        val body = """
            {"data":[
                {"id":"gpt-4o"},
                {"id":"gpt-4o-search-preview"},
                {"id":"text-embedding-3-small"},
                {"id":"Text-Embedding-3-Large"},
                {"id":"tts-1"},
                {"id":"whisper-1"},
                {"id":"dall-e-3"},
                {"id":"GPT-Image-1"},
                {"id":"gpt-4o-audio-preview"},
                {"id":"gpt-4o-realtime-preview"},
                {"id":"gpt-4o-transcribe"},
                {"id":"omni-moderation-latest"}
            ]}
        """.trimIndent()

        val models = respondingGenerator(body).loadModels(provider(AIProviderType.OPENAI), "openai-key")

        models shouldContainExactly listOf("gpt-4o", "gpt-4o-search-preview")
    }

    @Test
    fun `other openai compatible providers do not filter non chat model markers`() = runTest {
        val body = """
            {
                "data": [
                    {"id": "openai/gpt-image-1"},
                    {"id": "openai/whisper-1"},
                    {"id": "deepseek/deepseek-chat"}
                ]
            }
        """.trimIndent()
        val generator = respondingGenerator(body)

        listOf(AIProviderType.OPENROUTER, AIProviderType.CUSTOM_OPENAI).forEach { type ->
            generator.loadModels(provider(type), "key") shouldContainExactly listOf(
                "deepseek/deepseek-chat",
                "openai/gpt-image-1",
                "openai/whisper-1",
            )
        }
    }

    @Test
    fun `a request without a provider fails before networking`() = runTest {
        val result = generator().generate(AiExecutionConfig(), request)

        result shouldBe LlmResult.Failure("No AI provider configured", AiErrorCode.REQUEST_INVALID)
    }

    @Test
    fun `a provider needing a key fails before networking when the key is missing`() = runTest {
        val config = AiExecutionConfig(provider = provider(AIProviderType.OPENAI))

        val result = generator().generate(config, request)

        result shouldBe LlmResult.Failure("API key is missing for Provider", AiErrorCode.API_KEY_MISSING)
    }

    @Test
    fun `an incomplete provider fails before networking`() = runTest {
        val missingEndpoint = AiExecutionConfig(
            provider = provider(AIProviderType.OPENAI).copy(endpoint = ""),
            apiKey = "secret",
        )
        val missingModel = AiExecutionConfig(
            provider = provider(AIProviderType.OPENAI).copy(model = ""),
            apiKey = "secret",
        )

        generator().generate(missingEndpoint, request) shouldBe LlmResult.Failure(
            "Provider endpoint is missing for Provider",
            AiErrorCode.REQUEST_INVALID,
        )
        generator().generate(missingModel, request) shouldBe LlmResult.Failure(
            "Model is missing for Provider",
            AiErrorCode.REQUEST_INVALID,
        )
    }

    @Test
    fun `responses api prefers top level text and falls back to nested content`() = runTest {
        val config = AiExecutionConfig(
            provider = provider(AIProviderType.OPENAI).copy(apiMode = AIApiMode.RESPONSES),
            apiKey = "test-key",
        )
        val nested = """"output":[{"content":[{"text":"nested"}]}]"""
        val afterReasoning = """{"output":[{"type":"reasoning","summary":[]},""" +
            """{"type":"message","content":[{"type":"output_text","text":"after reasoning"}]}]}"""
        for ((body, expected) in listOf(
            """{"output_text":"primary",$nested}""" to LlmResult.Success("primary"),
            """{$nested}""" to LlmResult.Success("nested"),
            afterReasoning to LlmResult.Success("after reasoning"),
            """{"output":[{"content":[]}]}""" to LlmResult.Failure(
                "Provider returned no text",
                AiErrorCode.SERVICE_UNAVAILABLE,
            ),
        )) {
            respondingGenerator(body).generate(config, request) shouldBe expected
        }
    }

    @Test
    fun `deepseek ignores responses apiMode and parses chat completions response`() = runTest {
        val config = AiExecutionConfig(
            provider = provider(AIProviderType.DEEPSEEK).copy(apiMode = AIApiMode.RESPONSES),
            apiKey = "test-key",
        )
        val generator = respondingGenerator("""{"choices":[{"message":{"content":"deepseek ok"}}]}""") {
            it.url.encodedPath shouldBe "/v1/chat/completions"
        }

        generator.generate(config, request) shouldBe LlmResult.Success("deepseek ok")
    }

    @Test
    fun `gemini generation uses header authentication and reads candidate text`() = runTest {
        val config = AiExecutionConfig(provider = provider(AIProviderType.GEMINI), apiKey = "test-key")
        val generator = respondingGenerator("""{"candidates":[{"content":{"parts":[{"text":"translated"}]}}]}""") {
            it.header("x-goog-api-key") shouldBe "test-key"
            it.header("Authorization") shouldBe null
            it.url.queryParameter("key") shouldBe null
        }

        generator.generate(config, request) shouldBe LlmResult.Success("translated")
    }

    @Test
    fun `round robin shares turns across operations but isolates providers and edited keys`() = runTest {
        val sent = mutableListOf<String?>()
        val generator = respondingGenerator("""{"output_text":"ok","data":[]}""") {
            sent += it.header("Authorization")
        }
        val provider = provider(AIProviderType.OPENAI)
        val keys = " alpha \r\n\nbeta\nalpha"
        val config = AiExecutionConfig(provider, keys)
        generator.generate(config, request)
        generator.testConnection(provider.copy(id = "other"), keys)
        generator.loadModels(provider, keys)
        generator.testConnection(provider, keys)
        generator.generate(config.copy(apiKey = "new\nkeys"), request)

        sent shouldContainExactly listOf("Bearer alpha", "Bearer alpha", "Bearer beta", "Bearer alpha", "Bearer new")
    }

    @Test
    fun `failover stays on success and server errors and switches on key failures`() = runTest {
        val sent = mutableListOf<String?>()
        val statuses = ArrayDeque(listOf(200, 503, 400, 401, 200, 429, 403, 402, 200))
        val generator = scriptedGenerator {
            sent += it.header("x-goog-api-key")
            statuses.removeFirst() to """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}"""
        }
        val provider = provider(AIProviderType.GEMINI).copy(keyRotation = ApiKeyRotation.FAILOVER)
        val config = AiExecutionConfig(provider, "first\nsecond\nthird")
        repeat(statuses.size) { generator.generate(config, request) }

        sent shouldContainExactly listOf(
            "first", "first", "first", "first", "second", "second", "third", "first", "second",
        )
    }

    @Test
    fun `parallel failures for the same credential advance only once`() = runTest {
        val sent = ConcurrentLinkedQueue<String>()
        val barrier = CyclicBarrier(2)
        val generator = scriptedGenerator {
            val auth = requireNotNull(it.header("Authorization"))
            sent.add(auth)
            if (auth == "Bearer first" && sent.size <= 2) barrier.await(5, TimeUnit.SECONDS)
            429 to "busy"
        }
        val provider = provider(AIProviderType.OPENAI).copy(keyRotation = ApiKeyRotation.FAILOVER)
        val config = AiExecutionConfig(provider, "first\nsecond\nthird")
        List(2) { async { generator.generate(config, request) } }.awaitAll().forEach {
            (it as LlmResult.Failure).code shouldBe AiErrorCode.RATE_LIMITED
        }
        generator.generate(config, request)

        sent.toList() shouldContainExactly listOf("Bearer first", "Bearer first", "Bearer second")
    }

    @Test
    fun `key rejection uses only available alternatives within retry budget and redacts echoed keys`() = runTest {
        val sent = mutableListOf<String?>()
        val generator = scriptedGenerator {
            sent += it.header("Authorization")
            401 to "invalid ${it.header("Authorization")}"
        }
        suspend fun run(keys: String, retries: Int): LlmResult {
            val config = AiExecutionConfig(provider(AIProviderType.OPENAI), keys)
            return AiRetryPolicy.execute(
                retries = retries,
                keyCount = config.apiKeys.size,
                failureCode = { (it as? LlmResult.Failure)?.code },
                sleeper = {},
            ) { generator.generate(config, request) }
        }

        run("one\ntwo", 5) shouldBe LlmResult.Failure(
            "HTTP 401: invalid Bearer [redacted]",
            AiErrorCode.API_KEY_INVALID,
        )
        run("only", 5)
        run("zero\nunused", 0)
        sent shouldContainExactly listOf("Bearer one", "Bearer two", "Bearer only", "Bearer zero")
    }

    @Test
    fun `custom auth wins over the key list and keyless local models stay keyless`() = runTest {
        val sent = mutableListOf<String?>()
        val generator = respondingGenerator("""{"output_text":"ok"}""") { sent += it.header("Authorization") }
        val local = provider(AIProviderType.CUSTOM_OPENAI)
        val custom = local.copy(customHeaders = listOf(AIHeader("authorization", "Custom value")))
        val config = AiExecutionConfig(custom, "one\ntwo")
        config.apiKeys.size shouldBe 0
        generator.generate(config, request)
        generator.generate(AiExecutionConfig(local), request)
        sent shouldContainExactly listOf("Custom value", null)
    }

    @Test
    fun `invalid gemini key never appears in a header validation error`() = runTest {
        val generator = respondingGenerator("""{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""") {
            it.header("x-goog-api-key") shouldBe "other"
        }
        val provider = provider(AIProviderType.GEMINI).copy(keyRotation = ApiKeyRotation.FAILOVER)
        val config = AiExecutionConfig(provider, "sensitive\u0000key\nother")
        generator.generate(config, request) shouldBe LlmResult.Failure(
            "Invalid API key format",
            AiErrorCode.API_KEY_INVALID,
        )
        generator.generate(config, request) shouldBe LlmResult.Success("ok")
    }

    @Test
    fun `retry skips a rejected key even when another operation took the next turn`() = runTest {
        val sent = mutableListOf<String?>()
        val generator = scriptedGenerator {
            val auth = it.header("Authorization")
            sent += auth
            if (auth == "Bearer bad") 401 to "invalid" else 200 to """{"output_text":"ok"}"""
        }
        val config = AiExecutionConfig(provider(AIProviderType.OPENAI), "bad\ngood")
        val result = AiRetryPolicy.execute(
            retries = 1,
            keyCount = config.apiKeys.size,
            failureCode = { (it as? LlmResult.Failure)?.code },
            sleeper = { generator.generate(config, request) },
        ) { generator.generate(config, request) }

        result shouldBe LlmResult.Success("ok")
        sent shouldContainExactly listOf("Bearer bad", "Bearer good", "Bearer good")
    }

    @Test
    fun `only structured gemini key rejection triggers failover on HTTP 400`() = runTest {
        val responses = ArrayDeque(
            listOf(
                400 to """{"error":{"message":"API_KEY_INVALID"}}""",
                400 to """{"error":{"details":[{"reason":"API_KEY_INVALID"}]}}""",
                200 to """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""",
            ),
        )
        val sent = mutableListOf<String?>()
        val generator = scriptedGenerator {
            sent += it.header("x-goog-api-key")
            responses.removeFirst()
        }
        val provider = provider(AIProviderType.GEMINI).copy(keyRotation = ApiKeyRotation.FAILOVER)
        val config = AiExecutionConfig(provider, "bad\ngood")
        (generator.generate(config, request) as LlmResult.Failure).code shouldBe AiErrorCode.REQUEST_INVALID
        val result = AiRetryPolicy.execute(
            retries = 1,
            keyCount = config.apiKeys.size,
            failureCode = { (it as? LlmResult.Failure)?.code },
            sleeper = {},
        ) { generator.generate(config, request) }

        result shouldBe LlmResult.Success("ok")
        sent shouldContainExactly listOf("bad", "bad", "good")
    }

    private fun respondingGenerator(body: String, inspect: (Request) -> Unit = {}): LlmGenerator =
        scriptedGenerator { sent ->
            inspect(sent)
            200 to body
        }

    private fun scriptedGenerator(onRequest: (Request) -> Pair<Int, String>): LlmGenerator {
        val preferences = mockk<TranslationPreferences>()
        every { preferences.translationTimeoutMs().get() } returns 10_000L
        every { preferences.aiRpmLimit().get() } returns 0
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            val (code, body) = onRequest(sent)
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1)
                .code(code).message("OK").body(body.toResponseBody()).build()
        }.build()
        return LlmGenerator(network, Json, preferences)
    }

    // Never touched on these paths: unstubbed mocks prove the guards run before any client is built.
    private fun generator() = LlmGenerator(networkHelper = mockk(), json = Json, preferences = mockk())

    private val request = LlmGenerationRequest(systemPrompt = "system", input = "input")

    private fun provider(type: AIProviderType) = AIProvider(
        id = "id",
        alias = "Provider",
        type = type,
        endpoint = "https://example.com/v1",
        model = "model",
    )
}
