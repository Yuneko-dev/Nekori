package eu.kanade.tachiyomi.data.download

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import mihon.core.archive.novelImageUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ChapterArchiveTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun completeArchiveKeepsPagesPolicyAndImageAndDropsStaleFiles() = fixture { root, stage, archive ->
        File(stage, "old.html").writeText("stale")
        archive.publish(context, root.asUniFile(), "chapter", stage.asUniFile(), 6)
        assertFalse(stage.exists())
        ChapterContentReader(context, context.appGraph.downloadProvider)
            .requireReadableDownload(File(root, "chapter.zip").asUniFile())
        ZipFile(File(root, "chapter.zip")).use { zip ->
            assertEquals(
                setOf("001.html", "002.html", "image_0.png", ChapterPolicySidecar.FILE_NAME),
                zip.entries().toList().map { it.name }.toSet(),
            )
            assertEquals("second", zip.getInputStream(zip.getEntry("002.html")).bufferedReader().readText())
            val sidecar = zip.getInputStream(zip.getEntry(ChapterPolicySidecar.FILE_NAME)).bufferedReader().readText()
            assertEquals(setOf("001.html", "002.html"), ChapterPolicySidecar.decode(sidecar).keys)
        }
    }

    @Test
    fun recoveryRejectsEmptyAndIncompleteArchivesAndAcceptsLegacyImages() = fixture { root, stage, _ ->
        val reader = ChapterContentReader(context, context.appGraph.downloadProvider)
        val file = File(root, "chapter.cbz")
        fun writeArchive(vararg names: String) {
            ZipOutputStream(file.outputStream()).use { zip ->
                names.forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(File(stage, name).readBytes())
                    zip.closeEntry()
                }
            }
        }
        writeArchive()
        assertTrue(runCatching { reader.requireReadableDownload(file.asUniFile()) }.isFailure)
        writeArchive("001.html", "002.html", ChapterPolicySidecar.FILE_NAME)
        val result = runCatching { reader.requireReadableDownload(file.asUniFile()) }
        assertEquals("Missing embedded chapter image", result.exceptionOrNull()?.message)
        for (empty in listOf("002.html", "image_0.png")) {
            val source = File(stage, empty)
            val original = source.readBytes()
            source.writeBytes(byteArrayOf())
            writeArchive("001.html", "002.html", "image_0.png", ChapterPolicySidecar.FILE_NAME)
            val error = runCatching { reader.requireReadableDownload(file.asUniFile()) }.exceptionOrNull()
            assertTrue("Expected recovery rejection for empty $empty", error is IllegalStateException)
            source.writeBytes(original)
        }
        writeArchive("image_0.png")
        reader.requireReadableDownload(file.asUniFile())
    }

    @Test
    fun collisionPreservesStagingAndDestinationThenRetrySucceeds() = fixture { root, stage, archive ->
        val destination = File(root, "chapter.zip").apply { mkdir() }
        val sentinel = File(destination, "keep").apply { writeText("untouched") }
        assertRejected(root, stage, archive)
        assertEquals("untouched", sentinel.readText())
        assertTrue(destination.deleteRecursively())
        archive.publish(context, root.asUniFile(), "chapter", stage.asUniFile(), 0)
        assertTrue(destination.isFile)
        assertFalse(stage.exists())
    }

    @Test
    fun missingPageImageOrPolicyCannotPublishEvenWhenOtherFilesExist() = fixture { root, stage, archive ->
        for (name in listOf("002.html", "image_0.png", ChapterPolicySidecar.FILE_NAME)) {
            val file = File(stage, name)
            val original = file.readBytes()
            assertTrue(file.delete())
            assertRejected(root, stage, archive)
            file.writeBytes(original)
        }
        File(stage, "002.html").writeText("cut")
        assertRejected(root, stage, archive)
        assertTrue(stage.deleteRecursively())
        assertRejected(root, stage, archive)
    }

    @Test
    fun partialDirectoryListingCannotHideAnExpectedFile() = fixture { root, stage, archive ->
        for (missing in listOf("002.html", "image_0.png")) {
            val incomplete = object : File(stage.path) {
                override fun listFiles() = stage.listFiles()!!.filterNot { it.name == missing }.toTypedArray()
            }
            assertRejected(root, incomplete, archive)
            assertTrue(File(stage, missing).isFile)
        }
    }

    @Test
    fun writeFailureKeepsOtherFilesForRetry() = fixture { root, stage, archive ->
        // Lose one source between the directory listing and opening its descriptor for ZipWriter.
        val changing = object : File(stage.path) {
            override fun listFiles() = stage.listFiles()!!.map { file ->
                if (file.name != "002.html") {
                    file
                } else {
                    object : File(file.path) {
                        override fun isFile(): Boolean = file.delete()
                    }
                }
            }.toTypedArray()
        }
        val result = runCatching { archive.publish(context, root.asUniFile(), "chapter", changing.asUniFile(), 0) }
        assertTrue(result.exceptionOrNull().toString(), result.exceptionOrNull() is java.io.FileNotFoundException)
        assertTrue(File(stage, "001.html").isFile)
        assertFalse(File(root, "chapter.zip").exists())
    }

    @Test
    fun failedRenameKeepsCompleteTemporaryZipAndStaging() = fixture { root, stage, archive ->
        // Revoke directory writes after the temporary ZIP descriptor is open, before the real rename.
        val readOnly = object : File(stage.path) {
            override fun listFiles() = stage.listFiles()!!.map { file ->
                object : File(file.path) {
                    override fun isFile(): Boolean {
                        check(root.setWritable(false, false))
                        return file.isFile
                    }
                }
            }.toTypedArray()
        }
        try {
            assertRejected(root, readOnly, archive)
            ZipFile(File(root, "chapter.zip_tmp")).use { assertEquals(4, it.size()) }
            assertTrue(File(stage, "001.html").isFile)
        } finally {
            check(root.setWritable(true, true))
        }
    }

    private suspend fun assertRejected(root: File, stage: File, archive: ChapterArchive) {
        val existed = stage.exists()
        val result = runCatching { archive.publish(context, root.asUniFile(), "chapter", stage.asUniFile(), 0) }
        assertTrue(result.exceptionOrNull().toString(), result.exceptionOrNull() is IllegalStateException)
        assertEquals(existed, stage.exists())
        assertFalse(File(root, "chapter.zip").isFile)
    }

    private fun File.asUniFile() = checkNotNull(UniFile.fromFile(this))

    private fun fixture(test: suspend (File, File, ChapterArchive) -> Unit) = runBlocking {
        val root = File(context.cacheDir, "archive-test-${UUID.randomUUID()}")
        val stage = File(root, "chapter_tmp")
        check(stage.mkdirs())
        try {
            val archive = ChapterArchive()
            val policy = ChapterContentPolicy(type = "mixed")
            val first = """<img src="${novelImageUrl("image_0.png")}">"""
            for ((name, text) in mapOf("001.html" to first, "002.html" to "second")) {
                File(stage, name).writeText(text)
                archive.addPage(name, text.length, policy)
            }
            File(stage, "image_0.png").writeBytes(byteArrayOf(1, 2, 3))
            archive.record("image_0.png", 3)
            archive.writePolicy(stage.asUniFile(), 2)
            test(root, stage, archive)
        } finally {
            root.deleteRecursively()
        }
    }
}
