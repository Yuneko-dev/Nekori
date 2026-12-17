package eu.kanade.tachiyomi.data.sync

import android.app.Application
import android.content.Context
import android.net.Uri
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.CategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSection
import eu.kanade.tachiyomi.data.backup.models.BackupNovelStructure
import eu.kanade.tachiyomi.data.backup.models.BackupReadingSession
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.sync.service.SyncData
import eu.kanade.tachiyomi.data.sync.service.WebDavSyncService
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.util.system.notificationBuilder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.Chapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaMapper
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.source.StubSourceRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import java.nio.file.Path
import kotlin.time.Instant
import tachiyomi.domain.manga.model.Manga as DomainManga

class SyncManagerMergeAndProtoTest {

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `BackupManga and BackupChapter preserve cloud sync and fork proto fields across round-trip`() {
        val manga = BackupManga(
            source = 72L,
            url = "//novel/1",
            title = "Synced Novel",
            dateAdded = 1_700_000_000_000L,
            favorite = true,
            lastModifiedAt = 1_700_000_100L,
            favoriteModifiedAt = 1_700_000_050L,
            version = 17L,
            nextUpdate = 1_700_086_400_000L,
            isNovel = true,
            alternativeTitles = listOf("Alt 1", "Alt 2"),
            novelStructure = BackupNovelStructure(
                layout = 2,
                totalPages = 3,
                sections = listOf(BackupNovelSection("1", 1, "/p1", null, listOf("//novel/1/c1"))),
            ),
            chapters = listOf(
                BackupChapter(
                    url = "//novel/1/c1",
                    name = "Chapter 1",
                    read = true,
                    bookmark = true,
                    lastPageRead = 42L,
                    dateFetch = 1_700_000_001_000L,
                    dateUpload = 1_700_000_000_500L,
                    lastModifiedAt = 1_700_000_200L,
                    version = 9L,
                    thumbnailUrl = "https://example.org/c1.webp",
                    thumbnailAspectRatio = 1.75,
                    readingSessions = listOf(BackupReadingSession(1_000L, 2_000L, 1_000L)),
                ),
            ),
        )

        val decoded = ProtoBuf.decodeFromByteArray(
            Backup.serializer(),
            ProtoBuf.encodeToByteArray(Backup.serializer(), Backup(backupManga = listOf(manga))),
        ).backupManga.single()

        assertEquals(1_700_000_100L, decoded.lastModifiedAt)
        assertEquals(1_700_000_050L, decoded.favoriteModifiedAt)
        assertEquals(17L, decoded.version)
        assertEquals(1_700_086_400_000L, decoded.nextUpdate)
        assertTrue(decoded.isNovel)
        assertEquals(listOf("Alt 1", "Alt 2"), decoded.alternativeTitles)
        assertEquals(2, decoded.novelStructure?.layout)

        val domainManga = decoded.getMangaImpl()
        assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_000L), domainManga.favoriteAt)
        assertEquals(1_700_000_050L, domainManga.favoriteModifiedAt)
        assertEquals(1_700_000_100L, domainManga.lastModifiedAt)
        assertEquals(17L, domainManga.version)
        assertEquals(Instant.fromEpochMilliseconds(1_700_086_400_000L), domainManga.nextUpdate)

        // When dateAdded == 0L and favorite == true, favoriteAt falls back to favoriteModifiedAt (epoch seconds), then UNKNOWN_FAVORITE_AT
        val fallbackFromFavMod = BackupManga(
            source = 72L,
            url = "//novel/2",
            dateAdded = 0L,
            favorite = true,
            favoriteModifiedAt = 1_700_000_050L,
        ).getMangaImpl()
        assertEquals(Instant.fromEpochSeconds(1_700_000_050L), fallbackFromFavMod.favoriteAt)

        val fallbackUnknown = BackupManga(
            source = 72L,
            url = "//novel/3",
            dateAdded = 0L,
            favorite = true,
            favoriteModifiedAt = null,
        ).getMangaImpl()
        assertEquals(DomainManga.UNKNOWN_FAVORITE_AT, fallbackUnknown.favoriteAt)

        val decodedChapter = decoded.chapters.single()
        assertEquals(1_700_000_200L, decodedChapter.lastModifiedAt)
        assertEquals(9L, decodedChapter.version)
        assertEquals("https://example.org/c1.webp", decodedChapter.thumbnailUrl)
        assertEquals(1.75, decodedChapter.thumbnailAspectRatio)
        assertEquals(1, decodedChapter.readingSessions.size)

        val domainChapter = decodedChapter.toChapterImpl()
        assertEquals(1_700_000_200L, domainChapter.lastModifiedAt)
        assertEquals(9L, domainChapter.version)
        assertEquals(ChapterThumbnail("https://example.org/c1.webp", 1.75), domainChapter.thumbnail)

        // BackupChapter clamps out-of-range lastPageRead into [0, Int.MAX_VALUE]
        assertEquals(0, BackupChapter(url = "/neg", name = "Neg", lastPageRead = -5L).toChapterImpl().lastPageRead)
        assertEquals(
            Int.MAX_VALUE,
            BackupChapter(url = "/big", name = "Big", lastPageRead = Long.MAX_VALUE).toChapterImpl().lastPageRead,
        )
    }

    @Test
    fun `SyncManager merges remote favorites and unfavorites using favoriteAt, favoriteModifiedAt, and version`(
        @TempDir tempDir: Path,
    ) = runTest {
        Fixture.create(tempDir).use { fixture ->
            // Seed:
            // id=1: local favorite novel with leftover is_syncing=1 and favorite_modified_at stamped
            // id=2: local favorite novel that remote will unfavorite (version=5)
            // id=3: local favorite novel that remote has newer version for (local v=1, remote v=4)
            // id=4: incognito source novel excluded from sync
            fixture.seedNovel(
                id = 1L,
                source = 72L,
                url = "/keep-fav",
                title = "Keep",
                favoriteAt = 10_000L,
                favMod = 1_700_000_010L,
                version = 3L,
                isSyncing = 1L,
            )
            fixture.seedNovel(
                id = 2L,
                source = 72L,
                url = "/unfav-remote",
                title = "Unfav",
                favoriteAt = 20_000L,
                favMod = 1_700_000_020L,
                version = 2L,
            )
            fixture.seedNovel(
                id = 3L,
                source = 72L,
                url = "/update-remote",
                title = "Update",
                favoriteAt = 30_000L,
                favMod = 1_700_000_030L,
                version = 1L,
            )
            fixture.seedNovel(
                id = 4L,
                source = 99L,
                url = "/incognito",
                title = "Secret",
                favoriteAt = 40_000L,
                favMod = 1_700_000_040L,
                version = 1L,
            )

            val capturedLocalSyncData = slot<SyncData>()
            val capturedRestoreBackup = slot<Uri>()
            val capturedRestoreOptions = slot<RestoreOptions>()
            val remoteBackup = Backup(
                backupManga = listOf(
                    BackupManga(
                        source = 72L,
                        url = "/keep-fav",
                        title = "Keep",
                        favorite = true,
                        dateAdded = 10_000L,
                        favoriteModifiedAt = 1_700_000_010L,
                        version = 3L,
                        isNovel = true,
                    ),
                    BackupManga(
                        source = 72L,
                        url = "/unfav-remote",
                        title = "Unfav",
                        favorite = false,
                        favoriteModifiedAt = 1_700_000_500L,
                        version = 5L,
                        isNovel = true,
                    ),
                    BackupManga(
                        source = 72L,
                        url = "/update-remote",
                        title = "Update",
                        favorite = true,
                        dateAdded = 30_000L,
                        favoriteModifiedAt = 1_700_000_030L,
                        version = 4L,
                        isNovel = true,
                    ),
                ),
            )

            mockkConstructor(WebDavSyncService::class)
            coEvery { anyConstructed<WebDavSyncService>().doSync(capture(capturedLocalSyncData)) } returns remoteBackup

            mockkStatic(Uri::class)
            every { Uri.fromFile(any()) } returns mockk<Uri>()

            mockkObject(BackupRestoreJob.Companion)
            every {
                BackupRestoreJob.start(
                    context = any(),
                    uri = capture(capturedRestoreBackup),
                    options = capture(capturedRestoreOptions),
                    sync = true,
                )
            } just runs

            fixture.syncManager.syncData()

            // Incognito source (99L) must be excluded from outbound sync backup, while favMod entries are included
            val outboundUrls = capturedLocalSyncData.captured.backup!!.backupManga.map { it.url }.toSet()
            assertEquals(setOf("/keep-fav", "/unfav-remote", "/update-remote"), outboundUrls)
            assertEquals(
                1_700_000_010L,
                capturedLocalSyncData.captured.backup!!.backupManga.first {
                    it.url ==
                        "/keep-fav"
                }.favoriteModifiedAt,
            )

            // is_syncing reset to 0 after updateNonFavorites too
            val allMangas = fixture.database.mangaQueries.getAllManga(MangaMapper::mapManga).awaitAsList()
            val unfavorited = allMangas.first { it.url == "/unfav-remote" }
            assertNull(unfavorited.favoriteAt)
            assertFalse(unfavorited.favorite)
            val syncingCount = fixture.countSyncingManga()
            assertEquals(0L, syncingCount)

            // Only the higher-version remote favorite (/update-remote, v=4 > local v=1) is queued for restore;
            // equal-version /keep-fav (v=3 == local v=3) is skipped
            verify(exactly = 1) {
                BackupRestoreJob.start(any(), any(), any(), sync = true)
            }
            val queuedBytes = fixture.cacheDir.resolve("tachiyomi_sync_data.proto.gz").readBytes()
            val queuedBackup = ProtoBuf.decodeFromByteArray(Backup.serializer(), queuedBytes)
            assertEquals(listOf("/update-remote"), queuedBackup.backupManga.map { it.url })
            assertEquals(4L, queuedBackup.backupManga.single().version)
        }
    }

    private class Fixture private constructor(
        private val driver: JdbcSqliteDriver,
        val database: Database,
        val cacheDir: java.io.File,
        val syncManager: SyncManager,
    ) : AutoCloseable {
        suspend fun seedNovel(
            id: Long,
            source: Long,
            url: String,
            title: String,
            favoriteAt: Long?,
            favMod: Long?,
            version: Long,
            isSyncing: Long = 0L,
        ) {
            driver.execute(
                identifier = null,
                sql = """
                    INSERT INTO manga(
                        id, source_id, remote_url, remote_title, remote_status, remote_update_strategy,
                        remote_memo, user_favorite_at, user_notes, user_reader_flags, user_chapter_flags,
                        state_chapter_fetch_interval, state_cover_last_modified, state_initialized,
                        state_is_novel, favorite_modified_at, version, is_syncing
                    ) VALUES (?, ?, ?, ?, 0, 0, X'7b7d', ?, '', 0, 0, 0, 0, 1, 1, ?, ?, ?)
                """.trimIndent(),
                parameters = 8,
                binders = {
                    bindLong(0, id)
                    bindLong(1, source)
                    bindString(2, url)
                    bindString(3, title)
                    bindLong(4, favoriteAt)
                    bindLong(5, favMod)
                    bindLong(6, version)
                    bindLong(7, isSyncing)
                },
            ).await()
        }

        suspend fun countSyncingManga(): Long {
            var count = 0L
            driver.executeQuery(
                identifier = null,
                sql = "SELECT COUNT(*) FROM manga WHERE is_syncing != 0",
                mapper = { cursor ->
                    if (cursor.next().value) {
                        count = cursor.getLong(0) ?: 0L
                    }
                    app.cash.sqldelight.db.QueryResult.Value(Unit)
                },
                parameters = 0,
            ).await()
            return count
        }

        override fun close() = driver.close()

        companion object {
            suspend fun create(
                tempDir: Path,
            ): Fixture {
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                Database.Schema.create(driver).await()
                driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                val database = Database(
                    driver,
                    historyAdapter = History.Adapter(read_atAdapter = InstantColumnAdapter),
                    mangaAdapter = Manga.Adapter(
                        remote_genreAdapter = StringListColumnAdapter,
                        remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                        remote_memoAdapter = MemoColumnAdapter,
                        remote_alternative_titlesAdapter = AlternativeTitlesColumnAdapter,
                        user_favorite_atAdapter = InstantColumnAdapter,
                        state_chapter_last_updateAdapter = InstantColumnAdapter,
                        state_chapter_next_updateAdapter = InstantColumnAdapter,
                        state_cover_last_modifiedAdapter = InstantColumnAdapter,
                    ),
                    chapterAdapter = Chapter.Adapter(
                        remote_date_uploadAdapter = InstantColumnAdapter,
                        remote_memoAdapter = MemoColumnAdapter,
                        user_last_page_readAdapter = IntColumnAdapter,
                        state_date_fetchAdapter = InstantColumnAdapter,
                        remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
                    ),
                    manga_trackAdapter = Manga_track.Adapter(
                        start_dateAdapter = InstantColumnAdapter,
                        finish_dateAdapter = InstantColumnAdapter,
                    ),
                )

                val prefStore = InMemoryPreferenceStore()
                val syncPrefs = SyncPreferences(prefStore).apply {
                    syncService().set(SyncManager.SyncService.WEB_DAV.value)
                    lastSyncTimestamp().set(1_000L)
                    setSyncSettings(
                        SyncSettings(
                            libraryEntries = true,
                            categories = true,
                            chapters = true,
                            tracking = false,
                            history = false,
                            appSettings = false,
                            extensionRepositories = false,
                            sourceSettings = false,
                            privateSettings = false,
                            readEntries = true,
                        ),
                    )
                }
                val cacheDir = tempDir.toFile()
                val context = mockk<Application>(relaxed = true) {
                    every { this@mockk.cacheDir } returns cacheDir
                    every { applicationContext } returns this@mockk
                }
                val mangaRepo = MangaRepositoryImpl(database)
                val chapterRepo = ChapterRepositoryImpl(database)
                val categoryRepo = CategoryRepositoryImpl(database)
                val trackRepo = TrackRepositoryImpl(database)
                val getCategories = GetCategories(categoryRepo)
                val getChaptersByMangaId = GetChaptersByMangaId(chapterRepo)
                val fetchInterval = FetchInterval(getChaptersByMangaId)
                val getLibraryManga = GetLibraryManga(mangaRepo, LibraryPreferences(prefStore))
                val incognito = mockk<GetIncognitoState> {
                    coEvery { await(any<Long>()) } answers { firstArg<Long>() == 99L }
                }

                mockkStatic("eu.kanade.tachiyomi.util.system.NotificationExtensionsKt")
                every { any<Context>().notificationBuilder(any(), any()) } returns mockk(relaxed = true)
                mockkConstructor(SyncNotifier::class)
                every { anyConstructed<SyncNotifier>().showSyncSuccess(any()) } just runs
                every { anyConstructed<SyncNotifier>().showSyncError(any()) } just runs

                val securityPreferences = mockk<SecurityPreferences>(relaxed = true) {
                    every { hideNotificationContent } returns prefStore.getBoolean("hide_notif", false)
                }
                val mangaRestorer = MangaRestorer(
                    database = database,
                    getCategories = getCategories,
                    getMangaByUrlAndSourceId = GetMangaByUrlAndSourceId(mangaRepo),
                    getChaptersByMangaId = getChaptersByMangaId,
                    updateManga = UpdateManga(mangaRepo, fetchInterval, getLibraryManga),
                    getTracks = GetTracks(trackRepo),
                    insertTrack = InsertTrack(trackRepo),
                    novelStructureRepository = mockk(relaxed = true),
                    fetchInterval = fetchInterval,
                )
                val backupCreatorFactory = object : BackupCreator.Factory {
                    override fun create(isAutoBackup: Boolean): BackupCreator = BackupCreator(
                        context = context,
                        isAutoBackup = isAutoBackup,
                        parser = ProtoBuf,
                        backupPreferences = mockk(relaxed = true),
                        mangaRepository = mangaRepo,
                        sourceManager = mockk(relaxed = true),
                        backupFileValidator = mockk(relaxed = true),
                        categoriesBackupCreator = CategoriesBackupCreator(categoryRepo.let { GetCategories(it) }),
                        mangaBackupCreator = MangaBackupCreator(
                            database = database,
                            getCategories = getCategories,
                            getHistory = GetHistory(HistoryRepositoryImpl(database)),
                            novelStructureRepository = mockk(relaxed = true),
                        ),
                        preferenceBackupCreator = PreferenceBackupCreator(mockk(relaxed = true), prefStore),
                        jsPluginRepositoriesBackupCreator = mockk(relaxed = true),
                        sourcesBackupCreator = mockk(relaxed = true),
                    )
                }

                val syncManager = SyncManager(
                    context = context,
                    database = database,
                    syncPreferences = syncPrefs,
                    json = Json,
                    getCategories = getCategories,
                    getChaptersByMangaId = getChaptersByMangaId,
                    notifier = SyncNotifier(context, securityPreferences),
                    mangaRestorer = mangaRestorer,
                    backupCreatorFactory = backupCreatorFactory,
                    incognito = incognito,
                    googleDriveService = mockk(relaxed = true),
                    protoBuf = ProtoBuf,
                    mangaRepository = mangaRepo,
                )
                return Fixture(driver, database, cacheDir, syncManager)
            }
        }
    }
}
