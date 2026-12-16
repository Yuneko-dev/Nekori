package mihon.app.di

import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.chapter.interactor.SetReadStatus
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.download.interactor.DeleteDownload
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.ImportEpub
import eu.kanade.domain.manga.interactor.MassImport
import eu.kanade.domain.manga.interactor.SetExcludedScanlators
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.interactor.DeleteSourcePinGroup
import eu.kanade.domain.source.interactor.GetEnabledNovelSources
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.GetLanguagesWithSources
import eu.kanade.domain.source.interactor.GetNovelSourcesWithFavoriteCount
import eu.kanade.domain.source.interactor.GetSourcePinGroups
import eu.kanade.domain.source.interactor.GetSourcesWithFavoriteCount
import eu.kanade.domain.source.interactor.ManageFilterPresets
import eu.kanade.domain.source.interactor.SetMigrateSorting
import eu.kanade.domain.source.interactor.SetSourcePinGroups
import eu.kanade.domain.source.interactor.ToggleLanguage
import eu.kanade.domain.source.interactor.ToggleSource
import eu.kanade.domain.source.interactor.ToggleSourcePin
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.LibraryUpdateStatus
import eu.kanade.tachiyomi.data.background.ReaderBackgroundManager
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.LNReaderBackupImporter
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.cache.LibrarySettingsCache
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.font.FontManager
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.storage.QuotesPortableMigrator
import eu.kanade.tachiyomi.data.storage.TranslationsPortableMigrator
import eu.kanade.tachiyomi.data.sync.SyncManager
import eu.kanade.tachiyomi.data.sync.SyncNotifier
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveService
import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.data.translation.ChapterSummaryService
import eu.kanade.tachiyomi.data.translation.LlmGenerator
import eu.kanade.tachiyomi.data.translation.TranslationEngineManager
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.discord.DiscordAuth
import eu.kanade.tachiyomi.discord.DiscordPreferences
import eu.kanade.tachiyomi.discord.DiscordRpcManager
import eu.kanade.tachiyomi.discord.SensitiveContentPolicy
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.interceptor.RequestRateLimitPolicy
import eu.kanade.tachiyomi.ui.reader.quote.QuoteManager
import eu.kanade.tachiyomi.util.chapter.ChapterImageEmbedder
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.domain.source.interactor.UpdateMangaFromRemote
import tachiyomi.data.Database
import tachiyomi.data.DatabaseMaintenance
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.SetDisplayMode
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.interactor.SetSortModeForCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.GetBookmarkedChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.RemoveChapters
import tachiyomi.domain.chapter.interactor.SearchChapterNames
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.download.service.RateLimitResolver
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.GetReadingSessions
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.history.repository.ReadingSessionRepository
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.FindDuplicateNovels
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.interactor.SearchMangaMetadata
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.track.interactor.DeleteTrack
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.domain.updates.interactor.ClearUpdatesCache
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.service.UpdatesPreferences
import tachiyomi.source.local.image.LocalNovelCoverManager
import tachiyomi.source.local.io.LocalNovelSourceFileSystem

