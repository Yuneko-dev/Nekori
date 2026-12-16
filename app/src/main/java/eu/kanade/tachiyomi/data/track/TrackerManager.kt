package eu.kanade.tachiyomi.data.track

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.bangumi.Bangumi
import eu.kanade.tachiyomi.data.track.hikka.Hikka
import eu.kanade.tachiyomi.data.track.kitsu.Kitsu
import eu.kanade.tachiyomi.data.track.mangabaka.MangaBaka
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.data.track.novellist.NovelList
import eu.kanade.tachiyomi.data.track.novelupdates.NovelUpdates
import eu.kanade.tachiyomi.data.track.ranobedb.RanobeDb
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import kotlinx.coroutines.flow.combine

@SingleIn(AppScope::class)
class TrackerManager private constructor(
    dependencies: TrackerDependencies?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) {
    @Inject
    constructor(dependencies: TrackerDependencies) : this(dependencies, Unit)

    constructor() : this(null, Unit)

    companion object {
        const val ANILIST = 2L
        const val KITSU = 3L

        // IDs 6 (Komga), 8 (Kavita), 9 (Suwayomi) and 12 (Comick) remain reserved for existing rows and backups.
        // 12L reserved for Comick
        const val MANGABAKA = 11L
        const val NOVELUPDATES = 100L
        const val NOVELLIST = 101L
        const val RANOBEDB = 102L
    }

    val myAnimeList = MyAnimeList(1L)
    val aniList = Anilist(ANILIST)
    val kitsu = Kitsu(KITSU)
    val shikimori = Shikimori(4L)
    val bangumi = Bangumi(5L)
    val mangaUpdates = MangaUpdates(7L)
    val hikka = Hikka(10L)
    val mangaBaka = MangaBaka(MANGABAKA)

    // Exclusive to tsundoku: re-keyed into the 100+ range to stay clear of upstream mihon's ids.
    val novelUpdates = NovelUpdates(NOVELUPDATES)
    val novelList = NovelList(NOVELLIST)
    val ranobeDb = RanobeDb(RANOBEDB)

    val trackers = listOf(
        mangaBaka,
        myAnimeList,
        aniList,
        kitsu,
        shikimori,
        bangumi,
        mangaUpdates,
        novelUpdates,
        novelList,
        ranobeDb,
        hikka,
    )

    /**
     * Trackers that support novel tracking.
     * - NovelUpdates & NovelList & RanobeDB: Novel-specific trackers
     * - MyAnimeList, Anilist, MangaUpdates, MangaBaka: Support both manga and novels
     */
    val novelTrackers = trackers

    /**
     * Trackers that are only for manga (no novel support).
     * These should be hidden when tracking novels.
     */
    val mangaOnlyTrackers = listOf(shikimori, bangumi, hikka)

    /**
     * Trackers that are only for novels.
     * These should be hidden when tracking manga.
     */
    val novelOnlyTrackers = listOf(novelUpdates, novelList, ranobeDb)

    init {
        dependencies?.let { deps ->
            trackers.forEach { tracker ->
                (tracker as? BaseTracker)?.attachDependencies(deps)
            }
        }
    }

    fun loggedInTrackers() = trackers.filter { it.isLoggedIn }

    fun loggedInNovelTrackers() = novelTrackers.filter { it.isLoggedIn }

    fun loggedInMangaTrackers() = trackers.filter { it.isLoggedIn && it !in novelOnlyTrackers }

    fun loggedInTrackersFlow() = combine(trackers.map { it.isLoggedInFlow }) {
        it.mapIndexedNotNull { index, isLoggedIn ->
            if (isLoggedIn) trackers[index] else null
        }
    }

    fun get(id: Long) = trackers.find { it.id == id }

    fun getAll(ids: Set<Long>) = trackers.filter { it.id in ids }
}
