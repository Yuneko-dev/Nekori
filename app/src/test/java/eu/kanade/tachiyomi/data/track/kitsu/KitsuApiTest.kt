package eu.kanade.tachiyomi.data.track.kitsu

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import kotlin.time.Instant
import tachiyomi.domain.track.model.Track as DomainTrack

class KitsuApiTest {

    private lateinit var previousInjekt: InjektScope
    private lateinit var trackPreferences: TrackPreferences

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        trackPreferences = TrackPreferences(InMemoryPreferenceStore())
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
            addSingleton(trackPreferences)
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `search queries GraphQL and retains only NOVEL results`() = runTest {
        val capturedRequests = mutableListOf<Pair<String, JsonObject>>()
        val nodesJson = listOf(
            mangaNodeJson(
                id = "26776",
                title = "Re:Zero kara Hajimeru Isekai Seikatsu",
                subtype = "NOVEL",
                slug = "re-zero-novel",
            ),
            mangaNodeJson(id = "1001", title = "Sample Manga", subtype = "MANGA"),
            mangaNodeJson(id = "1002", title = "Sample Oneshot", subtype = "ONESHOT"),
            mangaNodeJson(id = "1003", title = "Sample Doujin", subtype = "DOUJIN"),
            mangaNodeJson(id = "1004", title = "Sample OEL", subtype = "OEL"),
            "null",
            mangaNodeJson(id = "1005", title = "Unknown Subtype", subtype = "UNKNOWN_SUBTYPE"),
            mangaNodeJson(id = "37890", title = "Re:Zero Ex", subtype = "NOVEL", slug = "re-zero-ex"),
        ).joinToString(",")

        val api = createKitsuApi { operationName, variables ->
            capturedRequests += operationName to variables
            """{"data":{"searchMangaByTitle":{"nodes":[$nodesJson]}}}"""
        }

        val results = api.search("re zero")

        assertEquals(1, capturedRequests.size)
        val (operationName, variables) = capturedRequests.single()
        assertEquals("KitsuSearchMangaByTitle", operationName)
        assertEquals("re zero", variables["query"]?.jsonPrimitive?.content)

        assertEquals(listOf(26776L, 37890L), results.map { it.remote_id })
        assertEquals(listOf("Novel", "Novel"), results.map { it.publishing_type })
    }

