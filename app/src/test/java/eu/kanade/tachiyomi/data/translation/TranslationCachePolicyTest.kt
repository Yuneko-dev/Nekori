package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.source.model.ChapterContent
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.model.TranslatedChapter

class TranslationCachePolicyTest {

    @Test
    fun `source no-cache and checkpoint policy forbid persistent translation`() {
        assertFalse(TranslationCachePolicy.canPersist(ChapterContent(html = "<p>private</p>", noCache = true)))
        assertFalse(TranslationCachePolicy.canPersist(ChapterContent(state = "checkpoint", html = "")))
    }

    @Test
    fun `no-prefetch alone does not prohibit an explicit persistent translation`() {
        assertTrue(TranslationCachePolicy.canPersist(ChapterContent(html = "<p>text</p>", noPrefetch = true)))
        assertTrue(TranslationCachePolicy.canPersist(ChapterContent(html = "<p>text</p>")))
    }

    private fun cached(content: String = "<p>hola</p>") = TranslatedChapter(
        chapterId = 1L,
        mangaId = 1L,
        targetLanguage = "en",
        engineId = "test",
        translatedContent = content,
    )

    @Test
    fun `shouldServeCached returns true when a cached translation exists`() {
        assertTrue(TranslationCachePolicy.shouldServeCached(cached()))
    }

    @Test
    fun `shouldServeCached returns false when no cached translation`() {
        assertFalse(TranslationCachePolicy.shouldServeCached(null))
    }

    @Test
    fun `force retranslate bypasses an existing cache entry`() {
        assertFalse(TranslationCachePolicy.shouldServeCached(cached(), forceRetranslate = true))
    }

    @Test
    fun `cached translations served regardless of source hash drift`() {
        // The policy intentionally ignores hash compatibility — once a chapter has been
        // translated, opening or re-opening it must NOT hit the translation API. Even if
        // the source HTML changes between sessions (e.g. site re-templated, downloaded
        // chapter re-fetched), the cached translation wins until the user triggers an
        // explicit re-translate.
        val cachedAgainstDifferentSource = cached(content = "<!-- old-source-hash:abc -->\n<p>bonjour</p>")
        assertTrue(TranslationCachePolicy.shouldServeCached(cachedAgainstDifferentSource))
    }

    @Test
    fun `auto-enqueue skipped when cache present`() {
        assertTrue(TranslationCachePolicy.shouldSkipAutoEnqueue(cached()))
    }

    @Test
    fun `auto-enqueue not skipped when no cache`() {
        assertFalse(TranslationCachePolicy.shouldSkipAutoEnqueue(null))
    }
}
