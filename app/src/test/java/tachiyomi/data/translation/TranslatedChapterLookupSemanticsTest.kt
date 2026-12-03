package tachiyomi.data.translation

import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.translation.model.ChapterRef
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import java.io.File
import java.io.IOException
import java.util.stream.Stream

class TranslatedChapterLookupSemanticsTest {
    @TempDir
    lateinit var filesDir: File

    private val stored = TranslationLocator("Source", "Novel", "Chapter", "/one#Raw")
    private val variant = stored.copy(sourceName = "source", novelTitle = "NOVEL", chapterName = "cHAPTER")

    @ParameterizedTest
    @ValueSource(strings = ["source", "novel", "language", "chapter"])
    fun `checked badges preserve provider accepted case variants`(spelling: String) = runTest {
        val fixture = providerFixture()
        fixture.addFile("en", translationChapterFileBase(stored) + ".html", content = "<p>Complete</p>")
        val (request, language) = requestFor(spelling)
        val repository = fixture.repository()

        assertEquals("<p>Complete</p>", repository.getTranslatedChapter(request, language)?.translatedContent)
        assertEquals(setOf(1L), repository.badges(request, language))
        assertEquals("Source", fixture.source.name)
        assertEquals("Novel", fixture.novel.name)
        assertEquals("en", fixture.language("en").name)
    }

