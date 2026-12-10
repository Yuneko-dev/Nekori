package eu.kanade.tachiyomi.data.storage

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.model.TranslatedChapter
import tachiyomi.domain.translation.model.TranslationLocator
import tachiyomi.domain.translation.repository.TranslatedChapterRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File
import java.io.IOException

class TranslationsPortableMigratorTest {
    @TempDir
    lateinit var root: File

    private lateinit var previous: InjektScope
    private val translations = mockk<TranslatedChapterRepository>(relaxUnitFun = true)
    private val chapters = mockk<ChapterRepository>()
    private val locator = TranslationLocator("Source (JS)", "Novel", "Chapter", "//opaque/#part")

    @BeforeEach
    fun setup() {
        val chapter = Chapter.create().copy(mangaId = 2, name = "Chapter", url = "//opaque/#part")
        coEvery { chapters.getChapterById(1) } returns chapter
        val manga = Manga.create().copy(source = 3, title = "Novel")
        val mangas = mockk<MangaRepository> { coEvery { getMangaByIdOrNull(2) } returns manga }
        val source = mockk<Source>()
        every { source.toString() } returns "Source (JS)"
        val sources = mockk<SourceManager> { every { getOrStub(3) } returns source }
        val storage = mockk<StorageManager> { every { getTranslationsDirectory() } returns UniFile.fromFile(root) }
        previous = Injekt
        Injekt = InjektScope(DefaultRegistrar()).also {
            it.addSingleton(storage)
            it.addSingleton(translations)
            it.addSingleton(chapters)
            it.addSingleton(mangas)
            it.addSingleton(sources)
        }
    }

    @AfterEach
    fun reset() {
        Injekt = previous
    }

    @Test
    fun `complete and partial translations preserve their destination language content and metadata`() = runTest {
        root.resolve("1_pt-BR.html").writeText("<!-- tsundoku-meta:llm:-42:${"a".repeat(64)} -->\n<p>ola</p>")
        root.resolve("1_vi.html.tmp").writeText("partial text")
        val portable = root.resolve("Source/Novel/vi/1_vi.html").apply {
            parentFile.mkdirs()
            writeText("already portable")
        }

        TranslationsPortableMigrator.run() shouldBe 2
        coVerify(exactly = 1) {
            translations.upsertTranslation(locator, TranslatedChapter(0, 0, "pt-BR", "llm", "<p>ola</p>", -42))
        }
        coVerify(exactly = 1) {
            translations.upsertTmpTranslation(locator, TranslatedChapter(0, 0, "vi", "unknown", "partial text", 0))
        }
        TranslationsPortableMigrator.run() shouldBe 0
        portable.readText() shouldBe "already portable"
    }

    @Test
    fun `failed destination write preserves the legacy file for retry while orphan is discarded`() = runTest {
        val retry = root.resolve("1_en.html").apply { writeText("keep this") }
        val orphan = root.resolve("9_en.html").apply { writeText("orphan") }
        coEvery { chapters.getChapterById(9) } returns null
        coEvery { translations.upsertTranslation(any(), any()) } throws IOException("write failed")

        TranslationsPortableMigrator.run() shouldBe 0
        retry.readText() shouldBe "keep this"
        orphan.exists() shouldBe false

        coEvery { translations.upsertTranslation(any(), any()) } returns Unit
        TranslationsPortableMigrator.run() shouldBe 1
        retry.exists() shouldBe false
    }
}
