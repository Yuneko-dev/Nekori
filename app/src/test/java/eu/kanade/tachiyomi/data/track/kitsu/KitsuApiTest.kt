package eu.kanade.tachiyomi.data.track.kitsu

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class KitsuApiTest {

    private lateinit var previousInjekt: InjektScope

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `search sends subtype novel in algolia facetFilters and returns only novels`() = runTest {
        val capturedRequests = mutableListOf<Pair<Request, String?>>()
        val algoliaResponse = """
            {
                "hits": [
                    {
                        "id": 26776,
                        "canonicalTitle": "Re:Zero kara Hajimeru Isekai Seikatsu",
                        "chapterCount": null,
                        "subtype": "novel",
                        "posterImage": null,
                        "synopsis": "LN",
                        "averageRating": 82.5,
                        "startDate": 1390521600,
                        "endDate": null
                    },
                    {
                        "id": 1001,
                        "canonicalTitle": "Sample Manga",
                        "chapterCount": 50,
                        "subtype": "manga",
                        "posterImage": null,
                        "synopsis": null,
                        "averageRating": null,
                        "startDate": null,
                        "endDate": null
                    },
                    {
                        "id": 1002,
                        "canonicalTitle": "Sample Oneshot",
                        "chapterCount": 1,
                        "subtype": "oneshot",
                        "posterImage": null,
                        "synopsis": null,
                        "averageRating": null,
                        "startDate": null,
                        "endDate": null
                    },
                    {
                        "id": 1003,
                        "canonicalTitle": "Sample Doujin",
                        "chapterCount": 3,
                        "subtype": "doujin",
                        "posterImage": null,
                        "synopsis": null,
                        "averageRating": null,
                        "startDate": null,
                        "endDate": null
                    },
                    {
                        "id": 1004,
                        "canonicalTitle": "Sample OEL",
                        "chapterCount": 12,
                        "subtype": "oel",
                        "posterImage": null,
                        "synopsis": null,
                        "averageRating": null,
                        "startDate": null,
                        "endDate": null
                    },
                    {
                        "id": 1005,
                        "canonicalTitle": "Missing Subtype",
                        "chapterCount": null,
                        "subtype": null,
                        "posterImage": null,
                        "synopsis": null,
                        "averageRating": null,
                        "startDate": null,
                        "endDate": null
                    },
                    {
                        "id": 37890,
                        "canonicalTitle": "Re:Zero Ex",
                        "chapterCount": 20,
                        "subtype": "novel",
                        "posterImage": null,
                        "synopsis": "Side story",
                        "averageRating": 78.0,
                        "startDate": 1435104000,
                        "endDate": null
                    }
                ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val bodyText = request.body?.let { body ->
                    Buffer().also { body.writeTo(it) }.readUtf8()
                }
                capturedRequests += request to bodyText

                val responseBody = when (request.url.toString()) {
                    "https://kitsu.app/api/edge/algolia-keys/media/" -> """{"media":{"key":"test-algolia-key"}}"""
                    "https://awqo5j657s-dsn.algolia.net/1/indexes/production_media/query/" -> algoliaResponse
                    else -> error("Unexpected URL: ${request.url}")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseBody.toResponseBody())
                    .build()
            }
            .build()

        val interceptor = mockk<KitsuInterceptor>()
        every { interceptor.intercept(any()) } answers {
            val chain = firstArg<Interceptor.Chain>()
            chain.proceed(chain.request())
        }

        val api = KitsuApi(client, interceptor)
        val results = api.search("re zero")

        assertEquals(2, capturedRequests.size)
        val (algoliaRequest, algoliaBody) = capturedRequests[1]
        assertEquals("POST", algoliaRequest.method)
        assertEquals("test-algolia-key", algoliaRequest.header("X-Algolia-API-Key"))

        val json = Injekt.get<Json>()
        val params = json.parseToJsonElement(algoliaBody!!).jsonObject["params"]!!.jsonPrimitive.content
        assertTrue(
            params.contains("&facetFilters=%5B%22kind%3Amanga%22%2C%22subtype%3Anovel%22%5D&"),
            "Expected facetFilters for kind:manga and subtype:novel in params, got: $params",
        )
        assertTrue(params.startsWith("query=re+zero&"), "Expected encoded query in params, got: $params")

        assertEquals(listOf(26776L, 37890L), results.map { it.remote_id })
        assertEquals(listOf("novel", "novel"), results.map { it.publishing_type })
    }
}
