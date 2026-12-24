package mihon.core.archive

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipCentralDirectoryValidationTest {
    @TempDir
    lateinit var dir: Path

    private val data = "chapter text".repeat(100).toByteArray()

    private fun zip(name: String = "a.txt"): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry(name))
            it.write(data)
            it.closeEntry()
        }
    }.toByteArray()

    private fun <T> withFile(bytes: ByteArray, block: (FileChannel) -> T): T =
        FileChannel.open(Files.write(Files.createTempFile(dir, "archive", ".zip"), bytes)).use(block)

    private fun ByteArray.buffer() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteArray.central(): Int = (size - 22 downTo 0).first { buffer().getInt(it) == 0x02014b50 }

    @Test
    fun `index requires exactly the native listing and no duplicate names`() {
        val record = ZipEntryRecord("a.txt", 0, 0, 0, 0, 0)
        val other = ZipEntryRecord("b.txt", 0, 0, 0, 0, 0)
        assertTrue(ZipCentralDirectory.matchesEntries(listOf("b.txt", "a.txt"), listOf(record, other)))
        assertFalse(ZipCentralDirectory.matchesEntries(listOf("a.txt"), listOf(record, record)))
        assertFalse(ZipCentralDirectory.matchesEntries(listOf("a.txt", "a.txt"), listOf(record, other)))
        assertFalse(ZipCentralDirectory.matchesEntries(listOf("a.txt", "b.txt"), listOf(record)))
        assertFalse(ZipCentralDirectory.matchesEntries(listOf("a.txt/"), listOf(record)))
    }

    @Test
    fun `raw names and concurrent positional streams remain independent`() {
        val name = " //Book+100%/ chương #1.xhtml"
        withFile(zip(name)) { file ->
            val record = ZipCentralDirectory.read(file)!!.single()
            assertTrue(record.name == name)
            ZipCentralDirectory.open(file, record)!!.use { first ->
                ZipCentralDirectory.open(file, record)!!.use { second ->
                    assertTrue(first.read() == data[0].toInt())
                    assertArrayEquals(data, second.readBytes())
                    assertArrayEquals(data.copyOfRange(1, data.size), first.readBytes())
                }
            }
            assertTrue(file.isOpen)
        }
    }

    @Test
    fun `split archives and ZIP64 sentinel values fall back`() {
        for (offset in listOf(4, 6, 8, 10)) {
            val bytes = zip()
            bytes.buffer().putShort(bytes.size - 22 + offset, 0xFFFF.toShort())
            withFile(bytes) { assertNull(ZipCentralDirectory.read(it)) }
        }
        val bytes = zip()
        bytes.buffer().putShort(bytes.central() + 34, 1)
        withFile(bytes) { assertNull(ZipCentralDirectory.read(it)) }
        for (offset in listOf(20, 24, 42)) {
            val sentinel = zip()
            sentinel.buffer().putInt(sentinel.central() + offset, -1)
            withFile(sentinel) { assertNull(ZipCentralDirectory.read(it)) }
        }
    }

    @Test
    fun `invalid filename encoding falls back`() {
        val bytes = zip()
        bytes[bytes.central() + 46] = 0xFF.toByte()
        withFile(bytes) { assertNull(ZipCentralDirectory.read(it)) }
    }

    @Test
    fun `ZIP64 and malformed directory extras fall back without sentinel sizes`() {
        val original = zip()
        val central = original.central()
        val insertAt = central + 46 + "a.txt".length
        for (extra in listOf(byteArrayOf(1, 0, 0, 0), byteArrayOf(2, 0, 9, 0))) {
            val bytes = original.copyOfRange(0, insertAt) + extra + original.copyOfRange(insertAt, original.size)
            val buffer = bytes.buffer()
            buffer.putShort(central + 30, extra.size.toShort())
            val eocd = bytes.size - 22
            buffer.putInt(eocd + 12, buffer.getInt(eocd + 12) + extra.size)
            withFile(bytes) { assertNull(ZipCentralDirectory.read(it)) }
        }
    }

    @Test
    fun `unsupported methods and mismatched or encrypted local headers fall back`() {
        for (offset in listOf(6, 8)) {
            val bytes = zip()
            val record = withFile(bytes) { ZipCentralDirectory.read(it)!!.single() }
            bytes.buffer().putShort(offset, 1)
            withFile(bytes) { assertNull(ZipCentralDirectory.open(it, record)) }
        }
        val bytes = zip()
        bytes.buffer().putShort(8, 12)
        bytes.buffer().putShort(bytes.central() + 10, 12)
        withFile(bytes) { file ->
            assertNull(ZipCentralDirectory.open(file, ZipCentralDirectory.read(file)!!.single()))
        }
    }

    @Test
    fun `entry data may not overlap the central directory`() {
        val bytes = zip()
        bytes.buffer().putInt(bytes.central() + 20, bytes.size)
        withFile(bytes) { file ->
            assertNull(ZipCentralDirectory.open(file, ZipCentralDirectory.read(file)!!.single()))
        }
    }

    @Test
    fun `truncated deflate and skipped corrupt data fail verification`() {
        val bytes = zip()
        withFile(bytes) { file ->
            val record = ZipCentralDirectory.read(file)!!.single()
            val truncated =
                ZipEntryRecord(record.name, record.method, record.crc, 1, record.size, record.localHeaderOffset)
            assertThrows<IOException> { ZipCentralDirectory.open(file, truncated)!!.use { it.readBytes() } }
            val wrongCrc =
                ZipEntryRecord(
                    record.name,
                    record.method,
                    0,
                    record.compressedSize,
                    record.size,
                    record.localHeaderOffset,
                )
            assertThrows<IOException> { ZipCentralDirectory.open(file, wrongCrc)!!.use { it.skip(Long.MAX_VALUE) } }
        }
    }
}
