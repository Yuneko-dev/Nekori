package tachiyomi.source.local

import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class LocalNovelEntryRefTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `exact file and directory targets are accepted`(directory: Boolean) {
        val entry = entry("Story.epub", directory)

        assertSame(entry, findLocalNovelEntryToDelete(LocalNovelEntryRef("Story.epub", directory), listOf(entry)))
    }

    @Test
    fun `missing directory never resolves its same-stem file`() {
        assertNull(
            findLocalNovelEntryToDelete(
                LocalNovelEntryRef("Story", true),
                listOf(entry("Story.epub", false)),
            ),
        )
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `kind mismatch is rejected in both directions`(directory: Boolean) {
        assertNull(
            findLocalNovelEntryToDelete(
                LocalNovelEntryRef("Story.epub", directory),
                listOf(entry("Story.epub", !directory)),
            ),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = [" Story #1 + 100%.epub ", "小説.epub", "Story\\part.epub", "Story#fragment.epub"])
    fun `raw names are neither normalized nor decoded`(name: String) {
        val entry = entry(name, false)

        assertSame(entry, findLocalNovelEntryToDelete(LocalNovelEntryRef(name, false), listOf(entry)))
        assertNull(findLocalNovelEntryToDelete(LocalNovelEntryRef("story.epub", false), listOf(entry)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", ".", "..", "Story/Chapter.epub", "../Story.epub", "/Story.epub", "Story\u0000.epub"])
    fun `non-child names are rejected even if a provider lists them`(name: String) {
        assertNull(findLocalNovelEntryToDelete(LocalNovelEntryRef(name, false), listOf(entry(name, false))))
    }

    @Test
    fun `ambiguous provider names and unknown kinds fail closed`() {
        assertNull(
            findLocalNovelEntryToDelete(
                LocalNovelEntryRef("Story.epub", false),
                listOf(entry("Story.epub", false), entry("Story.epub", false)),
            ),
        )
        val unknown = mockk<UniFile> {
            every { name } returns "Story.epub"
            every { isFile } returns false
            every { isDirectory } returns false
        }
        assertNull(findLocalNovelEntryToDelete(LocalNovelEntryRef("Story.epub", false), listOf(unknown)))
    }

    private fun entry(rawName: String, directory: Boolean): UniFile = mockk {
        every { name } returns rawName
        every { isDirectory } returns directory
        every { isFile } returns !directory
    }
}
