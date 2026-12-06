package eu.kanade.tachiyomi.data.massimport

import eu.kanade.domain.manga.interactor.MassImport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MassImportInputRecordsTest {

    @Test
    fun `missing work data marker keeps the legacy file tokenizer`() {
        val format = MassImportJob.workerFileFormat(tokenRecords = false)
        assertEquals(MassImportJob.Companion.InputFormat.LegacyWorkFile, format)
        assertEquals(
            listOf("https://example.com/novel/a", "b"),
            MassImportJob.inputRecords(sequenceOf("https://example.com/novel/a,b"), format).toList(),
        )
    }

    @Test
    fun `explicit record marker preserves token bytes through file staging`(@TempDir tempDir: File) {
        val input = "https://example.com/novel/a,b"
        val file = File(tempDir, "mass-import-records.txt")
        assertFalse(file.exists())
        try {
            val format = MassImportJob.workerFileFormat(tokenRecords = true)
            val staged = MassImportJob.stageRecordFile(file, sequenceOf(input), format)
            assertEquals(1, staged.total)
            assertEquals(listOf(input), staged.preview)
            assertEquals(input, file.readText().trim())
        } finally {
            assertTrue(file.delete() || !file.exists())
        }
    }

    @Test
    fun `raw extractor requires quotes to disambiguate a path comma`() {
        assertEquals(
            listOf("https://example.com/novel/a"),
            MassImport.urlTokens("https://example.com/novel/a,b"),
        )
        assertEquals(
            listOf("https://example.com/novel/a,b"),
            MassImport.urlTokens("\"https://example.com/novel/a,b\""),
        )
    }

    @Test
    fun `resume remains a resume when its overlap offset is zero`() {
        assertEquals(true, MassImportJob.isResumeRequest(explicit = false, resumeOffset = 0, persistedProgress = 1))
        assertEquals(true, MassImportJob.isResumeRequest(explicit = true, resumeOffset = 0, persistedProgress = 0))
        assertEquals(false, MassImportJob.isResumeRequest(explicit = false, resumeOffset = 0, persistedProgress = 0))
    }
}
