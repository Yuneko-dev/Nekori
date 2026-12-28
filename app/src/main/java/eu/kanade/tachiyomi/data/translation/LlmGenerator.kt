package eu.kanade.tachiyomi.data.translation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.domain.translation.model.AIApiFamily
import tachiyomi.domain.translation.model.AIApiMode
import tachiyomi.domain.translation.model.AIProvider
import tachiyomi.domain.translation.model.AIProviderType
import tachiyomi.domain.translation.model.AiErrorCode
import tachiyomi.domain.translation.model.AiExecutionConfig
import tachiyomi.domain.translation.model.ApiKeyRotation
import tachiyomi.domain.translation.model.LlmGenerationRequest
import tachiyomi.domain.translation.model.LlmResult
import tachiyomi.domain.translation.model.mergeHeaders
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Talks to an OpenAI-compatible or Gemini provider, with no idea what the text is for.
 *
 * Everything provider-shaped lives here - endpoints, auth, custom headers, response extraction and
 * failure classification - so a new AI task only has to write a prompt and read [LlmResult].
 */
@Inject
@SingleIn(AppScope::class)
class LlmGenerator(
    private val networkHelper: NetworkHelper,
    private val json: Json,
    private val preferences: TranslationPreferences,
) {
    /** Requests-per-minute pacing, applied before a call is issued rather than inside it. */
    private val pacer = RequestPacer()

    // Only positions live beyond a request. Never keep credentials in the singleton.
    private val cursors = mutableMapOf<String, KeyCursor>()

    private class KeyCursor(val pool: Int, val index: Int)

    private suspend fun <T> call(config: AiExecutionConfig, block: suspend (String) -> T): T {
        // Select after the wait so a queued request observes failover and cancellation costs no turn.
        pacer.acquire(preferences.aiRpmLimit().get())
        val keys = config.apiKeys
        if (keys.size < 2) return block(keys.firstOrNull().orEmpty())

        val provider = requireNotNull(config.provider)
        val roundRobin = provider.keyRotation == ApiKeyRotation.ROUND_ROBIN
        val pool = 31 * keys.hashCode() + provider.keyRotation.ordinal
        val rejected = currentCoroutineContext()[AiRetryPolicy.KeyAttempts]?.rejected
        val cursor = synchronized(cursors) {
            var current = cursors[provider.id]?.takeIf { it.pool == pool && it.index < keys.size }
                ?: KeyCursor(pool, 0)
            // Another request may have taken the next turn during backoff.
            while (rejected != null && rejected.size < keys.size && current.index in rejected) {
                current = KeyCursor(pool, (current.index + 1) % keys.size)
            }
            cursors[provider.id] = if (roundRobin) KeyCursor(pool, (current.index + 1) % keys.size) else current
            current
        }
        try {
            return block(keys[cursor.index])
        } catch (e: LlmHttpException) {
            if (e.errorCode !in KEY_FAILURES) throw e
            rejected?.add(cursor.index)
            if (!roundRobin) {
                // Parallel failures for the same key must only move the cursor once.
                synchronized(cursors) {
                    if (cursors[provider.id] === cursor) {
                        cursors[provider.id] = KeyCursor(pool, (cursor.index + 1) % keys.size)
                    }
                }
            }
            throw e
        }
    }

    private var cachedClient: Pair<Long, OkHttpClient>? = null

    /**
     * Cached rather than rebuilt per call so the connection pool and the dispatcher's concurrency
     * budget survive between requests. Keyed by timeout alone - the RPM limit no longer lives on
     * the client, so changing it costs nothing here.
     */
    @Synchronized
    private fun client(): OkHttpClient {
        val timeoutMs = preferences.translationTimeoutMs().get()
        cachedClient?.takeIf { it.first == timeoutMs }?.let { return it.second }
        val built = networkHelper.client.withTranslationTimeout(timeoutMs)
        cachedClient = timeoutMs to built
        return built
    }

    suspend fun generate(config: AiExecutionConfig, request: LlmGenerationRequest): LlmResult =
        withContext(Dispatchers.IO) {
            if (!config.isComplete) {
                val provider = config.provider
                    ?: return@withContext LlmResult.Failure(
                        "No AI provider configured",
                        AiErrorCode.REQUEST_INVALID,
                    )
                val message = when {
                    provider.endpoint.isBlank() -> "Provider endpoint is missing for ${provider.alias}"
                    provider.model.isBlank() -> "Model is missing for ${provider.alias}"
                    else -> "API key is missing for ${provider.alias}"
                }
                return@withContext LlmResult.Failure(
                    message,
                    if (provider.requiresApiKey && config.apiKey.isBlank()) {
                        AiErrorCode.API_KEY_MISSING
                    } else {
                        AiErrorCode.REQUEST_INVALID
                    },
                )
            }
            val provider = requireNotNull(config.provider)
            try {
                LlmResult.Success(call(config) { execute(provider, it, request) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmHttpException) {
                LlmResult.Failure(e.message.orEmpty(), e.errorCode)
            } catch (e: IllegalArgumentException) {
                LlmResult.Failure(e.message ?: "Invalid provider request", AiErrorCode.REQUEST_INVALID)
            } catch (e: IOException) {
                // Call.await() wraps what OkHttp threw, and coroutines may wrap that once more.
                if (generateSequence<Throwable>(e) { it.cause }.any { it is InterruptedIOException }) {
                    LlmResult.Failure(e.message ?: "Request timed out", AiErrorCode.TIMEOUT)
                } else {
                    LlmResult.Failure(e.message ?: "Network request failed", AiErrorCode.NETWORK_ERROR)
                }
            } catch (e: Exception) {
                LlmResult.Failure(e.message ?: "Request failed", AiErrorCode.UNKNOWN)
            }
        }

    suspend fun loadModels(provider: AIProvider, apiKey: String): List<String> = withContext(Dispatchers.IO) {
        call(AiExecutionConfig(provider, apiKey)) { key ->
            if (provider.type.apiFamily == AIApiFamily.GEMINI) {
                loadGeminiModels(provider, key)
            } else {
                loadOpenAiModels(provider, key)
            }
        }
    }

    private suspend fun loadOpenAiModels(provider: AIProvider, apiKey: String): List<String> {
        val request = requestBuilder(provider, apiKey)
            .url(resolveProviderUrl(provider, "/models"))
            .get()
            .build()
        val models = parseProviderModels(json, send(request))
        return if (provider.type == AIProviderType.OPENAI) {
            models.filterNot { id -> NON_CHAT_MODEL_MARKERS.any { id.contains(it, ignoreCase = true) } }
        } else {
            models
        }
    }

    private suspend fun loadGeminiModels(provider: AIProvider, apiKey: String): List<String> {
        val baseUrl = resolveProviderUrl(provider, "/v1beta/models")
        val models = mutableListOf<String>()
        val visitedTokens = mutableSetOf<String>()
        var pageToken: String? = null
        var pageCount = 0
        do {
            // The first page was paced by call(). A page token stays with that same credential.
            if (pageCount > 0) pacer.acquire(preferences.aiRpmLimit().get())
            val url = baseUrl.newBuilder()
                .addQueryParameter("pageSize", GEMINI_MODELS_PAGE_SIZE.toString())
                .apply { pageToken?.let { addQueryParameter("pageToken", it) } }
                .build()
            val request = requestBuilder(provider, apiKey)
                .url(url)
                .get()
                .build()
            val root = json.parseToJsonElement(send(request)).jsonObject
            models += parseProviderModels(root)
            pageCount++
            val nextToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            pageToken = nextToken?.takeIf { visitedTokens.add(it) }
        } while (pageToken != null && pageCount < MAX_GEMINI_MODEL_PAGES)
        return models.distinct().sorted()
    }

    suspend fun testConnection(provider: AIProvider, apiKey: String) {
        val result = generate(
            AiExecutionConfig(provider = provider, apiKey = apiKey),
            LlmGenerationRequest(
                systemPrompt = "This is a connection test. Reply only with OK.",
                input = "Reply with OK.",
            ),
        )
        when (result) {
            is LlmResult.Success -> if (result.text.isBlank()) {
                throw IOException("Provider returned no text")
            }
            is LlmResult.Failure -> throw IOException(result.message)
        }
    }

    private suspend fun execute(provider: AIProvider, apiKey: String, request: LlmGenerationRequest): String {
        val wire = LlmRequestFactory.create(provider, request)
        val httpRequest = requestBuilder(provider, apiKey)
            .url(resolveProviderUrl(provider, wire.path))
            .post(wire.body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return extractContent(provider, json.parseToJsonElement(send(httpRequest)))
    }

    private suspend fun send(request: Request): String {
        val response = client().newCall(request).await()
        val body = response.use { it.body.string() }
        if (!response.isSuccessful) {
            val key = request.header("x-goog-api-key") ?: request.header("Authorization")?.removePrefix("Bearer ")
            val detail = if (key.isNullOrBlank()) body else body.replace(key, "[redacted]")
            val code = when {
                response.code == 402 -> AiErrorCode.QUOTA_EXCEEDED
                response.code == 400 && request.header("x-goog-api-key") != null && invalidGeminiKey(body) ->
                    AiErrorCode.API_KEY_INVALID
                else -> AiErrorCode.fromHttpStatus(response.code)
            }
            throw LlmHttpException("HTTP ${response.code}: $detail", code)
        }
        return body
    }

    // Gemini also uses HTTP 400 for ordinary request errors. Only a key-specific reason rotates.
    private fun invalidGeminiKey(body: String): Boolean {
        val error = runCatching { json.parseToJsonElement(body).jsonObject["error"] }.getOrNull() as? JsonObject
        val details = error?.get("details") as? JsonArray ?: return false
        return details.any { (it as? JsonObject)?.get("reason") == JsonPrimitive("API_KEY_INVALID") }
    }

    private fun requestBuilder(provider: AIProvider, apiKey: String): Request.Builder {
        // OkHttp can include an invalid header value in its exception message.
        if (apiKey.any { it !in ' '..'~' && it != '\t' }) {
            throw LlmHttpException("Invalid API key format", AiErrorCode.API_KEY_INVALID)
        }
        val authHeaders = buildMap {
            put("Content-Type", "application/json")
            when {
                apiKey.isBlank() -> Unit
                // Gemini takes the key as a query parameter too; the header keeps it out of URLs.
                provider.type.apiFamily == AIApiFamily.GEMINI -> put("x-goog-api-key", apiKey)
                else -> put("Authorization", "Bearer $apiKey")
            }
        }
        val customHeaders = provider.customHeaders.takeIf {
            provider.type.apiFamily == AIApiFamily.OPENAI_COMPATIBLE
        }.orEmpty()
        return Request.Builder().apply {
            mergeHeaders(authHeaders, customHeaders).forEach(::header)
        }
    }

    private fun extractContent(provider: AIProvider, root: JsonElement): String {
        val obj = root.jsonObject
        return when {
            provider.type.apiFamily == AIApiFamily.GEMINI -> obj["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            provider.type.supportsApiMode && provider.apiMode == AIApiMode.RESPONSES ->
                obj["output_text"]?.jsonPrimitive?.contentOrNull ?: extractResponsesOutputText(obj)
            else -> obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")
                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
        } ?: throw LlmHttpException("Provider returned no text", AiErrorCode.SERVICE_UNAVAILABLE)
    }

    private fun extractResponsesOutputText(obj: JsonObject): String? {
        val items = obj["output"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        fun JsonObject.firstContentText(): String? =
            this["content"]?.jsonArray
                ?.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
                ?.firstOrNull()
        return items.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "message" }?.firstContentText()
            ?: items.firstNotNullOfOrNull { it.firstContentText() }
    }

    private class LlmHttpException(message: String, val errorCode: AiErrorCode) : IOException(message)

    private companion object {
        val KEY_FAILURES = setOf(AiErrorCode.API_KEY_INVALID, AiErrorCode.RATE_LIMITED, AiErrorCode.QUOTA_EXCEEDED)
        const val GEMINI_MODELS_PAGE_SIZE = 1000
        const val MAX_GEMINI_MODEL_PAGES = 20
        val NON_CHAT_MODEL_MARKERS = listOf(
            "embedding",
            "tts",
            "whisper",
            "dall-e",
            "image",
            "audio",
            "realtime",
            "transcribe",
            "moderation",
        )
    }
}

/** The key rides in the `x-goog-api-key`/`Authorization` header, so no family needs it in the URL. */
internal fun resolveProviderUrl(provider: AIProvider, path: String): HttpUrl =
    "${provider.endpoint.trimEnd('/')}$path".toHttpUrl()

internal fun parseProviderModels(json: Json, body: String): List<String> =
    parseProviderModels(json.parseToJsonElement(body).jsonObject)

private fun parseProviderModels(root: JsonObject): List<String> {
    val entries = root["data"]?.jsonArray ?: root["models"]?.jsonArray.orEmpty()
    return entries.mapNotNull { element ->
        val obj = element.jsonObject
        val methods = obj["supportedGenerationMethods"] as? JsonArray
        if (methods != null && methods.none { (it as? JsonPrimitive)?.contentOrNull == "generateContent" }) {
            return@mapNotNull null
        }
        obj["id"]?.jsonPrimitive?.contentOrNull
            ?: obj["name"]?.jsonPrimitive?.contentOrNull?.substringAfterLast('/')
    }.sorted()
}
