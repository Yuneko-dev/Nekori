package eu.kanade.tachiyomi.data.cache

import android.content.ContextWrapper
import android.text.format.Formatter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jakewharton.disklrucache.DiskLruCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ChapterCacheDeviceTest {

    @Test
    fun reportsSizeAndClearsExistingLegacyEntryWithoutRemovingJournal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yuneko.nekori.dev.upstreamqa")
        val root = File(context.cacheDir, "chapter-cache-test-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val directory = File(root, "chapter_disk_cache")
            DiskLruCache.open(directory, 1, 1, 1024L * 1024).use { disk ->
                val editor = requireNotNull(disk.edit("legacy"))
                editor.newOutputStream(0).use { it.write(ByteArray(4096)) }
                editor.commit()
            }

            val cache = ChapterCache(
                object : ContextWrapper(context) {
                    override fun getCacheDir() = root
                },
            )
            val before = cache.readableSize
            val bytes = directory.listFiles().orEmpty().sumOf { it.length() }
            assertEquals(Formatter.formatFileSize(context, bytes), before)
            assertEquals(1, cache.clear())
            assertFalse(File(directory, "legacy.0").exists())
            assertTrue(File(directory, "journal").isFile)
            assertEquals(Formatter.formatFileSize(context, File(directory, "journal").length()), cache.readableSize)
            assertEquals(0, cache.clear())
        } finally {
            root.deleteRecursively()
        }
    }
}
