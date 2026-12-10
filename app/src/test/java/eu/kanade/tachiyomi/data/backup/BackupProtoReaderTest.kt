package eu.kanade.tachiyomi.data.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.EOFException

class BackupProtoReaderTest {
    private fun read(bytes: ByteArray, fields: MutableList<Pair<Int, List<Byte>>>) {
        val uri = mockk<Uri>()
        val resolver = mockk<ContentResolver>()
        val context = mockk<Context>()
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } returns bytes.inputStream()
        runBlocking {
            BackupProtoReader(context).read(uri) { number, payload -> fields.add(number to payload.toList()) }
        }
    }

    @Test
    fun `unknown scalar fields keep later backup records aligned`() {
        val fields = mutableListOf<Pair<Int, List<Byte>>>()
        val bytes = byteArrayOf(0x0a, 0, 0x10, 0xac.toByte(), 2, 0x19) +
            ByteArray(8) { 0x0a } + byteArrayOf(0x25) + ByteArray(4) { 0x12 } +
            byteArrayOf(0xaa.toByte(), 6, 2, 42, 43)

        read(bytes, fields)

        assertEquals(listOf(1 to emptyList<Byte>(), 101 to byteArrayOf(42, 43).toList()), fields)
    }

    @Test
    fun `truncated scalar fields cannot be mistaken for a complete backup`() {
        val tails = listOf(byteArrayOf(0x10, 0x80.toByte()), byteArrayOf(0x19) + ByteArray(7), byteArrayOf(0x25, 0))
        for (tail in tails) {
            val fields = mutableListOf<Pair<Int, List<Byte>>>()
            assertThrows(EOFException::class.java) { read(byteArrayOf(0x0a, 0) + tail, fields) }
            assertEquals(listOf(1 to emptyList<Byte>()), fields)
        }
    }
}
