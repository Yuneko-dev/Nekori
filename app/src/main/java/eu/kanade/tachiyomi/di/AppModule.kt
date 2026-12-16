package eu.kanade.tachiyomi.di

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.core.content.getSystemService
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConcurrencyModel.MultipleReadersSingleWriter
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import com.eygraber.sqldelight.androidx.driver.FileProvider
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.LibraryUpdateStatus
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.cache.LibrarySettingsCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.translation.AiSettingsStore
import eu.kanade.tachiyomi.data.translation.ChapterSummaryService
import eu.kanade.tachiyomi.data.translation.LlmGenerator
import eu.kanade.tachiyomi.data.translation.TranslationEngineManager
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.discord.DiscordAuth
import eu.kanade.tachiyomi.discord.DiscordRpcManager
import eu.kanade.tachiyomi.discord.DiscordSecureStore
import eu.kanade.tachiyomi.discord.SensitiveContentPolicy
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.RequestRateLimitPolicy
import eu.kanade.tachiyomi.source.AndroidSourceManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.data.database.DatabaseRepositoryImpl
import mihon.domain.database.repository.DatabaseRepository
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.storage.AndroidStorageFolderProvider
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.AlternativeTitlesColumnAdapter
import tachiyomi.data.Chapter
import tachiyomi.data.ChapterThumbnailColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DatabaseMaintenance
import tachiyomi.data.History
import tachiyomi.data.InstantColumnAdapter
import tachiyomi.data.IntColumnAdapter
import tachiyomi.data.Manga
import tachiyomi.data.Manga_track
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.domain.download.service.RateLimitResolver
import tachiyomi.domain.download.service.SourceRateLimitPolicy
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.image.LocalNovelCoverManager
import tachiyomi.source.local.io.LocalNovelSourceFileSystem
import tsundoku.telemetry.TelemetryConfig
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get
import java.lang.ref.WeakReference

private val lock = Any()

class AppModule(val app: Application) : InjektModule {

    private var sqlDriverRef: WeakReference<SqlDriver>? = null

