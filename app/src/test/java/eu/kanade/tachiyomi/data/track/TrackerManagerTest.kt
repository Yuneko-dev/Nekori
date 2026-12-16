package eu.kanade.tachiyomi.data.track

import eu.kanade.domain.track.service.TrackPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class TrackerManagerTest {

    private lateinit var previousInjekt: InjektScope

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(TrackPreferences(InMemoryPreferenceStore()))
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `mangaOnlyTrackers excludes kitsu and preserves shikimori, bangumi, and hikka`() {
        val manager = TrackerManager()

        assertFalse(manager.kitsu in manager.mangaOnlyTrackers)
        assertTrue(manager.kitsu in manager.novelTrackers)
        assertEquals(
            listOf(manager.shikimori, manager.bangumi, manager.hikka),
            manager.mangaOnlyTrackers,
        )
    }

    @Test
    fun `trackers contains all 11 Nekori trackers and excludes removed manga-only trackers`() {
        val manager = TrackerManager()

        assertEquals(11, manager.trackers.size)
        assertEquals(
            listOf(
                manager.mangaBaka,
                manager.myAnimeList,
                manager.aniList,
                manager.kitsu,
                manager.shikimori,
                manager.bangumi,
                manager.mangaUpdates,
                manager.novelUpdates,
                manager.novelList,
                manager.ranobeDb,
                manager.hikka,
            ),
            manager.trackers,
        )

        val names = manager.trackers.map { it.name.lowercase() }.toSet()
        for (removed in listOf("suwayomi", "comick", "komga", "kavita")) {
            assertFalse(removed in names, "Removed tracker $removed should not be registered")
        }
        // Reserved IDs for Komga (6), Kavita (8), Suwayomi (9), Comick (12)
        for (reservedId in listOf(6L, 8L, 9L, 12L)) {
            assertNull(manager.get(reservedId), "Reserved ID $reservedId should not be registered")
        }
    }
}
