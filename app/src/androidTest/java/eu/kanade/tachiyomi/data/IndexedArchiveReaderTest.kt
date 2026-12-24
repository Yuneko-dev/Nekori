package eu.kanade.tachiyomi.data

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import mihon.core.archive.ArchiveReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class IndexedArchiveReaderTest {
    @Test
    fun indexedDescriptorsSurviveOriginalCloseAndParallelReadsMatchLibarchive() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("indexed-archive-", ".epub", context.cacheDir)
        val entries = mapOf(
            "OEBPS/one.xhtml" to "<p>${"first chapter ".repeat(2000)}</p>",
            "OEBPS/two.xhtml" to "<p>${"second chapter ".repeat(2000)}</p>",
        )
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (name, text) ->
                    // Omitting sizes makes ZipOutputStream write deflate data descriptors.
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
            assertTrue(file.readBytes()[6].toInt() and 8 != 0)
            assertEquals(0, descriptorsFor(file))
            open(file, indexed = false).use { ordinary ->
                open(file, indexed = true).use { indexed ->
                    // Both original PFDs are closed; only the index's duplicate remains open.
                    assertEquals(1, descriptorsFor(file))
                    indexed.getInputStream(entries.keys.first())!!.use {
                        assertEquals("VerifyingStream", it.javaClass.simpleName)
                    }
                    coroutineScope {
                        (0 until 32).map { index ->
                            async(Dispatchers.IO) {
                                val name = entries.keys.elementAt(index % entries.size)
                                val expected = entries.getValue(name)
                                assertEquals(
                                    expected,
                                    ordinary.getInputStream(name)!!.bufferedReader().use {
                                        it.readText()
                                    },
                                )
                                assertEquals(
                                    expected,
                                    indexed.getInputStream(name)!!.bufferedReader().use {
                                        it.readText()
                                    },
                                )
                            }
                        }.awaitAll()
                    }
                }
                assertEquals(0, descriptorsFor(file))
            }
            assertEquals(0, descriptorsFor(file))
        } finally {
            file.delete()
        }
    }

    private fun open(file: File, indexed: Boolean): ArchiveReader =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            ArchiveReader(it, indexEntries = indexed)
        }

    private fun descriptorsFor(file: File): Int = File("/proc/self/fd").listFiles()!!.count {
        runCatching { Os.readlink(it.path) }.getOrNull() == file.canonicalPath
    }
}
