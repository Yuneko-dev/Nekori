package eu.kanade.tachiyomi.ui.reader

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EditedChapterFilesTest {
    @Test
    fun `nonempty edited DOM cannot make an original live producer downloadable`() {
        val original = ChapterContent(html = "", injectDocumentStartJavaScript = "render()")
        val target = ChapterEditTarget("Live", "/live", null, original.policy, original.isDocumentProducer)
        val edits = mapOf(1L to "<p>Edited after the script ran</p>")
        assertThrows<IllegalStateException> { preflightChapterEdits(mapOf(1L to target), edits) }
        val ordinary = target.copy(isDocumentProducer = false)
        assertEquals(ordinary, preflightChapterEdits(mapOf(1L to ordinary), edits).single().first)
    }

    @Test
    fun `replacement accepts a flat single page but rejects extra pages and nested assets`() {
        requireSingleEditableChapterPage(listOf("001.XHTML", "cover.jpg", ChapterPolicySidecar.FILE_NAME))
        for (extra in listOf("002.HTM", "002.xhtml", "images/cover.jpg", "images\\cover.jpg", "001.html")) {
            assertThrows<IllegalStateException> { requireSingleEditableChapterPage(listOf("001.html", extra)) }
        }
    }

    @Test
    fun `four mounted chapters remain editable after the first pages were released`() {
        val targets = (1L..4L).associateWith {
            ChapterEditTarget("Chapter $it", "/$it", null, ChapterContentPolicy(), isDocumentProducer = false)
        }
        val edits = targets.keys.associateWith { "edited $it" }
        val prepared = preflightChapterEdits(targets, edits)
        assertEquals(targets.getValue(1L) to "edited 1", prepared.first())
        assertEquals(4, prepared.size)
    }

    @Test
    fun `missing target or checkpoint chapter rejects the whole batch before publication`() {
        val first = ChapterEditTarget("One", "/1", null, ChapterContentPolicy(), isDocumentProducer = false)
        val last = first.copy(name = "Two", url = "/2", policy = ChapterContentPolicy(state = "checkpoint"))
        val edits = mapOf(1L to "first", 2L to "last")
        assertThrows<IllegalStateException> { preflightChapterEdits(mapOf(1L to first), edits) }
        assertThrows<IllegalStateException> { preflightChapterEdits(mapOf(1L to first, 2L to last), edits) }
    }

    @Test
    fun `non-novel works and non-novel chapters are rejected before edit publication`() {
        val novelTarget = ChapterEditTarget("One", "/1", null, ChapterContentPolicy(type = "novel"), false)
        val edits = mapOf(1L to "<p>Edited</p>")
        for (workType in listOf("mixed", "image", "video")) {
            assertThrows<IllegalStateException> {
                preflightChapterEdits(mapOf(1L to novelTarget), edits, workContentType = workType)
            }
        }
        for (chapterType in listOf("mixed", "image", "video")) {
            val target = novelTarget.copy(policy = ChapterContentPolicy(type = chapterType))
            assertThrows<IllegalStateException> {
                preflightChapterEdits(mapOf(1L to target), edits, workContentType = "novel")
            }
        }
    }

    @Test
    fun `only assets accompany the replacement HTML and policy`() {
        for (name in listOf("001.HTM", "001.html", "old.HTML", "chapter.Xhtml", ChapterPolicySidecar.FILE_NAME)) {
            assertFalse(name.isEditedChapterAsset(), name)
        }
        assertTrue("cover.png".isEditedChapterAsset())
    }

    @Test
    fun `failed publish restores the original zip and never deletes it`() {
        val old = mockk<UniFile> {
            every { name } returns "book.zip"
            every { uri } returns mockk()
            every { renameTo(any()) } returns true
        }
        val directory = mockk<UniFile> {
            every { findFile("book.zip") } returns old
            every { findFile("edit.bak") } returns null
        }
        val stage = mockk<UniFile> { every { renameTo("book.zip") } returns false }

        assertThrows<IllegalStateException> {
            publishEditedChapter(directory, old, stage, "book.zip", "edit.bak")
        }
        verifyOrder {
            old.renameTo("edit.bak")
            stage.renameTo("book.zip")
            old.renameTo("book.zip")
        }
        verify(exactly = 0) { old.delete() }
    }
}
