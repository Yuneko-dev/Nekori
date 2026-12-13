package eu.kanade.tachiyomi.jsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Covers the bridge semantics that a sequential ping could never catch.
 *
 * Runs in `:app`, not `:js-runtime`: React Native's Gradle plugin only bundles JavaScript in an
 * application module, so a library module's test APK has no `assets/index.android.bundle`. It still
 * imports no `com.facebook.*` type — everything goes through [JsRuntime], which is the containment
 * gate holding where it would be easiest to break.
 */
@RunWith(AndroidJUnit4::class)
class JsRuntimeBridgeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val networkHelper by lazy { Injekt.get<NetworkHelper>() }
    private val networkClient by lazy { networkHelper.jsPluginClient }

    private fun createRuntime() =
        JsRuntime(context, networkClient, networkHelper::defaultUserAgentProvider)

    @Test
    fun startReturnsOnlyWhenJavaScriptHasSubscribed() = runBlocking {
        val runtime = createRuntime()

        runtime.start()

        // HOST_STARTED would mean the bundle evaluated. JS_READY means JS is actually listening —
        // the distinction that stops a command being emitted into a void.
        assertEquals(JsRuntimeState.JS_READY, runtime.state)
    }

    @Test
    fun callsIntoJavaScriptAndGetsTheResultBack() = runBlocking {
        val runtime = createRuntime()

        val json = runtime.call("sum", """{"a":2,"b":40}""")

        assertEquals("""{"result":42}""", json)
        assertEquals("pending map must drain on success", 0, runtime.pendingCallCount())
    }

    @Test
    fun javaScriptThrowBecomesKotlinException() = runBlocking {
        val runtime = createRuntime()

        try {
            runtime.call("boom", """{"message":"plugin exploded"}""")
            fail("a JS throw must surface as JsRuntimeException")
        } catch (e: JsRuntimeException) {
            assertEquals("plugin exploded", e.message)
            assertTrue(e.jsStack, e.jsStack.contains("plugin exploded"))
            assertTrue(e.stackTraceToString(), e.stackTraceToString().contains("JavaScript stack:"))
        }
        assertEquals("pending map must drain on rejection", 0, runtime.pendingCallCount())
    }

    @Test
    fun pluginThrowKeepsThePluginSourceInTheJavaScriptStack() = runBlocking {
        val runtime = createRuntime()
        val code = """
            function explodeFromPlugin() {
              throw new Error('plugin stack exploded');
            }
            exports.default = {
              id: 'stack.test',
              name: 'Stack test',
              version: '1',
              site: 'https://example.invalid',
              parseNovel: async () => explodeFromPlugin(),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"stack.test","code":${quote(code)}}""")

        try {
            runtime.call("plugin.details", """{"id":"stack.test","path":"/novel"}""")
            fail("Expected plugin error")
        } catch (e: JsRuntimeException) {
            assertEquals("plugin stack exploded", e.message)
            assertTrue(e.jsStack, e.jsStack.contains("explodeFromPlugin"))
            assertTrue(e.jsStack, e.jsStack.contains("lnreader-plugin://stack.test.js"))
        }
    }

    @Test
    fun unknownMethodFailsLoudly() = runBlocking {
        val runtime = createRuntime()

        try {
            runtime.call("noSuchMethod", "{}")
            fail("an unregistered method must throw, not resolve with null")
        } catch (e: JsRuntimeException) {
            assertTrue(
                "message should name the method, was: ${e.message}",
                e.message.orEmpty().contains("noSuchMethod"),
            )
        }
    }

    @Test
    fun concurrentCallsDoNotCrossWires() = runBlocking {
        val runtime = createRuntime()

        // Each call carries its own id. A single shared continuation, a last-request-wins bug, or a
        // non-atomic pending mutation all show up here as answers landing on the wrong caller, and
        // none of them are visible to call → result → call → result.
        val results = (1..16)
            .map { n -> async { n to runtime.call("sum", """{"a":$n,"b":0}""") } }
            .awaitAll()

        results.forEach { (n, json) -> assertEquals("""{"result":$n}""", json) }
        assertEquals(0, runtime.pendingCallCount())
    }

    @Test
    fun canonicalCallsPreservePrivatePluginReceiversByRuntimeKey() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'compat.test',
              name: 'Compatibility test',
              version: '1',
              site: 'https://original.invalid',
              filters: { category: { value: 'all' } },
              value: async () => ({ site: 'ok' }),
              async parseChapter() { return JSON.stringify(await this.value()); },
            };
        """.trimIndent()

        runtime.call(
            "plugin.load",
            """{"id":"compat.test","key":"compat.test@v1","code":${quote(code)}}""",
        )

        assertEquals(
            "all",
            Json.parseToJsonElement(
                runtime.call("plugin.filters", """{"id":"compat.test","key":"compat.test@v1"}"""),
            ).jsonObject.getValue("values").jsonObject.getValue("category").jsonPrimitive.content,
        )
        assertEquals(
            """{"site":"ok"}""",
            fixtureChapter(runtime, "compat.test", "value", "compat.test@v1"),
        )
    }

    @Test
    fun deprecatedPluginRpcNamesAreRejected() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = { id: 'boundary.test', name: 'Boundary', version: '1', site: 'https://example.invalid' };
        """.trimIndent()
        val metadata = Json.parseToJsonElement(
            runtime.call("plugin.load", """{"id":"boundary.test","code":${quote(code)}}"""),
        ).jsonObject
        assertEquals(
            setOf(
                "apiVersion",
                "id",
                "name",
                "version",
                "baseUrl",
                "defaultContentType",
                "contentWarning",
                "imageRequestInit",
            ),
            metadata.keys,
        )
        for (method in listOf(
            "eval",
            "popularNovels",
            "searchNovels",
            "parseNovel",
            "parsePage",
            "parseChapter",
            "storageGet",
            "storageSet",
            "webStorageSet",
            "filterDefinitions",
            "settingsDefinitions",
        )) {
            try {
                runtime.call("plugin.$method", """{"id":"boundary.test"}""")
                fail("Deprecated RPC plugin.$method must reject")
            } catch (error: JsRuntimeException) {
                assertTrue(error.message.orEmpty(), error.message.orEmpty().contains(method))
            }
        }
    }

    @Test
    fun typedBrowseCallsForwardArgumentsToTheRuntimeKey() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'browse.test',
              name: 'Browse test',
              version: '1',
              site: 'https://example.invalid',
              filters: { category: {
                type: 'Picker', value: 'default',
                options: [{ label: 'Default', value: 'default' }, { label: 'Action', value: 'action' }],
              } },
              popularNovels: async (page, options) => [{
                name: `${'$'}{page}:${'$'}{options.showLatestNovels}:${'$'}{options.filters.category.value}`,
                path: '/popular',
              }],
              searchNovels: async (query, page) => [{ name: `${'$'}{query}:${'$'}{page}`, path: '/search' }],
            };
        """.trimIndent()

        runtime.call(
            "plugin.load",
            """{"id":"browse.test","key":"browse.test@v1","code":${quote(code)}}""",
        )

        assertEquals(
            "3:true:action",
            Json.parseToJsonElement(
                runtime.call(
                    "plugin.homepageAction",
                    """{"id":"browse.test","key":"browse.test@v1","action":{"type":"latest"},"page":3,"filters":{"category":"action"}}""",
                ),
            ).jsonObject["items"]?.jsonArray?.single()?.jsonObject?.get("title")?.jsonPrimitive?.content,
        )
        assertEquals(
            "a'b:4",
            Json.parseToJsonElement(
                runtime.call(
                    "plugin.search",
                    """{"id":"browse.test","key":"browse.test@v1","query":"a'b","page":4}""",
                ),
            ).jsonObject["items"]?.jsonArray?.single()?.jsonObject?.get("title")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun typedPluginStateCallsReadFromTheRuntimeKey() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'state.test',
              name: 'State test',
              version: '1',
              site: 'https://state.invalid',
              webStorageUtilized: true,
              filters: { category: {
                type: 'Picker', value: 'default',
                options: [{ label: 'Default', value: 'default' }],
              } },
              pluginSettings: { enabled: { type: 'Switch', value: true } },
            };
        """.trimIndent()

        runtime.call(
            "plugin.load",
            """{"id":"state.test","key":"state.test@v1","code":${quote(code)}}""",
        )

        assertEquals(
            "https://state.invalid",
            Json.parseToJsonElement(
                runtime.call("plugin.metadata", """{"id":"state.test","key":"state.test@v1"}"""),
            ).jsonObject["baseUrl"]?.jsonPrimitive?.content,
        )
        val filters = Json.parseToJsonElement(
            runtime.call("plugin.filters", """{"id":"state.test","key":"state.test@v1"}"""),
        ).jsonObject
        assertEquals("default", filters.getValue("values").jsonObject.getValue("category").jsonPrimitive.content)
        val category = filters.getValue("definitions").jsonArray.single().jsonObject
        assertEquals("category", category.getValue("key").jsonPrimitive.content)
        assertEquals("picker", category.getValue("type").jsonPrimitive.content)
        assertEquals("default", category.getValue("defaultValue").jsonPrimitive.content)
        val settings = Json.parseToJsonElement(
            runtime.call("plugin.settings", """{"id":"state.test","key":"state.test@v1"}"""),
        ).jsonObject
        assertEquals("true", settings.getValue("values").jsonObject.getValue("enabled").jsonPrimitive.content)
        val enabled = settings.getValue("definitions").jsonArray.single().jsonObject
        assertEquals("enabled", enabled.getValue("key").jsonPrimitive.content)
        assertEquals("switch", enabled.getValue("type").jsonPrimitive.content)
        assertEquals("true", enabled.getValue("defaultValue").jsonPrimitive.content)
    }

    @Test
    fun filterSuggestionsComeFromThePluginOrFallBackToFreeText() = runBlocking {
        val runtime = createRuntime()
        val withSuggestions = """
            exports.default = {
              id: 'suggest.test',
              name: 'Suggest test',
              version: '1',
              site: 'https://suggest.invalid',
              getFilterSuggestions: async (filterKey, query) => [
                { label: filterKey + ':' + query, value: query },
              ],
            };
        """.trimIndent()
        runtime.call(
            "plugin.load",
            """{"id":"suggest.test","key":"suggest.test@v1","code":${quote(withSuggestions)}}""",
        )

        assertEquals(
            "genres:abc",
            Json.parseToJsonElement(
                runtime.call(
                    "plugin.filterSuggestions",
                    """{"id":"suggest.test","key":"suggest.test@v1","filterKey":"genres","query":"abc"}""",
                ),
            ).jsonObject["suggestions"]?.jsonArray?.single()?.jsonObject?.get("label")?.jsonPrimitive?.content,
        )

        val withoutSuggestions = """
            exports.default = {
              id: 'plain.test',
              name: 'Plain test',
              version: '1',
              site: 'https://plain.invalid',
            };
        """.trimIndent()
        runtime.call(
            "plugin.load",
            """{"id":"plain.test","key":"plain.test@v1","code":${quote(withoutSuggestions)}}""",
        )

        assertEquals(
            0,
            Json.parseToJsonElement(
                runtime.call(
                    "plugin.filterSuggestions",
                    """{"id":"plain.test","key":"plain.test@v1","filterKey":"genres","query":"abc"}""",
                ),
            ).jsonObject["suggestions"]?.jsonArray?.size,
        )
    }

    @Test
    fun pluginApiCompatibilityIsCheckedByTheRuntime() = runBlocking {
        val runtime = createRuntime()
        val supported = listOf("undefined", "1", "2", "3")
        for (version in supported + listOf("0", "-1", "4", "1.5", "null", "'1'")) {
            val code = """
                exports.default = {
                  id: 'api.test', name: 'API test', version: '1', site: 'https://example.invalid',
                  isNekoriPlugin: true, minApiVersion: $version,
                };
            """.trimIndent()
            val payload = """{"id":"api.test","code":${quote(code)}}"""
            if (version in supported) {
                val metadata = Json.parseToJsonElement(runtime.call("plugin.load", payload)).jsonObject
                assertEquals("3", metadata.getValue("apiVersion").jsonPrimitive.content)
            } else {
                try {
                    runtime.call("plugin.load", payload)
                    fail("Unsupported API version $version was accepted")
                } catch (error: JsRuntimeException) {
                    assertTrue(error.message.orEmpty().contains("Unsupported Nekori API version"))
                }
            }
        }
    }

    @Test
    fun inspectingAPluginDoesNotRequireKnowingItsId() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'actual.test',
              name: 'Inspection test',
              version: '1',
              site: 'https://example.invalid',
            };
        """.trimIndent()

        val inspected = runtime.call(
            "plugin.load",
            """{"id":"unknown.test","validateId":false,"code":${quote(code)}}""",
        )
        val metadata = Json.parseToJsonElement(inspected).jsonObject
        assertEquals("actual.test", metadata.getValue("id").jsonPrimitive.content)
        assertEquals("3", metadata.getValue("apiVersion").jsonPrimitive.content)

        try {
            runtime.call(
                "plugin.load",
                """{"id":"unknown.test","key":"strict.test","code":${quote(code)}}""",
            )
            fail("normal plugin loads must still reject a mismatched id")
        } catch (error: JsRuntimeException) {
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("Plugin id mismatch"))
        }
    }

    @Test
    fun pluginWithEmptySiteReportsAboutBlank() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'dynamic-site.test',
              name: 'Dynamic site test',
              version: '1',
              site: '',
            };
        """.trimIndent()

        val loaded = runtime.call(
            "plugin.load",
            """{"id":"dynamic-site.test","code":${quote(code)}}""",
        )

        assertEquals("about:blank", Json.parseToJsonElement(loaded).jsonObject["baseUrl"]?.jsonPrimitive?.content)
    }

    @Test
    fun missingChapterPageFailsWithTheOptionalMethodContract() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'optional-page.test',
              name: 'Optional page test',
              version: '1',
              site: 'https://example.invalid',
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"optional-page.test","code":${quote(code)}}""")

        try {
            runtime.call(
                "plugin.getChapterPage",
                """{"id":"optional-page.test","path":"/novel","page":2}""",
            )
            fail("Expected a plugin without chapter paging to reject")
        } catch (e: JsRuntimeException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("does not implement getChapterPage"))
        }
    }

    @Test
    fun detailsNormalizeLegacyPagedChaptersWithoutCallingParsePage() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'paged.test',
              name: 'Paged test',
              version: '1',
              site: 'https://example.invalid',
              parsePageCalls: 0,
              parseChapter() { return String(this.parsePageCalls); },
              parseNovel: async () => ({
                name: 'Novel',
                path: '/novel',
                totalPages: 3,
                chapters: [{
                  name: 'Chapter 1',
                  path: '/chapter-1',
                  scanlator: [' Team A ', '', 'Team B'],
                }],
              }),
              parsePage: async function () {
                this.parsePageCalls += 1;
                return { chapters: [] };
              },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"paged.test","code":${quote(code)}}""")
        val result = Json.parseToJsonElement(
            runtime.call("plugin.details", """{"id":"paged.test","path":"/novel"}"""),
        ).jsonObject

        assertEquals("paged", result.getValue("layout").jsonPrimitive.content)
        assertEquals("3", result.getValue("totalPages").jsonPrimitive.content)
        val chapter = result.getValue("chapters").jsonArray.single().jsonObject
        assertTrue(
            "Paged source identity must not become a volume label",
            "page" !in chapter && "compatibility" !in chapter,
        )
        assertEquals(
            listOf("Team A", "Team B"),
            chapter.getValue("scanlators").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("0", fixtureChapter(runtime, "paged.test", "/counter"))
    }

    @Test
    fun chapterPageReturnsCanonicalChaptersWithoutSourcePageProperties() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'page-result.test',
              name: 'Page result test',
              version: '1',
              site: 'https://example.invalid',
              parsePage: async () => ({
                chapters: [
                  { name: 'Chapter 1', path: '/chapter-1' },
                  { name: 'Chapter 2', path: '/chapter-2', page: 'wrong' },
                ],
              }),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"page-result.test","code":${quote(code)}}""")
        val result = Json.parseToJsonElement(
            runtime.call(
                "plugin.getChapterPage",
                """{"id":"page-result.test","path":"/novel","page":2}""",
            ),
        ).jsonObject

        result.getValue("chapters").jsonArray.forEach { chapter ->
            assertTrue(
                "Paged source identity must not become a volume label",
                "page" !in chapter.jsonObject && "compatibility" !in chapter.jsonObject,
            )
        }
    }

    @Test
    fun detailsRejectPagedPluginWithoutValidTotalPages() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'invalid-paged.test',
              name: 'Invalid paged test',
              version: '1',
              site: 'https://example.invalid',
              parseNovel: async () => ({ name: 'Novel', path: '/novel', chapters: [] }),
              parsePage: async () => ({ chapters: [] }),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"invalid-paged.test","code":${quote(code)}}""")
        try {
            runtime.call("plugin.details", """{"id":"invalid-paged.test","path":"/novel"}""")
            fail("Expected invalid totalPages to reject")
        } catch (e: JsRuntimeException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("invalid totalPages"))
        }
    }

    @Test
    fun detailsClassifyVolumeAndNormalizeMissingPage() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'volume.test',
              name: 'Volume test',
              version: '1',
              site: 'https://example.invalid',
              parseNovel: async () => ({
                name: 'Novel',
                path: '/novel',
                totalPages: 1,
                chapters: [
                  { name: 'Chapter 1', path: '/chapter-1', page: 'Volume 1' },
                  { name: 'Chapter 2', path: '/chapter-2' },
                ],
              }),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"volume.test","code":${quote(code)}}""")
        val result = Json.parseToJsonElement(
            runtime.call("plugin.details", """{"id":"volume.test","path":"/novel"}"""),
        ).jsonObject

        assertEquals("volume", result.getValue("layout").jsonPrimitive.content)
        assertTrue("Only paged details declare totalPages", "totalPages" !in result)
        val chapters = result.getValue("chapters").jsonArray
        assertEquals("Volume 1", chapters[0].jsonObject.getValue("page").jsonPrimitive.content)
        assertEquals("Default", chapters[1].jsonObject.getValue("page").jsonPrimitive.content)
    }

    @Test
    fun detailsRejectNonCanonicalLegacyPagedChapterNumber() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'invalid-page.test',
              name: 'Invalid page test',
              version: '1',
              site: 'https://example.invalid',
              parseNovel: async () => ({
                name: 'Novel',
                path: '/novel',
                totalPages: 2,
                chapters: [{ name: 'Chapter', path: '/chapter', page: '01' }],
              }),
              parsePage: async () => ({ chapters: [] }),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"invalid-page.test","code":${quote(code)}}""")
        try {
            runtime.call("plugin.details", """{"id":"invalid-page.test","path":"/novel"}""")
            fail("Expected non-canonical page to reject")
        } catch (e: JsRuntimeException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("positive integer string"))
        }
    }

    @Test
    fun resolveUrlReadsAGetterSiteAtCallTime() = runBlocking {
        val runtime = createRuntime()
        val code = """
            let selectedDomain = 'https://first.invalid';
            exports.default = {
              id: 'getter-site.test',
              name: 'Getter site test',
              version: '1',
              get site() { return selectedDomain; },
              parseChapter: () => { selectedDomain = 'https://second.invalid'; return selectedDomain; },
              resolveUrl(path, isNovel) {
                return this.site + (isNovel ? '/novel' : '') + path;
              },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"getter-site.test","code":${quote(code)}}""")
        fixtureChapter(runtime, "getter-site.test", "/select-domain")

        assertEquals(
            """{"url":"https://second.invalid/novel/book"}""",
            runtime.call(
                "plugin.resolveUrl",
                """{"id":"getter-site.test","path":"/book","kind":"work"}""",
            ),
        )
    }

    @Test
    fun resolveUrlFallsBackToTheCurrentGetterSiteAndRawPath() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'fallback-site.test',
              name: 'Fallback site test',
              version: '1',
              get site() { return 'https://fallback.invalid/'; },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"fallback-site.test","code":${quote(code)}}""")

        assertEquals(
            """{"url":"https://fallback.invalid//book"}""",
            runtime.call(
                "plugin.resolveUrl",
                """{"id":"fallback-site.test","path":"/book","kind":"work"}""",
            ),
        )
    }

    @Test
    fun resolveUrlReturnsTheRawPathWhenThePluginResolverFails() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'failing-resolver.test',
              name: 'Failing resolver test',
              version: '1',
              site: 'https://fallback.invalid',
              resolveUrl() { throw new Error('resolver failed'); },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"failing-resolver.test","code":${quote(code)}}""")

        assertEquals(
            """{"url":"/book"}""",
            runtime.call(
                "plugin.resolveUrl",
                """{"id":"failing-resolver.test","path":"/book","kind":"work"}""",
            ),
        )
    }

    @Test
    fun secureRandomFillsTheRequestedBuffer() = runBlocking {
        val runtime = createRuntime()

        val result = runtime.call("secureRandom.sample", """{"size":32}""")

        assertTrue(result, result.contains("\"size\":32"))
        assertTrue(result, result.contains("\"sameObject\":true"))
        assertTrue(result, result.contains("\"prefixUntouched\":true"))
        assertTrue(result, result.contains("\"suffixUntouched\":true"))
        assertTrue(result, result.contains("\"different\":true"))
        assertTrue(result, result.contains("\"floatError\":\"TypeMismatchError\""))
        assertTrue(result, result.contains("\"quotaError\":\"QuotaExceededError\""))
    }

    @Test
    fun pluginModuleSurfaceUsesRealBrowserLibraries() = runBlocking {
        val runtime = createRuntime()
        val code = """
            const cheerio = require('cheerio');
            const htmlparser2 = require('htmlparser2');
            const dayjs = require('dayjs');
            const urlencode = require('urlencode');
            const { NodeHtmlMarkdown } = require('node-html-markdown');
            const aes = require('@libs/aes');
            const fetchHelpers = require('@libs/fetch');
            const utils = require('@nekori/utils');

            exports.default = {
              id: 'modules.test',
              name: 'Module compatibility test',
              version: '1',
              site: 'https://example.invalid',
              parseChapter() { return JSON.stringify(this.probe()); },
              probe: () => {
                let parsedText = '';
                const parser = new htmlparser2.Parser({ ontext: text => { parsedText += text; } });
                parser.end('<b>parsed</b>');
                const key = new Uint8Array(16);
                const nonce = new Uint8Array(12);
                const encrypted = aes.gcm(key, nonce).encrypt(new Uint8Array([1, 2, 3]));
                const decrypted = aes.gcm(key, nonce).decrypt(encrypted);
                const cipher = utils.NodeCrypto.createCipheriv(
                  'aes-128-cbc',
                  utils.Buffer.from('2b7e151628aed2a6abf7158809cf4f3c', 'hex'),
                  utils.Buffer.from('000102030405060708090a0b0c0d0e0f', 'hex'),
                );
                cipher.setAutoPadding(false);
                const ciphertext = utils.Buffer.concat([
                  cipher.update(utils.Buffer.from('6bc1bee22e409f96e93d7e117393172a', 'hex')),
                  cipher.final(),
                ]);
                return {
                  cheerio: cheerio.load('<h1>real</h1>')('h1').text(),
                  htmlparser2: parsedText,
                  dayjs: dayjs('2020-01-02').format('YYYY'),
                  urlencode: urlencode.decode(urlencode.encode('a b')),
                  markdown: NodeHtmlMarkdown.translate('<strong>bold</strong>'),
                  entities: utils.decodeHtmlEntities('&amp;'),
                  buffer: utils.Buffer.from('ok').toString('hex'),
                  nativeCipher: ciphertext.toString('hex'),
                  crypto: utils.NodeCrypto.createHash('sha256').update('abc').digest('hex').slice(0, 8),
                  random: utils.NodeCrypto.randomBytes(8).length,
                  aes: Array.from(decrypted).join(','),
                  fetch: [
                    typeof fetchHelpers.fetchApi,
                    typeof fetchHelpers.fetchText,
                    typeof fetchHelpers.fetchProto,
                  ].join(','),
                };
              },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"modules.test","code":${quote(code)}}""")
        val result = fixtureChapter(runtime, "modules.test", "probe")

        assertTrue(result, result.contains("\"cheerio\":\"real\""))
        assertTrue(result, result.contains("\"htmlparser2\":\"parsed\""))
        assertTrue(result, result.contains("\"dayjs\":\"2020\""))
        assertTrue(result, result.contains("\"urlencode\":\"a b\""))
        assertTrue(result, result.contains("\"markdown\":\"**bold**\""))
        assertTrue(result, result.contains("\"entities\":\"&\""))
        assertTrue(result, result.contains("\"buffer\":\"6f6b\""))
        assertTrue(result, result.contains("\"nativeCipher\":\"7649abac8119b246cee98e9b12e9197d\""))
        assertTrue(result, result.contains("\"crypto\":\"ba7816bf\""))
        assertTrue(result, result.contains("\"random\":8"))
        assertTrue(result, result.contains("\"aes\":\"1,2,3\""))
        assertTrue(result, result.contains("\"fetch\":\"function,function,function\""))
    }

    @Test
    fun pluginUtilsUseTheCurrentDefaultUserAgent() = runBlocking {
        val expected = networkHelper.defaultUserAgentProvider()
        val runtime = createRuntime()
        val code = """
            const { getUserAgent } = require('@nekori/utils');
            exports.default = {
              id: 'user-agent.test',
              name: 'User agent test',
              version: '1',
              site: 'https://example.invalid',
              parseChapter: () => getUserAgent(),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"user-agent.test","code":${quote(code)}}""")

        assertEquals(
            expected,
            fixtureChapter(runtime, "user-agent.test", "probe"),
        )
    }

    @Test
    fun pluginCookieModuleUsesTheSharedAndroidCookieStore() = runBlocking {
        val runtime = createRuntime()
        val suffix = System.nanoTime().toString()
        val pluginId = "cookie.test.$suffix"
        val url = "https://cookie-$suffix.example.invalid/"
        val code = """
            const cookies = require('@nekori/cookie');
            exports.default = {
              id: '$pluginId',
              name: 'Cookie test',
              version: '1',
              site: '$url',
              async parseChapter(path) {
                if (path === 'cleanup') { await this.cleanup(); return 'cleaned'; }
                return JSON.stringify(await this.probe());
              },
              probe: async () => {
                const fromResponse = await cookies.setFromResponse(
                  '$url',
                  'responseCookie=responseValue; Path=/',
                );
                const fromObject = await cookies.set(
                  '$url',
                  {
                    name: 'objectCookie',
                    value: 'objectValue',
                    path: '/',
                    secure: true,
                    sameSite: 'lax',
                    maxAge: 60,
                  },
                );
                await cookies.flush();
                const stored = await cookies.get('$url');
                const storedAsArray = Object.values(stored);
                return {
                  fromResponse,
                  fromObject,
                  responseValue: stored.responseCookie?.value,
                  objectValue: stored.objectCookie?.value,
                  arrayValues: storedAsArray.map(cookie => cookie.value).sort().join(','),
                  header: storedAsArray.map(cookie => cookie.name + '=' + cookie.value).join('; '),
                  fullApi: [cookies.set, cookies.get, cookies.setFromResponse, cookies.flush, cookies.removeSessionCookies].every(value => typeof value === 'function'),
                };
              },
              cleanup: async () => {
                await cookies.setFromResponse(
                  '$url',
                  'responseCookie=; Path=/; Max-Age=0',
                );
                await cookies.setFromResponse(
                  '$url',
                  'objectCookie=; Path=/; Max-Age=0',
                );
              },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"$pluginId","code":${quote(code)}}""")
        try {
            val result = fixtureChapter(runtime, "$pluginId", "probe")

            assertTrue(result, result.contains("\"fromResponse\":true"))
            assertTrue(result, result.contains("\"fromObject\":true"))
            assertTrue(result, result.contains("\"responseValue\":\"responseValue\""))
            assertTrue(result, result.contains("\"objectValue\":\"objectValue\""))
            assertTrue(result, result.contains("\"arrayValues\":\"objectValue,responseValue\""))
            assertTrue(result, result.contains("responseCookie=responseValue"))
            assertTrue(result, result.contains("objectCookie=objectValue"))
            assertTrue(result, result.contains("\"fullApi\":true"))

            val sharedCookies = networkHelper.cookieJar.get(url.toHttpUrl()).associate { it.name to it.value }
            assertEquals("responseValue", sharedCookies["responseCookie"])
            assertEquals("objectValue", sharedCookies["objectCookie"])
        } finally {
            runCatching {
                fixtureChapter(runtime, "$pluginId", "cleanup")
            }
        }
    }

    @Test
    fun pluginStoragePersistsAndStaysPluginScoped() = runBlocking {
        val runtime = createRuntime()
        val pluginId = "storage.test.${System.nanoTime()}"
        val secondPluginId = "$pluginId.other"

        runtime.call("plugin.load", pluginLoadPayload(pluginId, "first"))
        assertEquals(
            "\"stored\"",
            fixtureChapter(runtime, "$pluginId", "write", "first"),
        )
        assertTrue(
            fixtureChapter(runtime, "$pluginId", "readRaw", "first").contains("\"value\":\"stored\""),
        )
        assertEquals(
            "null",
            fixtureChapter(runtime, "$pluginId", "expired", "first"),
        )
        runtime.call("plugin.unload", """{"id":"$pluginId","key":"first"}""")

        runtime.call("plugin.load", pluginLoadPayload(pluginId, "reloaded"))
        assertEquals(
            "\"stored\"",
            fixtureChapter(runtime, "$pluginId", "read", "reloaded"),
        )

        runtime.call("plugin.load", pluginLoadPayload(secondPluginId, "isolated"))
        assertEquals(
            "null",
            fixtureChapter(runtime, "$secondPluginId", "read", "isolated"),
        )
    }

    @Test
    fun pluginWebStorageSnapshotsPersistAndRefreshTheLoadedModule() = runBlocking {
        val runtime = createRuntime()
        val pluginId = "web-storage.test.${System.nanoTime()}"
        val code = """
            const { localStorage, sessionStorage } = require('@libs/storage');
            exports.default = {
              id: '$pluginId',
              name: 'Web storage test',
              version: '1',
              site: 'https://example.invalid',
              webStorageUtilized: true,
              imageRequestInit: {
                method: 'POST',
                headers: { Referer: 'https://example.invalid/' },
                body: 'image=1',
              },
              parseChapter() { return JSON.stringify(this.read()); },
              read: () => ({
                local: localStorage.get(),
                session: sessionStorage.get(),
              }),
            };
        """.trimIndent()

        val loaded = runtime.call("plugin.load", """{"id":"$pluginId","code":${quote(code)}}""")
        assertEquals(
            "true",
            Json.parseToJsonElement(
                runtime.call("host.capabilities", """{"id":"$pluginId"}"""),
            ).jsonObject.getValue("documentStorage").jsonPrimitive.content,
        )
        assertTrue(loaded, loaded.contains("\"method\":\"POST\""))
        assertTrue(loaded, loaded.contains("\"Referer\":\"https://example.invalid/\""))
        runtime.call(
            "host.documentStorageSet",
            """
                {
                  "id":"$pluginId",
                  "localStorage":{"token":"local"},
                  "sessionStorage":{"nonce":"session"}
                }
            """.trimIndent(),
        )
        assertEquals(
            """{"local":{"token":"local"},"session":{"nonce":"session"}}""",
            fixtureChapter(runtime, "$pluginId", "read"),
        )

        runtime.call("plugin.unload", """{"id":"$pluginId"}""")
        runtime.call("plugin.load", """{"id":"$pluginId","code":${quote(code)}}""")
        assertEquals(
            """{"local":{"token":"local"},"session":{"nonce":"session"}}""",
            fixtureChapter(runtime, "$pluginId", "read"),
        )
    }

    @Test
    fun pluginSettingWritesThroughThePluginStorageContract() = runBlocking {
        val runtime = createRuntime()
        val pluginId = "settings.test.${System.nanoTime()}"
        val code = """
            const { storage } = require('@libs/storage');
            exports.default = {
              id: '$pluginId',
              name: 'Settings storage test',
              version: '1',
              site: 'https://example.invalid',
              pluginSettings: { enabled: { type: 'Switch', value: false } },
              parseChapter: () => JSON.stringify(storage.get('enabled')),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"$pluginId","code":${quote(code)}}""")
        runtime.call(
            "plugin.settingSet",
            """{"id":"$pluginId","storageKey":"enabled","value":true}""",
        )
        assertEquals(
            "true",
            fixtureChapter(runtime, "$pluginId", "readSetting"),
        )

        runtime.call("plugin.unload", """{"id":"$pluginId"}""")
        runtime.call("plugin.load", """{"id":"$pluginId","code":${quote(code)}}""")
        assertEquals(
            "true",
            fixtureChapter(runtime, "$pluginId", "readSetting"),
        )
    }

    @Test
    fun unknownModulesResolveToUndefined() = runBlocking {
        val runtime = createRuntime()
        val code = """
            const webview = require('@libs/webview');
            const missing = require('@libs/does-not-exist');
            exports.default = {
              id: 'missing.test',
              name: 'Missing module test',
              version: '1',
              site: 'https://example.invalid',
              parseChapter: () => JSON.stringify([webview, missing].every(value => value === undefined)),
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"missing.test","code":${quote(code)}}""")
        assertEquals(
            "true",
            fixtureChapter(runtime, "missing.test", "probe"),
        )
    }

    @Test
    fun pluginErrorModulePropagatesStructuredMetadataAcrossBridge() = runBlocking {
        val runtime = createRuntime()
        val code = """
            const { PluginError, createPluginError } = require('@libs/pluginError');
            exports.default = {
              id: 'plugin-error.test',
              name: 'PluginError test',
              version: '1',
              site: 'https://example.invalid',
              parseChapter: async () => {
                throw createPluginError(PluginError.RateLimited, {
                  status: 429,
                  url: 'https://example.invalid/ch/1',
                });
              },
            };
        """.trimIndent()

        runtime.call("plugin.load", """{"id":"plugin-error.test","code":${quote(code)}}""")
        try {
            runtime.call("plugin.chapter", """{"id":"plugin-error.test","path":"/ch/1","work":"/novel"}""")
            fail("Expected structured PluginError rejection")
        } catch (e: JsRuntimeException) {
            assertEquals("Too many requests (429). Please try again later.", e.pluginErrorCode)
            assertEquals(429, e.httpStatus)
            assertEquals("https://example.invalid/ch/1", e.errorUrl)
        }
    }

    @Test
    fun legacyCheckpointUsesCanonicalContentFieldsAndKeepsItsPolicy() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'checkpoint.test', name: 'Checkpoint test', version: '1',
              site: 'https://example.invalid', isNekoriPlugin: true, minApiVersion: 2,
              parseChapter: async () => ({
                state: 'checkpoint', type: 'video', html: '<p>Login required</p>',
                noCache: false, noPrefetch: false, checkpointMessage: 'Sign in to continue',
              }),
            };
        """.trimIndent()
        runtime.call("plugin.load", """{"id":"checkpoint.test","code":${quote(code)}}""")

        val chapter = Json.parseToJsonElement(
            runtime.call("plugin.chapter", """{"id":"checkpoint.test","path":"/chapter","work":"/novel"}"""),
        ).jsonObject

        assertEquals("checkpoint", chapter.getValue("state").jsonPrimitive.content)
        assertEquals("video", chapter.getValue("contentType").jsonPrimitive.content)
        assertEquals("<p>Login required</p>", chapter.getValue("html").jsonPrimitive.content)
        assertEquals("Sign in to continue", chapter.getValue("message").jsonPrimitive.content)
        assertEquals("true", chapter.getValue("noCache").jsonPrimitive.content)
        assertEquals("true", chapter.getValue("noPrefetch").jsonPrimitive.content)
        assertTrue(
            "Legacy chapter fields must not escape the adapter",
            "type" !in chapter && "checkpointMessage" !in chapter,
        )
    }

    @Test
    fun legacyCheckpointWithoutAMessageGetsTheCanonicalFallback() = runBlocking {
        val runtime = createRuntime()
        val code = """
            exports.default = {
              id: 'checkpoint-fallback.test', name: 'Checkpoint fallback', version: '1',
              site: 'https://example.invalid', isNekoriPlugin: true,
              parseChapter: async () => ({ state: 'checkpoint', type: 'novel', html: '<p>Continue</p>' }),
            };
        """.trimIndent()
        runtime.call("plugin.load", """{"id":"checkpoint-fallback.test","code":${quote(code)}}""")
        val chapter = Json.parseToJsonElement(
            runtime.call("plugin.chapter", """{"id":"checkpoint-fallback.test","path":"/chapter","work":"/novel"}"""),
        ).jsonObject
        assertEquals("Chapter requires interaction", chapter.getValue("message").jsonPrimitive.content)
        assertEquals("<p>Continue</p>", chapter.getValue("html").jsonPrimitive.content)
        assertEquals("true", chapter.getValue("noCache").jsonPrimitive.content)
        assertEquals("true", chapter.getValue("noPrefetch").jsonPrimitive.content)
    }

    @Test
    fun cancellingACallDrainsItAndIgnoresTheLateAnswer() = runBlocking {
        val runtime = createRuntime()
        runtime.start()
        val before = runtime.pendingCallCount()

        try {
            // "never" resolves on the JS side only when the process ends, so the only way out is the
            // timeout — which is exactly the shape of a plugin call that hangs on a dead site.
            withTimeout(500) { runtime.call("never", "{}") }
            fail("the call should have timed out")
        } catch (_: TimeoutCancellationException) {
            // expected
        }

        // Without invokeOnCancellation removing the entry, this leaks one continuation per abandoned
        // call and the map grows for the life of the process.
        assertEquals("cancelled call must be removed from the pending map", before, runtime.pendingCallCount())

        // A later answer for that id must be dropped rather than resuming anything, and the runtime
        // must still serve new work.
        delay(200)
        assertEquals("""{"result":7}""", runtime.call("sum", """{"a":7,"b":0}"""))
    }

    private suspend fun fixtureChapter(runtime: JsRuntime, id: String, path: String, key: String = id): String =
        Json.parseToJsonElement(
            runtime.call(
                "plugin.chapter",
                """{"id":${quote(id)},"key":${quote(key)},"path":${quote(path)},"work":"/fixture"}""",
            ),
        ).jsonObject.getValue("html").jsonPrimitive.content

    private fun quote(value: String): String = buildString(value.length + 32) {
        append('"')
        value.forEach { character ->
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }

    private fun pluginLoadPayload(id: String, key: String): String {
        val code = """
            const { storage, localStorage, sessionStorage } = require('@libs/storage');
            exports.default = {
              id: '$id',
              name: 'Storage test',
              version: '1',
              site: 'https://example.invalid',
              parseChapter(path) { return JSON.stringify(this[path]()); },
              write: () => { storage.set('value', 'stored'); return storage.get('value'); },
              read: () => storage.get('value'),
              readRaw: () => storage.get('value', true),
              expired: () => {
                storage.set('expired', 'old', Date.now() - 1);
                return storage.get('expired');
              },
              snapshots: () => ({ local: localStorage.get(), session: sessionStorage.get() }),
            };
        """.trimIndent()
        return """{"id":"$id","key":"$key","code":${quote(code)}}"""
    }
}