    override fun InjektRegistrar.registerInjectables() {
        addSingleton(app)
        addSingleton<Context>(app)

        addSingletonFactory {
            DatabaseRepositoryImpl(lazy { get<SqlDriver>() })
        }
        addSingletonFactory<DatabaseRepository> {
            get<DatabaseRepositoryImpl>()
        }

        addSingletonFactory<SqlDriver> {
            // Resolve before entering synchronized(lock) so onConfigure/onOpen never recurse into Injekt
            val databaseRepository = get<DatabaseRepositoryImpl>()
            synchronized(lock) {
                sqlDriverRef?.get()?.let { return@synchronized it }

                val isLowRam = app.getSystemService<ActivityManager>()?.isLowRamDevice == true
                AndroidxSqliteDriver(
                    connectionFactory = object : AndroidxSqliteConnectionFactory {
                        override val driver: SQLiteDriver = BundledSQLiteDriver()

                        override fun createConnection(name: String): SQLiteConnection {
                            return driver.open(name).apply {
                                execSQL("PRAGMA busy_timeout = 3000")
                            }
                        }
                    },
                    databaseType = AndroidxSqliteDatabaseType.FileProvider(app, "tachiyomi.db"),
                    schema = Database.Schema,
                    configuration = AndroidxSqliteConfiguration(
                        isForeignKeyConstraintsEnabled = true,
                        concurrencyModel = MultipleReadersSingleWriter(isWal = true, walCount = if (isLowRam) 1 else 4),
                    ),
                    onConfigure = {
                        val version = executePragmaQuery(
                            "user_version",
                            { QueryResult.Value(it.apply { next() }.getLong(0)) },
                        )
                        databaseRepository.isMigrating.value = version in 1..<Database.Schema.version
                    },
                    onOpen = {
                        databaseRepository.isMigrating.value = false
                    },
                )
                    .also { sqlDriverRef = WeakReference(it) }
            }
        }
        addSingletonFactory {
            Database(
                driver = get(),
                historyAdapter = History.Adapter(
                    read_atAdapter = InstantColumnAdapter,
                ),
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
        }
        addSingletonFactory { DatabaseMaintenance(get()) }

        addSingletonFactory {
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
        }
        addSingletonFactory<XML> {
            XML.v1 {
                policy {
                    ignoreUnknownChildren()
                    autoPolymorphic = true
                }
                xmlDeclMode = XmlDeclMode.Charset
                xmlVersion = XmlVersion.XML10
                setIndent(2)
            }
        }
        addSingletonFactory<ProtoBuf> {
            ProtoBuf
        }

        addSingletonFactory<CoroutineScope> {
            // Work here outlives the screen that started it, so a failure would crash the app on whatever screen is
            // open by then. Debug builds still crash so the bug gets noticed.
            val handler = CoroutineExceptionHandler { _, throwable ->
                if (BuildConfig.DEBUG) {
                    val thread = Thread.currentThread()
                    thread.uncaughtExceptionHandler?.uncaughtException(thread, throwable)
                } else {
                    logcat(LogPriority.ERROR, throwable) { "Uncaught exception in the app scope" }
                    TelemetryConfig.recordException(throwable)
                }
            }
            CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        }

        addSingletonFactory { ChapterCache(app, get()) }
        addSingletonFactory { CoverCache(app, get()) }
        addSingletonFactory { LibrarySettingsCache(app) }
        addSingletonFactory { BackupRestoreStatus() }
        addSingletonFactory { LibraryUpdateStatus() }

        addSingletonFactory { NetworkHelper(app, get(), get()) }
        addSingletonFactory {
            val networkHelper = get<NetworkHelper>()
            JsRuntime(app, networkHelper.jsPluginClient, networkHelper::defaultUserAgentProvider)
        }

        addSingletonFactory<SourceManager> { AndroidSourceManager(get()) }

        addSingletonFactory { RateLimitResolver(get()) }
        addSingletonFactory<RequestRateLimitPolicy> { SourceRateLimitPolicy(get(), get()) }

        addSingletonFactory { DownloadProvider(app) }
        addSingletonFactory { DownloadManager(app) }
        addSingletonFactory { DownloadCache(app) }

        addSingletonFactory { eu.kanade.tachiyomi.data.sync.service.GoogleDriveService(app) }

        addSingletonFactory { TrackerManager() }
        addSingletonFactory { DelayedTrackingStore(app) }

        addSingletonFactory { ImageSaver(app) }

        // Translation services
        addSingletonFactory { AiSettingsStore(get(), get()) }
        addSingletonFactory { LlmGenerator(get(), get()) }
        addSingletonFactory { ChapterSummaryService(get(), get(), get()) }
        addSingletonFactory { TranslationEngineManager(get(), get()) }
        addSingletonFactory { TranslationService(app) }

        // JS Plugin management (LNReader-style plugins)
        addSingletonFactory { JsPluginManager(app) }
        addSingletonFactory { eu.kanade.tachiyomi.jsplugin.PluginWorkflowSessions(get()) }

        addSingletonFactory { DiscordSecureStore(app) }
        addSingletonFactory {
            DiscordAuth(
                context = app,
                client = get<NetworkHelper>().client,
                json = get(),
                scope = get(),
                store = get(),
            )
        }
        addSingletonFactory { SensitiveContentPolicy(get(), get(), get()) }
        addSingletonFactory {
            DiscordRpcManager(
                context = app,
                client = get<NetworkHelper>().client,
                json = get(),
                scope = get(),
                auth = get(),
                preferences = get(),
                basePreferences = get(),
                sensitiveContentPolicy = get(),
            )
        }

        addSingletonFactory { AndroidStorageFolderProvider(app) }
        addSingletonFactory { LocalNovelSourceFileSystem(get()) }
        addSingletonFactory { LocalNovelCoverManager(app, get()) }
        addSingletonFactory { StorageManager(app, get()) }

        // Font management
        addSingletonFactory { eu.kanade.tachiyomi.data.font.FontManager(app, get(), get()) }
    }
}
