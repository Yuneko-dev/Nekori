package tachiyomi.data.translation

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.model.ChapterRef
import tachiyomi.domain.translation.model.TranslationLocator
import java.io.File

class TranslatedChapterDeletionTest {

    @Test
    fun `single-language deletion removes recovery files before canonical files`(@TempDir filesDir: File) = runTest {
        val locator = locator("Chapter one", "chapter-one")
        val fixture = Fixture(filesDir, listOf("en"))
        val files = fixture.addChapterFiles("en", locator)
        val repository = fixture.repository()

        repository.deleteTranslation(locator, "en")

        assertTrue(files.all { !it.present })
        assertTrue(
            fixture.deletionOrder.indexOf(files.first { it.name.endsWith(".html.tmp") }.name) <
                fixture.deletionOrder.indexOf(files.first { it.name.endsWith(".html") }.name),
        )
        assertTrue(
            fixture.deletionOrder.indexOf(files.first { it.name.endsWith(".previous") }.name) <
                fixture.deletionOrder.indexOf(files.first { it.name.endsWith(".html") }.name),
        )
    }

    @Test
    fun `all-language deletion removes every language without leaving recovery files`(
        @TempDir filesDir: File,
    ) = runTest {
        val locator = locator("Chapter one", "chapter-one")
        val fixture = Fixture(filesDir, listOf("en", "vi"))
        val filesByLanguage = fixture.languages.associateWith { fixture.addChapterFiles(it, locator) }
        val repository = fixture.repository()

        repository.deleteAllForChapter(locator)

        filesByLanguage.values.flatten().forEach { assertFalse(it.present) }
        verify(exactly = 1) { fixture.novel.file.listFiles() }
    }

    @Test
    fun `bulk deletion lists each language once and deletes selected files from that snapshot`(
        @TempDir filesDir: File,
    ) =
        runTest {
            val first = locator("Chapter one", "chapter-one")
            val second = locator("Chapter two", "chapter-two")
            val fixture = Fixture(filesDir, listOf("en", "vi"))
            val selectedByLanguage = fixture.languages.associateWith { language ->
                listOf(first, second).flatMap { fixture.addChapterFiles(language, it) }
            }
            val unrelatedByLanguage = fixture.languages.associateWith { language ->
                fixture.addFile(language, "not-selected.html")
            }
            val repository = fixture.repository()

            repository.deleteAllForChapters(
                sourceName = first.sourceName,
                novelTitle = first.novelTitle,
                chapters = listOf(
                    ChapterRef(1L, first.chapterName, first.chapterUrl),
                    ChapterRef(2L, second.chapterName, second.chapterUrl),
                ),
            )

            selectedByLanguage.values.flatten().forEach { assertFalse(it.present) }
            unrelatedByLanguage.values.forEach { assertTrue(it.present) }
            fixture.languages.forEach { language ->
                verify(exactly = 1) { fixture.language(language).file.listFiles() }
                verify(exactly = 0) { fixture.language(language).file.findFile(any()) }

                val deleted = selectedByLanguage.getValue(language)
                val recoveryEnd = deleted
                    .filter { !it.name.endsWith(".html") }
                    .maxOf { fixture.deletionOrder.indexOf(it.name) }
                val canonicalStart = deleted
                    .filter { it.name.endsWith(".html") }
                    .minOf { fixture.deletionOrder.indexOf(it.name) }
                assertTrue(recoveryEnd < canonicalStart)
            }
        }

    @Test
    fun `previous deletion failure keeps canonical translation intact`(@TempDir filesDir: File) = runTest {
        val locator = locator("Chapter one", "chapter-one")
        val fixture = Fixture(filesDir, listOf("en"))
        val previous = fixture.addFile("en", chapterBase(locator) + ".previous", rejectDeletion = true)
        val canonical = fixture.addFile("en", chapterBase(locator) + ".html")
        val repository = fixture.repository()

        var failure: Throwable? = null
        try {
            repository.deleteTranslation(locator, "en")
        } catch (error: Throwable) {
            failure = error
        }

        assertNotNull(failure)
        assertTrue(failure is IllegalStateException)
        assertTrue(previous.present)
        assertTrue(canonical.present)
        assertTrue(canonical.name !in fixture.deletionOrder)
    }

    private fun locator(chapterName: String, chapterUrl: String) = TranslationLocator(
        sourceName = "Source",
        novelTitle = "Novel",
        chapterName = chapterName,
        chapterUrl = chapterUrl,
    )

    private fun chapterBase(locator: TranslationLocator): String {
        val reserved = 1 + 8 + ".html.tmp".length
        val sanitized = DiskUtil.buildValidFilename(
            locator.chapterName,
            DiskUtil.MAX_FILE_NAME_BYTES - reserved,
        )
        return (sanitized.ifEmpty { "chapter" }) + "_" + Hash.md5(locator.chapterUrl).take(8)
    }

    private inner class Fixture(
        filesDir: File,
        val languages: List<String>,
    ) {
        val deletionOrder = mutableListOf<String>()
        private val root = node("translations", directory = true)
        private val source = node("Source", directory = true)
        val novel = node("Novel", directory = true)
        private val languageNodes = languages.associateWith { node(it, directory = true) }

        init {
            root.add(source)
            source.add(novel)
            languageNodes.values.forEach(novel::add)
        }

        private val context = mockk<Context> {
            every { this@mockk.filesDir } returns filesDir
        }
        private val storageManager = mockk<StorageManager> {
            every { getTranslationsDirectory() } returns root.file
        }

        fun repository() = TranslatedChapterRepositoryImpl(context, storageManager)

        fun language(language: String): Node = languageNodes.getValue(language)

        fun addChapterFiles(language: String, locator: TranslationLocator): List<Node> {
            val base = chapterBase(locator)
            return listOf(
                addFile(language, "$base.previous"),
                addFile(language, "$base.html.saving"),
                addFile(language, "$base.tmp.new"),
                addFile(language, "$base.tmp.old"),
                addFile(language, "$base.html.tmp"),
                addFile(language, "$base.html"),
            )
        }

        fun addFile(language: String, name: String, rejectDeletion: Boolean = false): Node {
            val file = node(name, directory = false, rejectDeletion = rejectDeletion)
            language(language).add(file)
            return file
        }

        private fun node(name: String, directory: Boolean, rejectDeletion: Boolean = false): Node =
            Node(name, directory, deletionOrder, rejectDeletion)
    }

    private class Node(
        val name: String,
        directory: Boolean,
        deletionOrder: MutableList<String>,
        rejectDeletion: Boolean,
    ) {
        var present = true
        val children = mutableListOf<Node>()
        val file: UniFile = mockk(relaxed = true)

        init {
            every { file.name } returns name
            every { file.isDirectory } returns directory
            every { file.exists() } answers { present }
            every { file.listFiles() } answers {
                children.filter { it.present }.map { it.file }.toTypedArray()
            }
            every { file.findFile(any()) } answers {
                val requested = firstArg<String>()
                children.firstOrNull { it.present && it.name == requested }?.file
            }
            every { file.delete() } answers {
                deletionOrder += name
                if (rejectDeletion) {
                    false
                } else {
                    present = false
                    true
                }
            }
        }

        fun add(child: Node) {
            children += child
        }
    }
}
