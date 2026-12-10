package eu.kanade.presentation.library.components

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class MassImportFileJoinTest {
    @TempDir
    lateinit var cache: File

    private fun context() = mockk<Context> {
        every { cacheDir } returns cache
    }

    @Test
    fun `staged batches without trailing newlines stay separate and typed paths come last`() {
        val first = cache.resolve("b.txt").apply { writeText("/夜//1#p") }
        val second = cache.resolve("a.txt").apply { writeText("/2/") }

        val joined = joinUrlFiles(context(), listOf(first, second), "/3?a=1")

        assertEquals(listOf("/夜//1#p", "/2/", "/3?a=1"), joined.readLines())
        assertFalse(first.exists())
        assertFalse(second.exists())
    }

    @Test
    fun `unreadable batch preserves other inputs for retry and discards partial output`() {
        val first = cache.resolve("b.txt").apply { writeText("/one") }
        val missing = cache.resolve("missing")
        val last = cache.resolve("last").apply { writeText("/three") }
        val inputs = listOf(first, missing, last)
        val context = context()

        assertThrows(IOException::class.java) { joinUrlFiles(context, inputs, null) }
        assertEquals(setOf(first, last), cache.listFiles()!!.toSet())

        missing.writeText("/two")
        assertEquals(listOf("/one", "/two", "/three"), joinUrlFiles(context, inputs, "  ").readLines())
    }
}
