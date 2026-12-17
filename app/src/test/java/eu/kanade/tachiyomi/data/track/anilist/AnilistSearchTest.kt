package eu.kanade.tachiyomi.data.track.anilist

import android.os.SystemClock
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anilist.dto.ALOAuth
import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.track.model.Track as DomainTrack

class AnilistSearchTest {

    private lateinit var json: Json
    private lateinit var trackPreferences: TrackPreferences
    private lateinit var networkHelper: NetworkHelper
    private val capturedRequests = mutableListOf<Pair<String, JsonObject>>()

    @BeforeEach
    fun setUp() {
        capturedRequests.clear()
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L

        json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
        trackPreferences = TrackPreferences(InMemoryPreferenceStore())

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val bodyText = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val payload = json.parseToJsonElement(bodyText).jsonObject
                val operationName = payload["operationName"]!!.jsonPrimitive.content
                val variables = payload["variables"]?.jsonObject ?: JsonObject(emptyMap())
                capturedRequests += operationName to variables

                val responseBody = when (operationName) {
                    "AniListGetNovelDetails" -> pageMediaResponse(
                        mediaJson(id = 12345, format = "NOVEL", title = "Novel By ID"),
                    )
                    "AniListSearchNovels" -> pageMediaResponse(
                        mediaJson(id = 67890, format = "NOVEL", title = "Searched Novel"),
                    )
                    "AniListGetMangaDetails" -> pageMediaResponse(
                        mediaJson(id = 12345, format = "MANGA", title = "Manga By ID"),
                    )
                    "AniListSearchManga" -> pageMediaResponse(
                        mediaJson(id = 54321, format = "MANGA", title = "Searched Manga"),
                    )
                    "AniListGetLibManga" -> """
                        {
                            "data": {
                                "Page": {
                                    "mediaList": [{
                                        "id": 98765,
                                        "status": "CURRENT",
                                        "scoreRaw": 80,
                                        "progress": 5,
                                        "private": false,
                                        "startedAt": { "year": null, "month": null, "day": null },
                                        "completedAt": { "year": null, "month": null, "day": null },
                                        "media": ${mediaJson(id = 12345, format = "NOVEL", title = "Tracked Novel")}
                                    }]
                                }
                            }
                        }
                    """.trimIndent()
                    "AniListDeleteManga" -> """{"data":{"DeleteMediaListEntry":{"deleted":true}}}"""
                    else -> error("Unexpected AniList operation: $operationName")
                }

                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json")
                    .body(responseBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        networkHelper = mockk<NetworkHelper> {
            every { this@mockk.client } returns client
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    @Test
    fun `searchNovels routes id prefix to GetNovelDetails and text to SearchNovels`() = runTest {
        val anilist = createAuthenticatedAnilist()

        val byIdResults = anilist.searchNovels("id:12345")
        assertEquals(listOf(12345L), byIdResults.map { it.remote_id })
        assertEquals(listOf("NOVEL"), byIdResults.map { it.publishing_type })

        val byTitleResults = anilist.searchNovels("title")
        assertEquals(listOf(67890L), byTitleResults.map { it.remote_id })
        assertEquals(listOf("NOVEL"), byTitleResults.map { it.publishing_type })

        assertEquals(2, capturedRequests.size)
        assertEquals("AniListGetNovelDetails", capturedRequests[0].first)
        assertEquals(12345, capturedRequests[0].second["manga_id"]?.jsonPrimitive?.int)

        assertEquals("AniListSearchNovels", capturedRequests[1].first)
        assertEquals("title", capturedRequests[1].second["search"]?.jsonPrimitive?.content)
    }

    @Test
    fun `search routes id prefix to GetMangaDetails and text to SearchManga`() = runTest {
        val anilist = createAuthenticatedAnilist()

        val byIdResults = anilist.search("id:12345")
        assertEquals(listOf(12345L), byIdResults.map { it.remote_id })
        assertEquals(listOf("Manga"), byIdResults.map { it.publishing_type })

        val byTitleResults = anilist.search("title")
        assertEquals(listOf(54321L), byTitleResults.map { it.remote_id })
        assertEquals(listOf("Manga"), byTitleResults.map { it.publishing_type })

        assertEquals(2, capturedRequests.size)
        assertEquals("AniListGetMangaDetails", capturedRequests[0].first)
        assertEquals(12345, capturedRequests[0].second["manga_id"]?.jsonPrimitive?.int)

        assertEquals("AniListSearchManga", capturedRequests[1].first)
        assertEquals("title", capturedRequests[1].second["search"]?.jsonPrimitive?.content)
    }

    @Test
    fun `searchNovels with non-numeric id prefix falls back to AniListSearchNovelsQuery`() = runTest {
        val anilist = createAuthenticatedAnilist()

        val results = anilist.searchNovels("id:abc")
        assertEquals(listOf(67890L), results.map { it.remote_id })
        assertEquals(1, capturedRequests.size)
        assertEquals("AniListSearchNovels", capturedRequests.single().first)
        assertEquals("id:abc", capturedRequests.single().second["search"]?.jsonPrimitive?.content)
    }

    @Test
    fun `delete resolves missing libraryId and passes libraryId to AniListDeleteManga`() = runTest {
        val anilist = createAuthenticatedAnilist()
        val trackWithoutLibraryId = DomainTrack(
            id = 7L,
            mangaId = 1L,
            trackerId = TrackerManager.ANILIST,
            remoteId = 12345L,
            libraryId = null,
            title = "Tracked Novel",
            lastChapterRead = 5.0,
            totalChapters = 10L,
            status = Anilist.READING,
            score = 80.0,
            remoteUrl = "https://anilist.co/manga/12345",
            startDate = null,
            finishDate = null,
            private = false,
        )

        anilist.delete(trackWithoutLibraryId)

        assertEquals(2, capturedRequests.size)
        assertEquals("AniListGetLibManga", capturedRequests[0].first)
        assertEquals("AniListDeleteManga", capturedRequests[1].first)
        assertEquals(98765, capturedRequests[1].second["library_id"]?.jsonPrimitive?.int)
    }

    private fun createAuthenticatedAnilist(): Anilist {
        val anilist = Anilist(TrackerManager.ANILIST).also { tracker ->
            tracker.attachDependencies(
                TrackerDependencies(
                    context = mockk(relaxed = true),
                    networkService = networkHelper,
                    trackPreferences = trackPreferences,
                    json = json,
                    addTracksLazy = lazy { mockk(relaxed = true) },
                    insertTrack = mockk(relaxed = true),
                ),
            )
        }
        val oauth = ALOAuth(
            accessToken = "test-access-token",
            expires = System.currentTimeMillis() + 3_600_000L,
        )
        anilist.saveCredentials("1", oauth.accessToken)
        anilist.saveOAuth(oauth)
        return anilist
    }

    private fun pageMediaResponse(media: String) = """{"data":{"Page":{"media":[$media]}}}"""

    private fun mediaJson(id: Int, format: String, title: String): String = """
        {
            "__typename": "Media",
            "id": $id,
            "staff": { "edges": [] },
            "title": {
                "userPreferred": "$title",
                "english": "$title",
                "native": null,
                "romaji": "$title"
            },
            "synonyms": [],
            "coverImage": { "large": "https://example.invalid/cover.jpg" },
            "format": "$format",
            "countryOfOrigin": "JP",
            "status": "RELEASING",
            "chapters": 10,
            "description": null,
            "startDate": { "year": 2024, "month": 1, "day": 15 },
            "averageScore": 80
        }
    """.trimIndent()
}
