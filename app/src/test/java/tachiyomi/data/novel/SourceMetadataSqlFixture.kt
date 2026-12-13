package tachiyomi.data.novel

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Chapters
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Mangas
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks

/** Real repositories/schema, matching the existing app JDBC fixtures; no Android storage substitution claim. */
internal class SourceMetadataSqlFixture private constructor(
    val driver: JdbcSqliteDriver,
    val database: Database,
) : AutoCloseable {
    val works = MangaRepositoryImpl(database)
    val chapters = ChapterRepositoryImpl(database)
    val structure = NovelStructureRepositoryImpl(database)
    val preferences = LibraryPreferences(InMemoryPreferenceStore())

    suspend fun work(
        path: String = " //raw//work/#tail/ ",
        memo: JsonObject = JsonObject(emptyMap()),
        favorite: Boolean = false,
        source: Long = 991L,
    ): Manga = works.insertNetworkManga(
        listOf(
            Manga.create().copy(
                url = path,
                source = source,
                title = "Novel",
                memo = memo,
                favorite = favorite,
                isNovel = true,
            ),
        ),
    ).single()

    suspend fun chapter(work: Manga, path: String, memo: JsonObject = JsonObject(emptyMap())): Chapter =
        chapters.addAll(
            listOf(
                Chapter.create().copy(
                    mangaId = work.id, url = path, name = "Chapter", chapterNumber = 1.0,
                    dateUpload = 100L, read = true, bookmark = true, lastPageRead = 37L, memo = memo,
                ),
            ),
        ).single()

    fun sync() = SyncChaptersWithSource(
        downloadManager = mockk(relaxed = true),
        downloadProvider = mockk(relaxed = true),
        chapterRepository = chapters,
        shouldUpdateDbChapter = ShouldUpdateDbChapter(),
        updateManga = mockk<UpdateManga>(relaxed = true),
        updateChapter = UpdateChapter(chapters),
        getChaptersByMangaId = GetChaptersByMangaId(chapters),
        getExcludedScanlators = mockk { coEvery { await(any()) } returns emptySet() },
        libraryPreferences = preferences,
        translatedChapterRepository = mockk(relaxed = true),
        novelStructureRepository = structure,
    )

    fun restorer(): MangaRestorer {
        val getChapters = GetChaptersByMangaId(chapters)
        return MangaRestorer(
            database = database,
            getCategories = GetCategories(CategoryRepositoryImpl(database)),
            getMangaByUrlAndSourceId = GetMangaByUrlAndSourceId(works),
            getChaptersByMangaId = getChapters,
            updateManga = mockk(relaxed = true),
            getTracks = mockk<GetTracks> { coEvery { await(any()) } returns emptyList() },
            insertTrack = mockk(relaxed = true),
            novelStructureRepository = structure,
            fetchInterval = FetchInterval(getChapters),
        )
    }

    override fun close() = driver.close()

    companion object {
        suspend fun create(): SourceMetadataSqlFixture {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            try {
                Database.Schema.create(driver).await()
                driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                return SourceMetadataSqlFixture(
                    driver,
                    Database(
                        driver,
                        Chapters.Adapter(MemoColumnAdapter, ChapterThumbnailColumnAdapter),
                        History.Adapter(DateColumnAdapter),
                        Mangas.Adapter(
                            genreAdapter = StringListColumnAdapter,
                            update_strategyAdapter = UpdateStrategyColumnAdapter,
                            alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                            memoAdapter = MemoColumnAdapter,
                        ),
                    ),
                )
            } catch (error: Throwable) {
                driver.close()
                throw error
            }
        }
    }
}