// Split out to keep AppGraph concise while exposing Nekori services to workers and Compose callers.
interface TsundokuGraph {
    val aiSettingsStore: AiSettingsStore
    val backupCreatorFactory: BackupCreator.Factory
    val backupFileValidator: BackupFileValidator
    val backupNotifier: BackupNotifier
    val backupRestorerFactory: BackupRestorer.Factory
    val backupRestoreStatus: BackupRestoreStatus
    val chapterImageEmbedder: ChapterImageEmbedder
    val chapterRepository: ChapterRepository
    val chapterSummaryService: ChapterSummaryService
    val categoryRepository: CategoryRepository
    val clearUpdatesCache: ClearUpdatesCache
    val createCategoryWithName: CreateCategoryWithName
    val database: Database
    val databaseMaintenance: DatabaseMaintenance
    val delayedTrackingStore: DelayedTrackingStore
    val deleteCategory: DeleteCategory
    val deleteDownload: DeleteDownload
    val deleteSourcePinGroup: DeleteSourcePinGroup
    val deleteTrack: DeleteTrack
    val discordAuth: DiscordAuth
    val discordPreferences: DiscordPreferences
    val discordRpcManager: DiscordRpcManager
    val downloadProvider: DownloadProvider
    val fetchInterval: FetchInterval
    val filterChaptersForDownload: FilterChaptersForDownload
    val findDuplicateNovels: FindDuplicateNovels
    val fontManager: FontManager
    val getAvailableScanlators: GetAvailableScanlators
    val getBookmarkedChaptersByMangaId: GetBookmarkedChaptersByMangaId
    val getChapter: GetChapter
    val getChaptersByMangaId: GetChaptersByMangaId
    val getDuplicateLibraryManga: GetDuplicateLibraryManga
    val getEnabledNovelSources: GetEnabledNovelSources
    val getEnabledSources: GetEnabledSources
    val getExcludedScanlators: GetExcludedScanlators
    val getHistory: GetHistory
    val getIncognitoState: GetIncognitoState
    val getLanguagesWithSources: GetLanguagesWithSources
    val getLibraryManga: GetLibraryManga
    val getManga: GetManga
    val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId
    val getMangaWithChapters: GetMangaWithChapters
    val getNextChapters: GetNextChapters
    val getNovelSourcesWithFavoriteCount: GetNovelSourcesWithFavoriteCount
    val getReadingSessions: GetReadingSessions
    val getSourcePinGroups: GetSourcePinGroups
    val getSourcesWithFavoriteCount: GetSourcesWithFavoriteCount
    val getTracks: GetTracks
    val getTracksPerManga: GetTracksPerManga
    val getUpdates: GetUpdates
    val googleDriveService: GoogleDriveService
    val historyRepository: HistoryRepository
    val imageSaver: eu.kanade.tachiyomi.data.saver.ImageSaver
    val importEpub: ImportEpub
    val insertTrack: InsertTrack
    val jsPluginManager: JsPluginManager
    val jsRuntime: JsRuntime
    val librarySettingsCache: LibrarySettingsCache
    val libraryUpdateNotifier: LibraryUpdateNotifier
    val libraryUpdateStatus: LibraryUpdateStatus
    val llmGenerator: LlmGenerator
    val lnReaderBackupImporterFactory: LNReaderBackupImporter.Factory
    val localNovelCoverManager: LocalNovelCoverManager
    val localNovelSourceFileSystem: LocalNovelSourceFileSystem
    val manageFilterPresets: ManageFilterPresets
    val mangaRepository: MangaRepository
    val mangaRestorer: MangaRestorer
    val massImport: MassImport
    val migrateMangaUseCase: MigrateMangaUseCase
    val networkToLocalManga: NetworkToLocalManga
    val novelDownloadPreferences: NovelDownloadPreferences
    val novelStructureRepository: NovelStructureRepository
    val pluginWorkflowSessions: PluginWorkflowSessions
    val quoteManager: QuoteManager
    val quotesPortableMigrator: QuotesPortableMigrator
    val rateLimitResolver: RateLimitResolver
    val readerBackgroundManager: ReaderBackgroundManager
    val readingSessionRepository: ReadingSessionRepository
    val removeChapters: RemoveChapters
    val removeHistory: RemoveHistory
    val requestRateLimitPolicy: RequestRateLimitPolicy
    val searchChapterNames: SearchChapterNames
    val searchMangaMetadata: SearchMangaMetadata
    val sensitiveContentPolicy: SensitiveContentPolicy
    val setDisplayMode: SetDisplayMode
    val setExcludedScanlators: SetExcludedScanlators
    val setMangaCategories: SetMangaCategories
    val setMangaChapterFlags: SetMangaChapterFlags
    val setMangaViewerFlags: SetMangaViewerFlags
    val setMigrateSorting: SetMigrateSorting
    val setReadStatus: SetReadStatus
    val setSortModeForCategory: SetSortModeForCategory
    val setSourcePinGroups: SetSourcePinGroups
    val storageManager: StorageManager
    val syncChaptersWithSource: SyncChaptersWithSource
    val syncManager: SyncManager
    val syncNotifier: SyncNotifier
    val syncPreferences: SyncPreferences
    val toggleLanguage: ToggleLanguage
    val toggleSource: ToggleSource
    val toggleSourcePin: ToggleSourcePin
    val trackChapter: TrackChapter
    val translatedChapterRepository: TranslatedChapterRepository
    val translationEngineManager: TranslationEngineManager
    val translationPreferences: TranslationPreferences
    val translationService: TranslationService
    val translationsPortableMigrator: TranslationsPortableMigrator
    val updateChapter: UpdateChapter
    val updateManga: UpdateManga
    val updateMangaFromRemote: UpdateMangaFromRemote
    val updatesPreferences: UpdatesPreferences
    val upsertHistory: UpsertHistory
}
