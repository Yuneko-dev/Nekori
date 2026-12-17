package eu.kanade.tachiyomi.source

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.RateLimitCandidate
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalNovelSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class AndroidSourceManager(
    private val sourceRepository: StubSourceRepository,
    private val downloadManagerLazy: Lazy<DownloadManager>,
    private val jsPluginManager: JsPluginManager,
    private val networkHelper: NetworkHelper,
    private val localNovelSource: LocalNovelSource,
) : SourceManager {

    private val _isInitialized = MutableStateFlow(false)
    override val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _isUiReady = MutableStateFlow(false)
    override val isUiReady: StateFlow<Boolean> = _isUiReady.asStateFlow()

    private val loggedFirstUiReady = AtomicBoolean(false)

    private val downloadManager: DownloadManager get() = downloadManagerLazy.value

    private val scope = CoroutineScope(Job() + Dispatchers.IO)

    private val sourcesMapFlow = MutableStateFlow(ConcurrentHashMap<Long, Source>())

    private val stubSourcesMap = ConcurrentHashMap<Long, StubSource>()

    override val sources: Flow<List<Source>> = sourcesMapFlow.map { it.values.toList() }

    init {
        scope.launch {
            jsPluginManager.registration.filterNotNull()
                .collectLatest { (jsSources, complete) ->
                    if (!complete) _isInitialized.value = false
                    val mutableMap = ConcurrentHashMap<Long, Source>(
                        mapOf(
                            LocalNovelSource.ID to localNovelSource,
                        ),
                    )

                    jsSources.forEach { jsSource ->
                        mutableMap[jsSource.id] = jsSource
                        registerStubSource(StubSource.from(jsSource))
                    }

                    sourcesMapFlow.value = mutableMap
                    // Keeps PerHostDynamicRateLimitInterceptor's per-host state bounded by "hosts
                    // with a currently installed source" instead of growing for the app's whole
                    // process lifetime.
                    networkHelper.rateLimitInterceptor.pruneToHosts(
                        mutableMap.values.mapNotNullTo(mutableSetOf()) { it.rateLimitHost() },
                    )
                    _isInitialized.value = complete
                    _isUiReady.value = true
                    if (loggedFirstUiReady.compareAndSet(false, true)) {
                        logcat(LogPriority.INFO) {
                            "[Startup] SourceManager.uiReady: sinceAppStart=${App.elapsedSinceAppStartMs()}ms " +
                                "(sources=${mutableMap.size}, complete=$complete)"
                        }
                    }
                }
        }

        scope.launch {
            sourceRepository.subscribeAll()
                .collectLatest { sources ->
                    stubSourcesMap.clear()
                    sources.forEach {
                        stubSourcesMap[it.id] = it
                    }
                }
        }
    }

    override fun get(sourceKey: Long): Source? {
        return sourcesMapFlow.value[sourceKey]
    }

    override fun getOrStub(sourceKey: Long): Source {
        return sourcesMapFlow.value[sourceKey] ?: stubSourcesMap.getOrPut(sourceKey) {
            runBlocking { createStubSource(sourceKey) }
        }
    }

    override fun getAll() = sourcesMapFlow.value.values.toList()

    override fun getRateLimitCandidates(): List<RateLimitCandidate> {
        return sourcesMapFlow.value.values.mapNotNull { source ->
            val baseUrl = source.rateLimitBaseUrl() ?: return@mapNotNull null
            RateLimitCandidate(
                sourceId = source.id,
                baseUrl = baseUrl,
            )
        }
    }

    override fun getStubSources(): List<StubSource> {
        val installedIds = sourcesMapFlow.value.keys
        return stubSourcesMap.values.filterNot { it.id in installedIds }
    }

    private fun registerStubSource(source: StubSource) {
        scope.launch {
            val dbSource = sourceRepository.getStubSource(source.id)
            if (dbSource == source) return@launch
            sourceRepository.upsertStubSource(
                source.id,
                source.lang,
                source.name,
                source.isNovelSource,
                source.isJsSource,
            )
            if (dbSource != null) {
                downloadManager.renameSource(dbSource, source)
            }
        }
    }

    private suspend fun createStubSource(id: Long): StubSource {
        sourceRepository.getStubSource(id)?.let {
            return it
        }
        return StubSource(id = id, lang = "", name = "")
    }
}