    @ParameterizedTest
    @ValueSource(strings = ["source", "novel", "language", "chapter"])
    fun `provider accepted path aliases need not use the enumeration URI spelling`(spelling: String) = runTest {
        val fixture = TranslationDeletionTestFixture(
            filesDir,
            caseInsensitiveLookup = true,
            lookupUsesDistinctUri = true,
        )
        val canonical = fixture.addFile("en", translationChapterFileBase(stored) + ".html")
        val (request, language) = requestFor(spelling)
        val repository = fixture.repository()
        assertEquals("<p>Translation</p>", repository.getTranslatedChapter(request, language)?.translatedContent)
        assertEquals(setOf(1L), repository.badges(request, language))

        repository.deleteTranslation(request, language)

        assertFalse(canonical.present)
        assertNull(repository.getTranslatedChapter(stored, "en"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["language", "chapter", "chapters", "novel", "store"])
    fun `deletion follows provider directory lookup without changing stored spelling`(operation: String) = runTest {
        val fixture = providerFixture()
        val files = fixture.addChapterFiles("en", stored)
        val repository = fixture.repository()
        assertTrue(repository.hasTranslation(variant, "EN"))

        repository.deleteUsing(operation, variant, "EN")

        assertTrue(files.none { it.present })
        assertNull(repository.getTranslatedChapter(variant, "EN"))
        assertNull(repository.getTranslatedChapter(stored, "en"))
        assertTrue(repository.badges(variant, "EN").isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["language", "chapter", "chapters"])
    fun `chapter deletion resolves provider accepted filename variants from the checked snapshot`(
        operation: String,
    ) = runTest {
        val fixture = providerFixture()
        val files = fixture.addChapterFiles("en", stored)
        val request = stored.copy(chapterName = variant.chapterName)
        val repository = fixture.repository()

        repository.deleteUsing(operation, request)

        assertTrue(files.none { it.present })
        assertNull(repository.getTranslatedChapter(request, "en"))
        assertTrue(repository.badges(request).isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["language", "chapter", "chapters"])
    fun `variant recovery refusal still protects the canonical translation`(operation: String) = runTest {
        val fixture = providerFixture()
        val files = fixture.addChapterFiles("en", stored)
        files.first { it.name.endsWith(".previous") }.rejectDeletion = true
        val request = stored.copy(chapterName = variant.chapterName)
        val repository = fixture.repository()

        assertThrows<IllegalStateException> { repository.deleteUsing(operation, request) }

        assertTrue(files.first { it.name.endsWith(".html") }.present)
        assertEquals("<p>Translation</p>", repository.getTranslatedChapter(request, "en")?.translatedContent)
        assertEquals(setOf(1L), repository.badges(request))
    }

    @ParameterizedTest
    @MethodSource("uppercaseRecoveryDeletionCases")
    fun `whole deletion preserves current complete when uppercase recovery deletion is refused`(
        operation: String,
        suffix: String,
    ) = runTest {
        val fixture = providerFixture()
        val base = translationChapterFileBase(stored)
        val currentContent = "<p>Current complete</p>"
        val canonical = fixture.addFile("en", "$base.html", content = currentContent)
        val recovery = fixture.addFile("en", "$base$suffix", rejectDeletion = true, content = "<p>Older recovery</p>")
        val repository = fixture.repository()
        assertEquals(currentContent, repository.getTranslatedChapter(stored, "en")?.translatedContent)

        assertThrows<IllegalStateException> { repository.deleteUsing(operation, stored) }

        // Read through the real recovery path: retaining only a readable older copy is not enough.
        assertEquals(currentContent, repository.getTranslatedChapter(stored, "en")?.translatedContent)
        assertTrue(canonical.present)
        assertTrue(recovery.present)
        assertFalse(canonical.name in fixture.deletionOrder)
        verify(exactly = 0) { fixture.novel.file.delete() }
    }

    @ParameterizedTest
    @ValueSource(strings = ["source", "novel", "language", "chapter"])
    fun `exact lookup providers do not gain case insensitive matching`(spelling: String) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val files = fixture.addChapterFiles("en", stored)
        val repository = fixture.repository()
        val (request, language) = requestFor(spelling)
        assertNull(repository.getTranslatedChapter(request, language))
        assertTrue(repository.badges(request, language).isEmpty())

        repository.deleteTranslation(request, language)

        assertTrue(files.all { it.present })
        assertEquals("<p>Translation</p>", repository.getTranslatedChapter(stored, "en")?.translatedContent)
        assertEquals(setOf(1L), repository.badges(stored))
    }

    @ParameterizedTest
    @ValueSource(strings = ["root", "source", "novel", "language"])
    fun `provider compatible fallback cannot turn an unknown listing into absence`(level: String) = runTest {
        val fixture = providerFixture()
        val files = fixture.addChapterFiles("en", stored)
        when (level) {
            "root" -> fixture.root
            "source" -> fixture.source
            "novel" -> fixture.novel
            else -> fixture.language("en")
        }.nullListing = true
        val repository = fixture.repository()

        assertThrows<IOException> { repository.badges(variant, "EN") }
        assertThrows<IOException> { repository.deleteTranslation(variant, "EN") }

        assertTrue(files.all { it.present })
        assertTrue(fixture.deletionOrder.isEmpty())
    }

    @Test
    fun `ambiguous provider aliases fail before deleting either case distinct document`() = runTest {
        val fixture = providerFixture()
        val earlier = fixture.addFile("en", translationChapterFileBase(variant) + ".html", content = "<p>Earlier</p>")
        val exact = fixture.addFile("en", translationChapterFileBase(stored) + ".html", content = "<p>Exact</p>")
        val repository = fixture.repository()
        // The pinned non-device SAF lookup takes the first case-insensitive match, not the exact one.
        assertEquals("<p>Earlier</p>", repository.getTranslatedChapter(stored, "en")?.translatedContent)

        assertThrows<IOException> { repository.badges(stored) }
        assertThrows<IOException> { repository.deleteTranslation(stored, "en") }

        assertTrue(earlier.present)
        assertTrue(exact.present)
        assertTrue(fixture.deletionOrder.isEmpty())
    }

    @Test
    fun `exact providers keep case distinct documents separate even when both exist`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val other = fixture.addFile("en", translationChapterFileBase(variant) + ".html")
        val exact = fixture.addFile("en", translationChapterFileBase(stored) + ".html")
        val repository = fixture.repository()
        assertEquals(setOf(1L), repository.badges(stored))

        repository.deleteTranslation(stored, "en")

        assertFalse(exact.present)
        assertTrue(other.present)
        assertNull(repository.getTranslatedChapter(stored, "en"))
        assertTrue(repository.badges(stored).isEmpty())
        assertTrue(repository.hasTranslation(stored.copy(chapterName = variant.chapterName), "en"))
    }

    @Test
    fun `provider fallback cannot delete a document outside the checked child snapshot`() = runTest {
        val fixture = providerFixture()
        val actual = fixture.addFile("en", translationChapterFileBase(stored) + ".html")
        val request = stored.copy(chapterName = variant.chapterName)
        val foreign = fixture.node(translationChapterFileBase(request) + ".html", directory = false)
        every { fixture.language("en").file.findFile(any()) } returns foreign.file
        val repository = fixture.repository()

        assertThrows<IOException> { repository.badges(request) }
        assertThrows<IOException> { repository.deleteTranslation(request, "en") }

        assertTrue(actual.present)
        assertTrue(foreign.present)
        assertTrue(fixture.deletionOrder.isEmpty())
    }

    @Test
    fun `exact bulk path with absent recovery files uses one listing and no per filename lookup`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val canonical = fixture.addFile("en", translationChapterFileBase(stored) + ".html")
        val repository = fixture.repository()

        repository.deleteAllForChapters("Source", "Novel", listOf(ref(stored)))

        assertFalse(canonical.present)
        verify(exactly = 1) { fixture.language("en").file.listFiles() }
        verify(exactly = 0) { fixture.language("en").file.findFile(any()) }
    }

    @Test
    fun `batch badge lookup uses listed complete files and checks saving content once`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val canonical = ChapterRef(1, "Canonical", "/canonical")
        val previous = ChapterRef(2, "Previous", "/previous")
        val saving = ChapterRef(3, "Saving", "/saving")
        val canonicalFile = fixture.addFile(
            "en",
            "${translationChapterFileBase(stored.copy(chapterName = canonical.name, chapterUrl = canonical.url))}.html",
        )
        val previousFile = fixture.addFile(
            "en",
            "${translationChapterFileBase(
                stored.copy(chapterName = previous.name, chapterUrl = previous.url),
            )}.previous",
        )
        val savingFile = fixture.addFile(
            "en",
            "${translationChapterFileBase(
                stored.copy(chapterName = saving.name, chapterUrl = saving.url),
            )}.html.saving",
        )
        val repository = fixture.repository()

        assertEquals(
            setOf(1L, 2L, 3L),
            repository.filterTranslatedChapters("Source", "Novel", "en", listOf(canonical, previous, saving)),
        )

        verify(exactly = 0) { canonicalFile.file.exists() }
        verify(exactly = 0) { previousFile.file.exists() }
        verify(exactly = 1) { savingFile.file.exists() }
    }

    @Test
    fun `temporary cleanup counts bytes only after confirmed deletion`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val temp = fixture.addFile("en", "chapter.html.tmp", content = "temporary")
        val repository = fixture.repository()

        assertEquals("temporary".length.toLong(), repository.clearTmpFiles())
        assertFalse(temp.present)
    }

    @Test
    fun `temporary cleanup reports refused deletion instead of counting it as cleared`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val removed = fixture.addFile("en", "first.tmp.new", content = "removed")
        val refused = fixture.addFile("en", "second.tmp.old", rejectDeletion = true, content = "retained")
        val removedAfterFailure = fixture.addFile("en", "third.html.tmp", content = "also removed")
        val repository = fixture.repository()

        assertThrows<IOException> { repository.clearTmpFiles() }

        assertFalse(removed.present)
        assertTrue(refused.present)
        assertFalse(removedAfterFailure.present)
    }

    private fun providerFixture() = TranslationDeletionTestFixture(filesDir, caseInsensitiveLookup = true)

    private fun requestFor(spelling: String): Pair<TranslationLocator, String> = when (spelling) {
        "source" -> stored.copy(sourceName = variant.sourceName) to "en"
        "novel" -> stored.copy(novelTitle = variant.novelTitle) to "en"
        "language" -> stored to "EN"
        else -> stored.copy(chapterName = variant.chapterName) to "en"
    }

    private fun ref(locator: TranslationLocator) = ChapterRef(1, locator.chapterName, locator.chapterUrl)

    private suspend fun TranslatedChapterRepository.badges(
        locator: TranslationLocator,
        language: String = "en",
    ): Set<Long> = filterTranslatedChapters(locator.sourceName, locator.novelTitle, language, listOf(ref(locator)))

    private suspend fun TranslatedChapterRepository.deleteUsing(
        operation: String,
        locator: TranslationLocator,
        language: String = "en",
    ) {
        when (operation) {
            "language" -> deleteTranslation(locator, language)
            "chapter" -> deleteAllForChapter(locator)
            "chapters" -> deleteAllForChapters(locator.sourceName, locator.novelTitle, listOf(ref(locator)))
            "novel" -> deleteAllForManga(locator.sourceName, locator.novelTitle)
            "store" -> deleteAll()
        }
    }

    companion object {
        @JvmStatic
        fun uppercaseRecoveryDeletionCases(): Stream<Arguments> = listOf("novel", "store").flatMap { operation ->
            listOf(".PREVIOUS", ".HTML.SAVING").map { suffix ->
                Arguments.of(operation, suffix)
            }
        }.stream()
    }
}
