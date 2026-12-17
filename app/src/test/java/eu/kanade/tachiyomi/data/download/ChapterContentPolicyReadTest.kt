package eu.kanade.tachiyomi.data.download

import android.content.Context
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStream

class ChapterContentPolicyReadTest {
    private val reader = ChapterContentReader(mockk<Context>(), mockk<DownloadProvider>())

    @Test
    fun `archive typed text reads policy in the same single pass without running or materializing scripts`() {
        val policy = ChapterContentPolicy(
            origin = "https://source.example",
            injectDocumentStartJavaScript = "throw new Error('must never execute in text tools');",
        )
        val wire = ChapterPolicySidecar.encode(listOf(ChapterPolicySidecar.Entry("001.html", policy)))
        val archive = archive("001.html" to "<p>Text</p>", ChapterPolicySidecar.FILE_NAME to wire)

        val content = reader.readExportContentFromArchive(archive, includeImages = false, forExport = false)!!

        assertEquals("<p>Text</p>", content.content)
        assertEquals(policy, content.policy)
        verify(exactly = 1) { archive.forEachEntry(any()) }
        verify(exactly = 0) { archive.getInputStream(any()) }
    }

    @Test
    fun `legacy no-cache marker preserves noCache policy while remaining exportable when ready`() {
        val html = """<meta id="no-cache-marker"><p>Private</p>"""
        val text = reader.readExportContentFromArchive(archive("001.html" to html), false, forExport = false)!!
        assertTrue(text.policy.noCache)
        val exported = reader.readExportContentFromArchive(archive("001.html" to html), false, forExport = true)!!
        assertEquals(html, exported.content)
    }

    @Test
    fun `malformed policy cannot be ignored as legacy archive text`() {
        val archive = archive("001.html" to "text", ChapterPolicySidecar.FILE_NAME to "{}")
        assertThrows<IllegalArgumentException> {
            reader.readExportContentFromArchive(archive, includeImages = false, forExport = false)
        }
    }

    private fun archive(vararg files: Pair<String, String>): ArchiveReader = mockk {
        every { forEachEntry(any()) } answers {
            val visit = firstArg<(ArchiveEntry, InputStream) -> Unit>()
            files.forEach { (name, text) -> visit(ArchiveEntry(name, true), text.byteInputStream()) }
        }
    }
}
