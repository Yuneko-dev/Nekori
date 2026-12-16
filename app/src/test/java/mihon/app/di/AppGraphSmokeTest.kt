package mihon.app.di

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.createGraphFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.network.interceptor.RateLimitSpec
import eu.kanade.tachiyomi.network.interceptor.RequestRateLimitPolicy
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.preferenceKey
import eu.kanade.tachiyomi.source.sourcePreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.nio.file.Path

class AppGraphSmokeTest {

    @Test
    fun `AppGraph Factory creates graph and resolves ViewModelFactory and core bindings`(
        @TempDir tempDir: Path,
    ) {
        val prefs = mockSharedPreferences()
        val context = mockk<Context>(relaxed = true) {
            every { packageName } returns "app.yuneko.nekori.test"
            every { cacheDir } returns tempDir.toFile()
            every { getSharedPreferences(any(), any()) } returns prefs
        }

        val graph = createGraphFactory<AppGraph.Factory>().create(
            context = context,
            isDebugBuild = false,
        )

        assertSame(context, graph.context)
        assertSame(graph.json, graph.json)
        assertSame(graph.xml, graph.xml)
        assertSame(graph.protoBuf, graph.protoBuf)
        assertSame(graph.preferenceStore, graph.preferenceStore)

        val factory = graph.viewModelFactory
        assertTrue(factory is MihonViewModelFactory)
        val viewModelProviders = MetroViewModelFactory::class.java
            .getDeclaredMethod("getViewModelProviders")
            .apply { isAccessible = true }
            .invoke(factory) as Map<*, *>
        val assistedFactoryProviders = MetroViewModelFactory::class.java
            .getDeclaredMethod("getAssistedFactoryProviders")
            .apply { isAccessible = true }
            .invoke(factory) as Map<*, *>
        assertTrue(viewModelProviders.isNotEmpty())
        assertTrue(assistedFactoryProviders.isNotEmpty())

        // Resolving NetworkHelper must not eagerly resolve RequestRateLimitPolicy or cycle.
        val networkHelper = graph.networkHelper
        assertSame(networkHelper, graph.networkHelper)
    }

    @Test
    fun `MihonViewModelFactory creates contributed ViewModel`() {
        class SmokeViewModel : ViewModel()

        val expected = SmokeViewModel()
        val factory = MihonViewModelFactory(
            viewModelProviders = mapOf(SmokeViewModel::class to { expected }),
            assistedFactoryProviders = emptyMap<kotlin.reflect.KClass<out ViewModel>, () -> ViewModelAssistedFactory>(),
            manualAssistedFactoryProviders = emptyMap<
                kotlin.reflect.KClass<out ManualViewModelAssistedFactory>,
                () -> ManualViewModelAssistedFactory,
                >(),
        )

        assertSame(expected, factory.create(SmokeViewModel::class, CreationExtras.Empty))
    }

    @Test
    fun `NetworkHelper resolves RequestRateLimitPolicy lazily on first interceptor use`(
        @TempDir tempDir: Path,
    ) {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempDir.toFile()
        }
        val preferences = NetworkPreferences(InMemoryPreferenceStore())
        var policyCreations = 0
        val policy = object : RequestRateLimitPolicy {
            override fun jsPluginOnly(): Boolean = false
            override fun downloadsOnly(): Boolean = false
            override fun specFor(host: String): RateLimitSpec = RateLimitSpec(delayMillis = 250L)
        }
        val lazyPolicy = lazy {
            policyCreations++
            policy
        }

        val helper = NetworkHelper(
            context = context,
            preferences = preferences,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            rateLimitPolicy = lazyPolicy,
        )

        assertSame(helper.client, helper.jsPluginClient.let { helper.client })
        assertEquals(0, policyCreations)

        assertEquals(250L, helper.rateLimitInterceptor.downloadCooldownMillis("example.com"))
        assertEquals(1, policyCreations)
    }

    @Test
    fun `ConfigurableSource sourcePreferences uses Context and source id key`() {
        val defaultPrefs = mockSharedPreferences()
        val customPrefs = mockSharedPreferences()
        val context = mockk<Context> {
            every { getSharedPreferences("source_42", Context.MODE_PRIVATE) } returns defaultPrefs
            every { getSharedPreferences("custom_source_key", Context.MODE_PRIVATE) } returns customPrefs
        }
        val source = mockk<ConfigurableSource> {
            every { id } returns 42L
        }

        assertEquals("source_42", source.preferenceKey())
        assertSame(defaultPrefs, source.sourcePreferences(context))
        assertSame(customPrefs, sourcePreferences(context, "custom_source_key"))

        verify(exactly = 1) { context.getSharedPreferences("source_42", Context.MODE_PRIVATE) }
        verify(exactly = 1) { context.getSharedPreferences("custom_source_key", Context.MODE_PRIVATE) }
    }

    private fun mockSharedPreferences(): SharedPreferences = mockk(relaxed = true) {
        every { all } returns emptyMap<String, Any?>()
        every { getString(any(), any()) } answers { secondArg() }
        every { getStringSet(any(), any()) } answers { secondArg() }
        every { getInt(any(), any()) } answers { secondArg() }
        every { getLong(any(), any()) } answers { secondArg() }
        every { getFloat(any(), any()) } answers { secondArg() }
        every { getBoolean(any(), any()) } answers { secondArg() }
    }
}
