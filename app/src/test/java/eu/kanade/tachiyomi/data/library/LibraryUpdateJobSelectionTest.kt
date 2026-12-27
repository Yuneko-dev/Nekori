package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import androidx.work.workDataOf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import java.util.zip.CRC32

class LibraryUpdateJobSelectionTest {
    @TempDir
    lateinit var cacheDir: File

    private val workId = UUID.randomUUID()
    private val ids = LongArray(501) { Long.MAX_VALUE - it }

    @Test
    fun `only absent selectors mean general and explicit empty stays selected`() {
        assertEquals(LibraryUpdateSelection.General, read(Data.EMPTY))
        for (size in listOf(0, 2, 500, 501)) {
            val selected = ids.copyOf(size)
            val input = Data.Builder().apply {
                LibraryUpdateSelection.write(this, cacheDir, workId, selected)
            }.build()
            repeat(2) {
                val replay = Data.fromByteArray(input.toByteArray())
                assertArrayEquals(selected, (read(replay) as LibraryUpdateSelection.Selected).ids)
            }
        }
    }

    @Test
    fun `wrong type conflicting keys and incomplete metadata fail closed`() {
        val input = spill()
        val path = requireNotNull(input.getString("ids_file"))
        listOf(
            workDataOf("manga_ids" to "1,2"),
            workDataOf("manga_ids" to intArrayOf(1, 2)),
            workDataOf("manga_ids" to intArrayOf()),
            workDataOf("ids_file" to 4L),
            workDataOf("ids_file" to path),
            workDataOf("ids_count" to 501),
            Data.Builder().putAll(input).putLongArray("manga_ids", longArrayOf(1)).build(),
            Data.Builder().putAll(input).putInt("ids_count", 502).build(),
            Data.Builder().putAll(input).putString("ids_checksum", "bad").build(),
        ).forEach { assertEquals(LibraryUpdateSelection.Invalid, read(it)) }
        assertEquals(LibraryUpdateSelection.Invalid, LibraryUpdateSelection.read(input, cacheDir, UUID.randomUUID()))
        assertTrue(File(path).isFile)
    }

    @Test
    fun `missing truncated and tampered file never becomes a smaller selection`() {
        val input = spill()
        val file = File(requireNotNull(input.getString("ids_file")))
        val original = file.readText()
        val corruptions = listOf("", original.dropLast(1), original.substringBeforeLast(','), "1" + original.drop(1))
        for (replacement in corruptions) {
            file.writeText(replacement)
            assertEquals(LibraryUpdateSelection.Invalid, read(input))
        }
        assertTrue(file.delete())
        assertEquals(LibraryUpdateSelection.Invalid, read(input))
    }

    @Test
    fun `malformed token fails even with matching count and checksum`() {
        val input = spill()
        val file = File(requireNotNull(input.getString("ids_file")))
        for (token in listOf("broken", "", "9223372036854775808", " 12")) {
            file.writeText(ids.joinToString(",").replace(ids[1].toString(), token))
            val checksum = CRC32().apply { update(file.readBytes()) }.value
            val matching = Data.Builder().putAll(input).putLong("ids_checksum", checksum).build()
            assertEquals(LibraryUpdateSelection.Invalid, read(matching))
        }
    }

    private fun spill(): Data = Data.Builder().apply {
        LibraryUpdateSelection.write(this, cacheDir, workId, ids)
    }.build()

    private fun read(input: Data) = LibraryUpdateSelection.read(input, cacheDir, workId)
}
