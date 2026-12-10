package tachiyomi.core.metadata.comicinfo

import eu.kanade.tachiyomi.source.model.SManga
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ComicInfoTest {
    @Test
    fun `series metadata round trips while credits and classifications retain first seen order`() {
        val source = SManga.create().apply {
            title = "Series"
            description = "Synopsis"
            author = "Writer"
            artist = "A, B"
            genre = "Mystery"
            status = SManga.ON_HIATUS
        }
        val metadata = source.getComicInfo().copy(
            title = ComicInfo.Title("Issue title"),
            inker = ComicInfo.Inker("B, C"),
            colorist = ComicInfo.Colorist("C"),
            letterer = ComicInfo.Letterer("D"),
            coverArtist = ComicInfo.CoverArtist("A"),
            tags = ComicInfo.Tags("Mystery"),
            categories = ComicInfo.CategoriesTachiyomi(" Classics "),
        )
        assertEquals("On hiatus", metadata.publishingStatus?.value)
        val restored = SManga.create().apply { copyFromComicInfo(metadata) }
        assertEquals("Series", restored.title)
        assertEquals("Synopsis", restored.description)
        assertEquals("Writer", restored.author)
        assertEquals("A, B, C, D", restored.artist)
        assertEquals("Mystery, Classics", restored.genre)
        assertEquals(SManga.ON_HIATUS, restored.status)
    }

    @Test
    fun `sparse metadata preserves existing descriptions and credits but resets absent status`() {
        val sparse = SManga.create().apply { title = "Unused" }.getComicInfo()
            .copy(series = null, publishingStatus = null)
        val target = SManga.create().apply {
            title = "Existing"
            author = "Author"
            description = "Description"
            genre = "Genre"
            artist = "Artist"
            status = SManga.COMPLETED
        }
        target.copyFromComicInfo(sparse)
        assertEquals("Existing", target.title)
        assertEquals("Author", target.author)
        assertEquals("Description", target.description)
        assertEquals("Genre", target.genre)
        assertEquals("Artist", target.artist)
        assertEquals(SManga.UNKNOWN, target.status)
    }

    @Test
    fun `unrecognized status falls back to Unknown in both formats`() {
        assertEquals("Unknown", ComicInfoPublishingStatus.toComicInfoValue(999))
        assertEquals(SManga.UNKNOWN, ComicInfoPublishingStatus.toSMangaValue("Unlisted"))
    }
}
