package eu.kanade.tachiyomi.jsruntime

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.browse.extension.details.PluginSettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.system.measureTimeMillis

@RunWith(AndroidJUnit4::class)
class JsSourceMainThreadTest {

    @Test
    fun coldFilterLookupNeverBlocksTheMainThread() {
        val source = createSource()

        var elapsedMillis = 0L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            elapsedMillis = measureTimeMillis {
                source.getFilterList()
            }
        }

        assertTrue("Main-thread filter lookup took ${elapsedMillis}ms", elapsedMillis < 1_000)
    }

    @Test
    fun coldPluginSettingsSetupNeverBlocksTheMainThread() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val source = createSource()
        var elapsedMillis = 0L

        val appGraph = InstrumentationRegistry.getInstrumentation().targetContext.appGraph
        instrumentation.runOnMainSync {
            val store = ViewModelStore()
            val factory = viewModelFactory {
                initializer { PluginSettingsViewModel(source, null, appGraph.pluginWorkflowSessions) }
            }
            try {
                elapsedMillis = measureTimeMillis {
                    ViewModelProvider.create(store, factory)[PluginSettingsViewModel::class]
                }
            } finally {
                store.clear()
            }
        }

        assertTrue("Main-thread plugin settings setup took ${elapsedMillis}ms", elapsedMillis < 1_000)
    }

    @Test
    fun runtimeGetterSiteReplacesMissingRepositoryMetadata() = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appGraph = targetContext.appGraph
        val source = JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = "getter-site.source.test",
                    name = "Getter site source test",
                    baseUrl = "",
                    lang = "English",
                    version = "1",
                    url = "https://example.com/plugin.js",
                ),
                code = """
                    exports.default = {
                      id: 'getter-site.source.test',
                      name: 'Getter site source test',
                      version: '1',
                      get site() { return 'https://selected.invalid/'; },
                      parseNovel: async path => ({
                        name: path,
                        path,
                        chapters: [],
                      }),
                      resolveUrl: (path, isNovel) =>
                        'https://selected.invalid' + (isNovel ? '/novel' : '') + path,
                    };
                """.trimIndent(),
                installedVersion = "1",
                repositoryUrl = "https://example.com/plugins.json",
            ),
            hermesRuntime = appGraph.jsRuntime,
            applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            domainForwarding = appGraph.networkHelper.domainForwarding,
            context = targetContext,
        )

        source.getMangaDetails(SManga.create().apply { url = "/book" })

        assertEquals("https://selected.invalid/", source.baseUrl)
        assertEquals("https://selected.invalid/novel/book", source.resolveUrl("/book", isNovel = true))
        val forwarding = appGraph.networkHelper.domainForwarding
        forwarding.put("https://selected.invalid", "https://forwarded.invalid", global = false)
        try {
            assertEquals("https://forwarded.invalid/novel/book", source.resolveUrl("/book", isNovel = true))
        } finally {
            forwarding.remove("https://selected.invalid")
        }
    }

    @Test
    fun parseNovelReceivesThePluginPathUnchanged() = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appGraph = targetContext.appGraph
        val source = JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = "path.source.test",
                    name = "Path source test",
                    baseUrl = "https://example.invalid",
                    lang = "English",
                    version = "1",
                    url = "https://example.com/plugin.js",
                ),
                code = """
                    exports.default = {
                      id: 'path.source.test',
                      name: 'Path source test',
                      version: '1',
                      site: 'https://example.invalid',
                      parseNovel: async path => ({
                        name: path,
                        path,
                        chapters: [],
                      }),
                    };
                """.trimIndent(),
                installedVersion = "1",
                repositoryUrl = "https://example.com/plugins.json",
            ),
            hermesRuntime = appGraph.jsRuntime,
            applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            domainForwarding = appGraph.networkHelper.domainForwarding,
            context = targetContext,
        )

        val details = source.getMangaDetails(SManga.create().apply { url = "/works/123" })

        assertEquals("/works/123", details.title)
    }

    @Test
    fun emptyPageRemainsRetryable() = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appGraph = targetContext.appGraph
        val source = JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = "empty-page.source.test",
                    name = "Empty page source test",
                    baseUrl = "https://example.invalid",
                    lang = "English",
                    version = "1",
                    url = "https://example.com/plugin.js",
                ),
                code = """
                    let pageCalls = 0;
                    exports.default = {
                      id: 'empty-page.source.test',
                      name: 'Empty page source test',
                      version: '1',
                      site: 'https://example.invalid',
                      parseNovel: async path => ({
                        name: 'Novel',
                        path,
                        totalPages: 2,
                        chapters: [],
                      }),
                      parsePage: async () => ({
                        chapters: ++pageCalls === 1
                          ? []
                          : [{ name: 'Chapter 1', path: '/chapter-1' }],
                      }),
                    };
                """.trimIndent(),
                installedVersion = "1",
                repositoryUrl = "https://example.com/plugins.json",
            ),
            hermesRuntime = appGraph.jsRuntime,
            applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            domainForwarding = appGraph.networkHelper.domainForwarding,
            context = targetContext,
        )

        val error = runCatching { source.getPage("/book", "2", forceRefresh = false) }.exceptionOrNull()
        val chapters = source.getPage("/book", "2", forceRefresh = false)

        assertTrue(error?.message.orEmpty().contains("getChapterPage(2) returned no chapters"))
        assertEquals(listOf("/chapter-1"), chapters.map { it.url })
    }

    @Test
    fun exposesEveryLnReaderFilterType() = runBlocking {
        val filters = createSource().getFilterListAsync()

        assertTrue(filters.any { it is JsSource.JsTextFilter })
        assertTrue(filters.any { it is JsSource.JsSelectFilter })
        assertTrue(filters.any { it is JsSource.JsCheckboxGroup })
        assertTrue(filters.any { it is JsSource.JsSwitchFilter })
        assertTrue(filters.any { it is JsSource.JsTriStateGroup })
    }

    @Test
    fun exposesAutocompleteOnTextFilters() = runBlocking {
        val filters = createSource().getFilterListAsync()

        val query = filters.filterIsInstance<JsSource.JsTextFilter>().single { it.key == "query" }
        assertTrue(query.autocomplete)
    }

    @Test
    fun exposesMultiTextFiltersWithTheirChips() = runBlocking {
        val filters = createSource().getFilterListAsync()

        val multiTags = filters.filterIsInstance<JsSource.JsMultiTextFilter>().single()
        assertEquals(listOf("isekai"), multiTags.state)
        assertTrue(multiTags.autocomplete)
    }

    @Test
    fun exposesSelectAndCheckboxGroupPluginSettings() = runBlocking {
        val values = createSource().readInputs(PluginInputSchemaKind.SETTING).values
        assertEquals(PluginInputValue.StringValue("high"), values["quality"])
        assertEquals(listOf("action"), (values["genres"] as PluginInputValue.StringList).value)
    }

    private fun createSource(): JsSource {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appGraph = targetContext.appGraph
        return JsSource(
            InstalledJsPlugin(
                plugin = JsPlugin(
                    id = "main-thread.test",
                    name = "Main thread test",
                    baseUrl = "https://example.com",
                    lang = "English",
                    version = "1",
                    url = "https://example.com/plugin.js",
                ),
                code = """
                    exports.default = {
                      id: 'main-thread.test',
                      name: 'Main thread test',
                      version: '1',
                      site: 'https://example.com',
                      filters: {
                        query: { type: 'Text', label: 'Query', value: '', autocomplete: true },
                        category: {
                          type: 'Picker',
                          label: 'Category',
                          value: 'all',
                          options: [{ label: 'All', value: 'all' }],
                        },
                        genres: {
                          type: 'Checkbox',
                          label: 'Genres',
                          value: ['action'],
                          options: [{ label: 'Action', value: 'action' }],
                        },
                        completed: { type: 'Switch', label: 'Completed', value: false },
                        tags: {
                          type: 'XCheckbox',
                          label: 'Tags',
                          value: { include: [], exclude: [] },
                          options: [{ label: 'Fantasy', value: 'fantasy' }],
                        },
                        multiTags: {
                          type: 'MultiText',
                          label: 'Multi tags',
                          value: ['isekai'],
                          autocomplete: true,
                        },
                      },
                      pluginSettings: {
                        enabled: { type: 'Switch', label: 'Enabled', value: true },
                        username: { type: 'Text', label: 'Username', value: '' },
                        quality: {
                          type: 'Select',
                          label: 'Quality',
                          value: 'high',
                          options: [
                            { label: 'High', value: 'high' },
                            { label: 'Low', value: 'low' },
                          ],
                        },
                        genres: {
                          type: 'CheckboxGroup',
                          label: 'Genres',
                          value: ['action'],
                          options: [
                            { label: 'Action', value: 'action' },
                            { label: 'Fantasy', value: 'fantasy' },
                          ],
                        },
                      },
                    };
                """.trimIndent(),
                installedVersion = "1",
                repositoryUrl = "https://example.com/plugins.json",
            ),
            hermesRuntime = appGraph.jsRuntime,
            applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            domainForwarding = appGraph.networkHelper.domainForwarding,
            context = targetContext,
        )
    }
}
