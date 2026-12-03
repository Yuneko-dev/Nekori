package tachiyomi.data.translation

import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CancellationException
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

class TranslatedChapterWholeDeletionTest {
    @TempDir
    lateinit var filesDir: File

    private val locator = TranslationLocator("Source", "Novel", "Chapter", "/one#raw")
    private val chapter = ChapterRef(1, locator.chapterName, locator.chapterUrl)

    @ParameterizedTest
    @MethodSource("recoveryDeletionCases")
    fun `whole deletion refuses to remove canonical when recovery deletion is refused`(
        wholeStore: Boolean,
        suffix: String,
    ) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val base = translationChapterFileBase(locator)
        // Provider order is deliberately canonical first, as in the review probe.
        val canonical = fixture.addFile("en", "$base.html", content = "<p>Complete B</p>")
        val recovery = fixture.addFile("en", "$base$suffix", rejectDeletion = true, content = "<p>Complete A</p>")
        val repository = fixture.repository()

        assertThrows<IllegalStateException> { repository.deleteWhole(wholeStore) }

        assertTrue(recovery.present)
        assertTrue(canonical.present)
        assertFalse(canonical.name in fixture.deletionOrder)
        assertTrue(repository.hasTranslation(locator, "en"))
        assertEquals("<p>Complete B</p>", repository.getTranslatedChapter(locator, "en")?.translatedContent)
        verify(exactly = 0) { fixture.novel.file.delete() }
    }

    @ParameterizedTest
    @MethodSource("checkpointDeletionCases")
    fun `deletion preserves newer checkpoint when older checkpoint deletion is refused`(
        operation: String,
        hasComplete: Boolean,
    ) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir, caseInsensitiveLookup = true)
        val base = translationChapterFileBase(locator)
        val currentContent = "<p>Newer checkpoint</p>"
        val completeContent = "<p>Current complete</p>"
        val current = fixture.addFile("en", "$base.html.tmp", content = currentContent)
        val previous = fixture.addFile(
            "en",
            "$base.tmp.old",
            rejectDeletion = true,
            content = "<p>Older checkpoint</p>",
        )
        val complete = if (hasComplete) fixture.addFile("en", "$base.html", content = completeContent) else null
        val repository = fixture.repository()
        assertEquals(currentContent, repository.getTmpTranslation(locator, "en")?.translatedContent)

        assertThrows<IllegalStateException> {
            when (operation) {
                "language" -> repository.deleteTranslation(locator, "en")
                "chapter" -> repository.deleteAllForChapter(locator)
                "chapters" -> repository.deleteAllForChapters(locator.sourceName, locator.novelTitle, listOf(chapter))
                "novel" -> repository.deleteAllForManga(locator.sourceName, locator.novelTitle)
                "store" -> repository.deleteAll()
                else -> error("Unknown deletion operation: $operation")
            }
        }

        // getTmpTranslation falls back to .tmp.old, so an existence check alone misses lost progress.
        assertEquals(currentContent, repository.getTmpTranslation(locator, "en")?.translatedContent)
        assertTrue(current.present)
        assertTrue(previous.present)
        assertFalse(current.name in fixture.deletionOrder)
        if (complete != null) {
            assertEquals(completeContent, repository.getTranslatedChapter(locator, "en")?.translatedContent)
            assertTrue(complete.present)
            assertFalse(complete.name in fixture.deletionOrder)
        }
        verify(exactly = 0) { fixture.language("en").file.delete() }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `successful whole deletion removes every language recovery and translation`(wholeStore: Boolean) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir, listOf("en", "vi"))
        val files = fixture.languages.flatMap { fixture.addChapterFiles(it, locator) }
        val repository = fixture.repository()

        repository.deleteWhole(wholeStore)

        assertTrue(files.none { it.present })
        assertFalse(fixture.novel.present)
        assertFalse(repository.hasTranslation(locator, "en"))
        assertNull(repository.getTranslatedChapter(locator, "en"))
        assertTrue(repository.getAllTranslationsForChapter(locator).isEmpty())
        assertTrue(repository.filterTranslatedChapters("Source", "Novel", "en", listOf(chapter)).isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `whole deletion reports directory refusal even after its files were deleted`(wholeStore: Boolean) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val files = fixture.addChapterFiles("en", locator)
        fixture.novel.rejectDeletion = true

        assertThrows<IllegalStateException> { fixture.repository().deleteWhole(wholeStore) }

        assertTrue(files.none { it.present })
        assertTrue(fixture.novel.present)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `whole deletion propagates cancellation without removing canonical`(wholeStore: Boolean) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val files = fixture.addChapterFiles("en", locator)
        files.first { it.name.endsWith(".previous") }.deleteFailure = CancellationException("cancel deletion")

        assertThrows<CancellationException> { fixture.repository().deleteWhole(wholeStore) }

        assertTrue(files.first { it.name.endsWith(".html") }.present)
        verify(exactly = 0) { fixture.novel.file.delete() }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `reported delete success must actually remove the file`(wholeStore: Boolean) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val canonical = fixture.addFile("en", translationChapterFileBase(locator) + ".html")
        canonical.keepAfterDelete = true

        assertThrows<IllegalStateException> { fixture.repository().deleteWhole(wholeStore) }

        assertTrue(canonical.present)
        verify(exactly = 0) { fixture.language("en").file.delete() }
    }

    @ParameterizedTest
    @ValueSource(strings = ["root", "source", "novel", "language"])
    fun `unknown listing cannot make deletion or badge reconciliation report absence`(level: String) = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val files = fixture.addChapterFiles("en", locator)
        val unreadable = when (level) {
            "root" -> fixture.root
            "source" -> fixture.source
            "novel" -> fixture.novel
            else -> fixture.language("en")
        }
        unreadable.nullListing = true
        val repository = fixture.repository()

        assertThrows<IOException> { repository.deleteAllForManga("Source", "Novel") }
        assertThrows<IOException> { repository.deleteAll() }
        assertThrows<IOException> { repository.deleteAllForChapters("Source", "Novel", listOf(chapter)) }
        assertThrows<IOException> { repository.deleteAllForChapter(locator) }
        assertThrows<IOException> { repository.deleteTranslation(locator, "en") }
        assertThrows<IOException> { repository.filterTranslatedChapters("Source", "Novel", "en", listOf(chapter)) }

        assertTrue(files.all { it.present })
        assertTrue(fixture.deletionOrder.isEmpty())
    }

    @Test
    fun `an unreadable saving file is unknown rather than confirmed untranslated`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val scratch = fixture.addFile("en", translationChapterFileBase(locator) + ".html.saving")
        scratch.readFailure = IOException("read failed")

        assertThrows<IOException> {
            fixture.repository().filterTranslatedChapters("Source", "Novel", "en", listOf(chapter))
        }
    }

    @Test
    fun `whole deletion stops on a thrown listing error without deleting the parent`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val files = fixture.addChapterFiles("en", locator)
        fixture.language("en").listFailure = IOException("provider disconnected")

        assertThrows<IOException> { fixture.repository().deleteAll() }

        assertTrue(files.all { it.present })
        verify(exactly = 0) { fixture.language("en").file.delete() }
        verify(exactly = 0) { fixture.source.file.delete() }
    }

    @Test
    fun `unnamed child stops deletion before any canonical file is removed`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        val canonical = fixture.addFile("en", translationChapterFileBase(locator) + ".html")
        val recovery = fixture.addFile("en", translationChapterFileBase(locator) + ".previous")
        every { recovery.file.name } returns null

        assertThrows<IOException> { fixture.repository().deleteAllForManga("Source", "Novel") }

        assertTrue(canonical.present)
        assertTrue(fixture.deletionOrder.isEmpty())
    }

    @Test
    fun `whole store deletion does not delete source contents created after its novel snapshot`() = runTest {
        val fixture = TranslationDeletionTestFixture(filesDir)
        fixture.addChapterFiles("en", locator)
        val newNovel = fixture.node("New novel", directory = true)
        val newFile = fixture.node("new.html", directory = false, content = "<p>New</p>")
        newNovel.add(newFile)
        fixture.novel.onDelete = { fixture.source.add(newNovel) }

        fixture.repository().deleteAll()

        assertTrue(newNovel.present)
        assertTrue(newFile.present)
        verify(exactly = 0) { fixture.source.file.delete() }
        verify(exactly = 0) { newNovel.file.delete() }
    }

    private suspend fun TranslatedChapterRepository.deleteWhole(wholeStore: Boolean) {
        if (wholeStore) deleteAll() else deleteAllForManga("Source", "Novel")
    }

    companion object {
        @JvmStatic
        fun checkpointDeletionCases(): Stream<Arguments> = listOf("language", "chapter", "chapters", "novel", "store")
            .flatMap { operation -> listOf(false, true).map { hasComplete -> Arguments.of(operation, hasComplete) } }
            .stream()

        @JvmStatic
        fun recoveryDeletionCases(): Stream<Arguments> = listOf(false, true).flatMap { wholeStore ->
            listOf(".previous", ".html.saving", ".html.tmp", ".tmp.new", ".tmp.old").map { suffix ->
                Arguments.of(wholeStore, suffix)
            }
        }.stream()
    }
}
