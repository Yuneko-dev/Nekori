package eu.kanade.domain.manga.interactor

import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.model.SourceMetadata

class MassImportSourceMetadataTest {
    @Test
    fun `mass import mapper preserves source metadata and raw identity`() = runBlocking {
        val memo = SourceMetadata.mergeWork(
            JsonObject(emptyMap()),
            SourceMetadata.Work(authors = listOf("A, B", "A, B"), contentType = "mixed", ratingOutOfFive = 0.0),
        )
        val parsed = SManga.create().apply {
            url = " //raw//work/#tail/ "
            title = "Title"
            this.memo = memo
        }
        val source = mockk<CatalogueSource> {
            every { id } returns 991L
            every { isNovelSource } returns true
            coEvery { getMangaUpdate(any(), any(), true, false) } returns SMangaUpdate(parsed, emptyList())
        }
        val repository = mockk<MangaRepository> {
            coEvery { insertNetworkManga(any()) } answers { firstArg<List<Manga>>() }
        }
        val importer = MassImport(mockk(), NetworkToLocalManga(repository), repository, mockk())
        val saved = importer.resolveMangaUrl("https://example.org/pasted/", "/pasted/", source)
        assertEquals(parsed.url, saved.url)
        assertEquals(memo, saved.memo)
        coVerify(exactly = 1) {
            repository.insertNetworkManga(match { it.single().url == parsed.url && it.single().memo == memo })
        }
    }
}
