package eu.kanade.tachiyomi.data.track.kitsu

import com.apollographql.adapter.core.KotlinInstantAdapter
import com.apollographql.apollo.api.CustomScalarAdapters
import com.apollographql.apollo.api.json.BufferedSourceJsonReader
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import kotlin.time.Instant

class KitsuDateMappingTest {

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
    fun `missing dates use the tracker sentinel while present dates retain milliseconds`() = runTest {
        val capturedVariables = mutableListOf<JsonObject>()
        var findResponseDates = Pair<String?, String?>(null, null)

        val api = createKitsuApi { operationName, variables ->
            when (operationName) {
                "KitsuUpdateLibManga" -> {
                    capturedVariables += variables
                    """{"data":{"libraryEntry":{"update":{"errors":null,"libraryEntry":{"id":"777"}}}}}"""
                }
                "KitsuFindLibManga" -> {
                    val (startedAt, finishedAt) = findResponseDates
                    val startedJson = startedAt?.let { "\"$it\"" } ?: "null"
                    val finishedJson = finishedAt?.let { "\"$it\"" } ?: "null"
                    """
                        {
                            "data": {
                                "findMangaById": {
                                    "__typename": "Manga",
                                    "id": "26776",
                                    "titles": { "preferred": "Re:Zero", "localized": {}, "alternatives": [] },
                                    "chapterCount": 12,
                                    "staff": { "nodes": [] },
                                    "posterImage": null,
                                    "description": { "en": "Synopsis" },
                                    "status": "CURRENT",
                                    "subtype": "NOVEL",
                                    "startDate": null,
                                    "slug": "re-zero-novel",
                                    "averageRating": 82.5,
                                    "myLibraryEntry": {
                                        "id": "777",
                                        "private": false,
                                        "progress": 3,
                                        "rating": 16,
                                        "status": "CURRENT",
                                        "startedAt": $startedJson,
                                        "finishedAt": $finishedJson
                                    }
                                }
                            }
                        }
                    """.trimIndent()
                }
                else -> error("Unexpected operation: $operationName")
            }
        }

        // Unset 0L dates serialize as null (absent)
        val unsetTrack = Track.create(TrackerManager.KITSU).apply {
            remote_id = 26776L
            library_id = 777L
            status = Kitsu.READING
            started_reading_date = 0L
            finished_reading_date = 0L
        }
        api.updateLibManga(unsetTrack)
        assertEquals(JsonNull, capturedVariables[0]["startedAt"])
        assertEquals(JsonNull, capturedVariables[0]["finishedAt"])

        // Absent remote dates map back to 0L sentinel
        val foundUnset = api.findLibManga(unsetTrack)
        assertNotNull(foundUnset)
        assertEquals(0L, foundUnset!!.started_reading_date)
        assertEquals(0L, foundUnset.finished_reading_date)

        // Present dates preserve exact milliseconds via Instant / KotlinInstantAdapter
        val startedMillis = 1_700_000_000_123L
        val finishedMillis = 1_700_086_400_456L
        val datedTrack = Track.create(TrackerManager.KITSU).apply {
            remote_id = 26776L
            library_id = 777L
            status = Kitsu.COMPLETED
            started_reading_date = startedMillis
            finished_reading_date = finishedMillis
        }
        api.updateLibManga(datedTrack)
        val sentStarted = capturedVariables[1]["startedAt"]!!.jsonPrimitive.content
        val sentFinished = capturedVariables[1]["finishedAt"]!!.jsonPrimitive.content
        assertEquals(Instant.fromEpochMilliseconds(startedMillis).toString(), sentStarted)
        assertEquals(Instant.fromEpochMilliseconds(finishedMillis).toString(), sentFinished)

        findResponseDates = sentStarted to sentFinished
        val foundDated = api.findLibManga(datedTrack)
        assertNotNull(foundDated)
        assertEquals(startedMillis, foundDated!!.started_reading_date)
        assertEquals(finishedMillis, foundDated.finished_reading_date)
    }

    @Test
    fun `malformed ISO8601 date is rejected by KotlinInstantAdapter`() {
        val reader = BufferedSourceJsonReader(Buffer().writeUtf8("\"unknown\""))
        assertThrows(IllegalArgumentException::class.java) {
            KotlinInstantAdapter.fromJson(reader, CustomScalarAdapters.Empty)
        }
    }

    private fun createKitsuApi(
        respond: (operationName: String, variables: JsonObject) -> String,
    ): KitsuApi {
        val json = Injekt.get<Json>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val bodyText = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val payload = json.parseToJsonElement(bodyText).jsonObject
                val operationName = payload["operationName"]!!.jsonPrimitive.content
                val variables = payload["variables"]?.jsonObject ?: JsonObject(emptyMap())

                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json")
                    .body(respond(operationName, variables).toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val interceptor = mockk<KitsuInterceptor>()
        every { interceptor.intercept(any()) } answers {
            val chain = firstArg<Interceptor.Chain>()
            chain.proceed(chain.request())
        }

        return KitsuApi(TrackerManager.KITSU, client, interceptor)
    }
}
