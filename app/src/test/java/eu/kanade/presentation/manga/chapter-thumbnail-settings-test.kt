@file:Suppress("ktlint:standard:filename")

package eu.kanade.presentation.manga

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository

class ChapterThumbnailSettingsTest {
    @Test
    fun `thumbnail toggle and display-both mode occupy independent bits`() = runBlocking {
        var current = Manga.create().copy(chapterFlags = Manga.CHAPTER_DISPLAY_BOTH or Manga.CHAPTER_SORT_DESC)
        val repository = mockk<MangaRepository>()
        coEvery { repository.update(any()) } coAnswers {
            current = current.copy(chapterFlags = firstArg<MangaUpdate>().chapterFlags!!)
            true
        }
        val flags = SetMangaChapterFlags(repository)
        flags.awaitSetChapterThumbnail(current, Manga.CHAPTER_THUMBNAIL_MASK)
        assertTrue(current.showChapterThumbnail)
        assertEquals(Manga.CHAPTER_DISPLAY_BOTH, current.displayMode)
        assertTrue(current.sortDescending())
        flags.awaitSetDisplayMode(current, Manga.CHAPTER_DISPLAY_NUMBER)
        assertTrue(current.showChapterThumbnail)
        flags.awaitSetChapterThumbnail(current, 0)
        assertFalse(current.showChapterThumbnail)
        assertEquals(Manga.CHAPTER_DISPLAY_NUMBER, current.displayMode)
    }

    @Test
    fun `chapter defaults save thumbnail visibility independently of name and number display`() {
        val preferences = LibraryPreferences(InMemoryPreferenceStore())
        assertEquals(0L, preferences.displayChapterThumbnail.get())
        preferences.setChapterSettingsDefault(
            Manga.create().copy(chapterFlags = Manga.CHAPTER_DISPLAY_BOTH or Manga.CHAPTER_THUMBNAIL_MASK),
        )
        assertEquals(Manga.CHAPTER_DISPLAY_BOTH, preferences.displayChapterByNameOrNumber.get())
        assertEquals(Manga.CHAPTER_THUMBNAIL_MASK, preferences.displayChapterThumbnail.get())
        preferences.setChapterSettingsDefault(Manga.create())
        assertEquals(0L, preferences.displayChapterThumbnail.get())
    }
}
