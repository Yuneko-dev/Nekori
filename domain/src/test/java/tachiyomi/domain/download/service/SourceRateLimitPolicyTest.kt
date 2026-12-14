package tachiyomi.domain.download.service

import eu.kanade.tachiyomi.network.interceptor.RateLimitSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.NovelDownloadPreferences.Companion.SourceOverride
import tachiyomi.domain.source.service.SourceManager

@Execution(ExecutionMode.CONCURRENT)
class SourceRateLimitPolicyTest {

    private val sourceOverride = SourceOverride(sourceId = 1L, delayMillis = 4500, jitterMillis = 500, permits = 3)
    private val overrideSpec = RateLimitSpec(4500, 500, 3)

    private fun resolver(): RateLimitResolver {
        val preferences = NovelDownloadPreferences(InMemoryPreferenceStore()).apply {
            enableRequestThrottling().set(true)
            setSourceOverride(sourceOverride)
        }
        return RateLimitResolver(preferences)
    }

    @Test
    fun `download-only uses existing host overrides and respects the master toggle`() {
        val prefs = NovelDownloadPreferences(InMemoryPreferenceStore())
        val sourceManager = mockk<SourceManager> {
            every { getRateLimitCandidates() } returns listOf(novelCandidate("example.com"))
            every { isInitialized } returns MutableStateFlow(true)
        }
        val policy = SourceRateLimitPolicy(sourceManager, RateLimitResolver(prefs))
        policy.downloadsOnly() shouldBe false
        prefs.throttleDownloadsOnly().set(true)
        prefs.enableRequestThrottling().set(true)
        prefs.setSourceOverride(sourceOverride)

        policy.downloadsOnly() shouldBe true
        policy.specFor("www.example.com") shouldBe overrideSpec
        prefs.enableRequestThrottling().set(false)
        policy.specFor("example.com") shouldBe RateLimitSpec.NONE
    }

    private fun policy(vararg candidates: RateLimitCandidate): SourceRateLimitPolicy {
        val sourceManager = mockk<SourceManager> {
            every { getRateLimitCandidates() } returns candidates.toList()
            every { isInitialized } returns MutableStateFlow(true)
        }
        return SourceRateLimitPolicy(sourceManager, resolver())
    }

    private fun novelCandidate(host: String, id: Long = 1L) = RateLimitCandidate(
        sourceId = id,
        baseUrl = "https://$host",
    )

    @Test
    fun `unknown host falls back to the global default spec`() {
        val result = policy().specFor("unknown.example.com")
        result shouldBe resolver().resolveDefault()
    }

    @Test
    fun `unknown host resolves to NONE when throttling is disabled`() {
        val prefs = NovelDownloadPreferences(InMemoryPreferenceStore())
        prefs.enableRequestThrottling().set(false)
        val sourceManager = mockk<SourceManager> {
            every { getRateLimitCandidates() } returns emptyList()
            every { isInitialized } returns MutableStateFlow(true)
        }
        val policy = SourceRateLimitPolicy(sourceManager, RateLimitResolver(prefs))

        policy.specFor("unknown.example.com") shouldBe RateLimitSpec.NONE
    }

    @Test
    fun `subdomain of a known source's baseUrl resolves that source's spec`() {
        val candidate = novelCandidate("example.com")
        val result = policy(candidate).specFor("api.example.com")
        result shouldBe overrideSpec
    }

    @Test
    fun `sibling subdomain of a known source's baseUrl resolves that source's spec`() {
        val candidate = novelCandidate("cdn.example.com")
        val result = policy(candidate).specFor("api.example.com")
        result shouldBe overrideSpec
    }

    @Test
    fun `unrelated domain is not matched by an unrelated source's baseUrl`() {
        val candidate = novelCandidate("example.com")
        val result = policy(candidate).specFor("totally-unrelated.org")
        result shouldBe resolver().resolveDefault()
    }

    @Test
    fun `unrelated tenant of a wildcard hosting suffix is not matched to another tenant's source`() {
        // Regression test: "alice.github.io" and "bob.github.io" share a naive last-two-labels
        // split ("github.io") but must not share a tenant's override.
        val candidate = novelCandidate("alice.github.io")
        val result = policy(candidate).specFor("bob.github.io")
        result shouldBe resolver().resolveDefault()
    }

    @Test
    fun `subdomain of the same wildcard hosting tenant still resolves that tenant's source`() {
        val candidate = novelCandidate("alice.github.io")
        val result = policy(candidate).specFor("api.alice.github.io")
        result shouldBe overrideSpec
    }

    @Test
    fun `unrelated host sharing IP octets with a source's IP baseUrl is not matched to that source`() {
        // Regression test: a naive last-two-labels split treats a dotted-quad IP's last two
        // octets as if they were a registrable domain, so "192.168.1.50" and "10.0.1.50" (two
        // unrelated self-hosted servers that happen to share their last two octets - plausible
        // on any home LAN) would otherwise be wrongly grouped together.
        val candidate = novelCandidate("192.168.1.50")
        val result = policy(candidate).specFor("10.0.1.50")
        result shouldBe resolver().resolveDefault()
    }

    @Test
    fun `an exact host takes precedence over another plugin on the same domain`() {
        val policy = policy(novelCandidate("example.com"), novelCandidate("cdn.example.com", id = 2L))

        policy.specFor("cdn.example.com") shouldBe resolver().resolveDefault()
        policy.specFor("api.example.com") shouldBe overrideSpec
    }

    @Test
    fun `www-prefixed host resolves against a bare-host baseUrl`() {
        val candidate = novelCandidate("example.com")
        val result = policy(candidate).specFor("www.example.com")
        result shouldBe overrideSpec
    }

    @Test
    fun `host collision resolution is deterministic regardless of source order`() {
        val a = novelCandidate("example.com", id = 5L)
        val b = novelCandidate("example.com", id = 1L)
        policy(a, b).specFor("example.com") shouldBe overrideSpec
        policy(b, a).specFor("example.com") shouldBe overrideSpec
    }

    @Test
    fun `getRateLimitCandidates is not re-queried on every call`() {
        val candidate = novelCandidate("example.com")
        val sourceManager = mockk<SourceManager> {
            every { getRateLimitCandidates() } returns listOf(candidate)
            every { isInitialized } returns MutableStateFlow(true)
        }
        val resolver = RateLimitResolver(NovelDownloadPreferences(InMemoryPreferenceStore()))
        val policy = SourceRateLimitPolicy(sourceManager, resolver)

        policy.specFor("example.com")
        policy.specFor("example.com")
        policy.specFor("unknown.example.com")

        verify(exactly = 1) { sourceManager.getRateLimitCandidates() }
    }

    @Test
    fun `an uninitialized source manager is re-queried on every call instead of caching a cold result`() {
        // Regression test: caching an empty/partial list from before extensions finish loading
        // would hide a real source's override for the whole cache TTL.
        val candidate = novelCandidate("example.com")
        val sourceManager = mockk<SourceManager> {
            every { getRateLimitCandidates() } returns listOf(candidate)
            every { isInitialized } returns MutableStateFlow(false)
        }
        val resolver = RateLimitResolver(NovelDownloadPreferences(InMemoryPreferenceStore()))
        val policy = SourceRateLimitPolicy(sourceManager, resolver)

        policy.specFor("example.com")
        policy.specFor("example.com")
        policy.specFor("example.com")

        verify(exactly = 3) { sourceManager.getRateLimitCandidates() }
    }
}