    @Test
    fun `getMangaDetails by numeric id returns novel and routes to KitsuGetMangaDetailsById`() = runTest {
        val capturedRequests = mutableListOf<Pair<String, JsonObject>>()
        val api = createKitsuApi { operationName, variables ->
            capturedRequests += operationName to variables
            val node = mangaNodeJson(id = "26776", title = "Re:Zero", subtype = "NOVEL", slug = "re-zero-novel")
            """{"data":{"findMangaById":$node}}"""
        }

        val result = api.getMangaDetails("26776")

        assertNotNull(result)
        assertEquals(26776L, result!!.remote_id)
        assertEquals("Novel", result.publishing_type)
        assertEquals(1, capturedRequests.size)
        assertEquals("KitsuGetMangaDetailsById", capturedRequests.single().first)
        assertEquals("26776", capturedRequests.single().second["id"]?.jsonPrimitive?.content)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MANGA", "ONESHOT", "DOUJIN", "OEL", "UNKNOWN_SUBTYPE"])
    fun `getMangaDetails by numeric id filters out non-novel subtypes`(subtype: String) = runTest {
        val api = createKitsuApi { _, _ ->
            val node = mangaNodeJson(id = "1001", title = "Non Novel", subtype = subtype)
            """{"data":{"findMangaById":$node}}"""
        }

        assertNull(api.getMangaDetails("1001"))
    }

    @Test
    fun `getMangaDetails by numeric id returns null when findMangaById is null`() = runTest {
        val api = createKitsuApi { _, _ ->
            """{"data":{"findMangaById":null}}"""
        }

        assertNull(api.getMangaDetails("999999"))
    }

    @Test
    fun `getMangaDetails by slug returns novel and routes to KitsuGetMangaDetailsBySlug`() = runTest {
        val capturedRequests = mutableListOf<Pair<String, JsonObject>>()
        val api = createKitsuApi { operationName, variables ->
            capturedRequests += operationName to variables
            val node = mangaNodeJson(id = "26776", title = "Re:Zero", subtype = "NOVEL", slug = "re-zero-novel")
            """{"data":{"findMangaBySlug":$node}}"""
        }

        val result = api.getMangaDetails("re-zero-novel")

        assertNotNull(result)
        assertEquals(26776L, result!!.remote_id)
        assertEquals("Novel", result.publishing_type)
        assertEquals(1, capturedRequests.size)
        assertEquals("KitsuGetMangaDetailsBySlug", capturedRequests.single().first)
        assertEquals("re-zero-novel", capturedRequests.single().second["slug"]?.jsonPrimitive?.content)
    }

    @ParameterizedTest
    @ValueSource(strings = ["MANGA", "ONESHOT", "DOUJIN", "OEL", "UNKNOWN_SUBTYPE"])
    fun `getMangaDetails by slug filters out non-novel subtypes`(subtype: String) = runTest {
        val api = createKitsuApi { _, _ ->
            val node = mangaNodeJson(id = "1001", title = "Non Novel", subtype = subtype, slug = "non-novel")
            """{"data":{"findMangaBySlug":$node}}"""
        }

        assertNull(api.getMangaDetails("non-novel"))
    }

    @Test
    fun `getMangaDetails by slug returns null when findMangaBySlug is null`() = runTest {
        val api = createKitsuApi { _, _ ->
            """{"data":{"findMangaBySlug":null}}"""
        }

        assertNull(api.getMangaDetails("missing-slug"))
    }

    @ParameterizedTest
    @ValueSource(strings = [Kitsu.RATING_SIMPLE, Kitsu.RATING_REGULAR, Kitsu.RATING_ADVANCED])
    fun `indexToScore returns 0 for -1 and 0 across all rating scales`(ratingSystem: String) {
        trackPreferences.kitsuScoreType.set(ratingSystem)
        val kitsu = Kitsu(TrackerManager.KITSU)

        assertEquals(0.0, kitsu.indexToScore(-1))
        assertEquals(0.0, kitsu.indexToScore(0))
    }

    @Test
    fun `rating scales map score lists, 20-point scale, display scores, and 10-point score`() {
        val kitsu = Kitsu(TrackerManager.KITSU)

        // Simple (4 smileys -> 2, 8, 14, 20)
        trackPreferences.kitsuScoreType.set(Kitsu.RATING_SIMPLE)
        assertEquals(listOf("-", "😡", "😐", "😊", "😀"), kitsu.getScoreList())
        assertEquals(listOf(2.0, 8.0, 14.0, 20.0), (1..4).map { kitsu.indexToScore(it) })
        assertEquals("-", kitsu.displayScore(domainTrack(0.0)))
        assertEquals("😡", kitsu.displayScore(domainTrack(2.0)))
        assertEquals("😐", kitsu.displayScore(domainTrack(8.0)))
        assertEquals("😊", kitsu.displayScore(domainTrack(14.0)))
        assertEquals("😀", kitsu.displayScore(domainTrack(20.0)))

        // Regular (0..5 stars step 0.5 -> 2, 4, ..., 20)
        trackPreferences.kitsuScoreType.set(Kitsu.RATING_REGULAR)
        val regularScores = kitsu.getScoreList()
        assertEquals(11, regularScores.size)
        assertEquals("0 ★", regularScores.first())
        assertEquals("5 ★", regularScores.last())
        assertEquals((2..20 step 2).map(Int::toDouble), (1..10).map { kitsu.indexToScore(it) })
        assertEquals("0 ★", kitsu.displayScore(domainTrack(0.0)))
        assertEquals("0.5 ★", kitsu.displayScore(domainTrack(2.0)))
        assertEquals("5 ★", kitsu.displayScore(domainTrack(20.0)))

        // Advanced (0, 1..10 step 0.5 -> 2..20)
        trackPreferences.kitsuScoreType.set(Kitsu.RATING_ADVANCED)
        val advancedScores = kitsu.getScoreList()
        assertEquals(20, advancedScores.size)
        assertEquals("0", advancedScores.first())
        assertEquals("1", advancedScores[1])
        assertEquals("10", advancedScores.last())
        assertEquals((2..20).map(Int::toDouble), (1..19).map { kitsu.indexToScore(it) })
        assertEquals("0", kitsu.displayScore(domainTrack(0.0)))
        assertEquals("1", kitsu.displayScore(domainTrack(2.0)))
        assertEquals("7.5", kitsu.displayScore(domainTrack(15.0)))
        assertEquals("10", kitsu.displayScore(domainTrack(20.0)))

        // 10-point score halves native 2-20 score
        assertEquals(0.0, kitsu.get10PointScore(domainTrack(0.0)))
        assertEquals(7.5, kitsu.get10PointScore(domainTrack(15.0)))
        assertEquals(10.0, kitsu.get10PointScore(domainTrack(20.0)))
    }

    private fun createKitsuApi(
        respond: (operationName: String, variables: JsonObject) -> String,
    ): KitsuApi {
        val json = Injekt.get<Json>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                assertEquals("https://kitsu.app/api/graphql", request.url.toString())
                assertEquals("POST", request.method)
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

    private fun mangaNodeJson(
        id: String,
        title: String,
        subtype: String,
        slug: String = "slug-$id",
    ): String = """
        {
            "__typename": "Manga",
            "id": "$id",
            "titles": {
                "preferred": "$title",
                "localized": {},
                "alternatives": []
            },
            "chapterCount": 12,
            "staff": { "nodes": [] },
            "posterImage": null,
            "description": { "en": "Synopsis" },
            "status": "CURRENT",
            "subtype": "$subtype",
            "startDate": "2014-01-24",
            "slug": "$slug",
            "averageRating": 82.5
        }
    """.trimIndent()

    private fun domainTrack(score: Double) = DomainTrack(
        id = 1L,
        mangaId = 1L,
        trackerId = TrackerManager.KITSU,
        remoteId = 26776L,
        libraryId = 1L,
        title = "Re:Zero",
        lastChapterRead = 0.0,
        totalChapters = 12L,
        status = Kitsu.READING,
        score = score,
        remoteUrl = "https://kitsu.app/manga/re-zero-novel",
        startDate = null,
        finishDate = null,
        private = false,
    )
}
