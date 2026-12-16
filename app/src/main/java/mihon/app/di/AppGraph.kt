package mihon.app.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Provides
import dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.ViewModelGraph
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.updater.AppUpdateChecker
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.delegate.SecureActivityDelegateImpl
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.setting.track.BaseOAuthLoginActivity
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.CrashLogUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.core.metro.IsDebugBuild
import mihon.domain.database.repository.DatabaseRepository
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.ResetCategoryFlags
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.ResetViewerFlags
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StoragePreferences

@DependencyGraph(
    scope = AppScope::class,
    bindingContainers = [AppBindings::class],
)
interface AppGraph : ViewModelGraph, TsundokuGraph {
    fun inject(app: App)
    fun inject(mainActivity: MainActivity)
    fun inject(readerActivity: ReaderActivity)
    fun inject(webViewActivity: WebViewActivity)
    fun inject(baseOAuthLoginActivity: BaseOAuthLoginActivity)
    fun inject(notificationReceiver: NotificationReceiver)
    fun inject(secureActivityDelegate: SecureActivityDelegateImpl)

    val viewModelFactory: MetroViewModelFactory

    val addTracks: AddTracks
    val appUpdateChecker: AppUpdateChecker
    val backupPreferences: BackupPreferences
    val basePreferences: BasePreferences
    val chapterCache: ChapterCache
    val context: Context
    val coverCache: CoverCache
    val crashLogUtil: CrashLogUtil
    val databaseRepository: DatabaseRepository
    val downloadCache: DownloadCache
    val downloadManager: DownloadManager
    val getCategories: GetCategories
    val getFavorites: GetFavorites
    val json: Json
    val libraryPreferences: LibraryPreferences
    val networkHelper: NetworkHelper
    val networkPreferences: NetworkPreferences
    val preferenceStore: PreferenceStore
    val privacyPreferences: PrivacyPreferences
    val protoBuf: ProtoBuf
    val readerPreferences: ReaderPreferences
    val resetCategoryFlags: ResetCategoryFlags
    val resetViewerFlags: ResetViewerFlags
    val securityPreferences: SecurityPreferences
    val sourceManager: SourceManager
    val sourcePreferences: SourcePreferences
    val storagePreferences: StoragePreferences
    val trackerManager: TrackerManager
    val trackPreferences: TrackPreferences
    val uiPreferences: UiPreferences
    val xml: XML

    @DependencyGraph.Factory
    interface Factory {
        fun create(
            @Provides context: Context,
            @Provides @IsDebugBuild isDebugBuild: Boolean,
        ): AppGraph
    }
}
