package mihon.core.archive

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** [length] bytes of [file] from [position], read with positional reads so streams can be read concurrently. */
internal class FileSliceStream(
    private val file: FileChannel,
    private var position: Long,
    length: Long,
) : InputStream() {
    private var remaining = length

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0L) return -1
        val read = file.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), remaining).toInt()), position)
        if (read < 0) return -1
        position += read
        remaining -= read
        return read
    }

    override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
}

/** Fails when the data runs past or ends short of the record's size, or its CRC differs from the record's. */
internal class VerifyingStream(input: InputStream, private val record: ZipEntryRecord) : FilterInputStream(input) {
    private val crc = CRC32()
    private var count = 0L

    override fun read(): Int {
        val byte = super.read()
        if (byte < 0) {
            verifyEnd()
        } else {
            crc.update(byte)
            count(1)
        }
        return byte
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val read = super.read(b, off, len)
        if (read < 0) {
            verifyEnd()
        } else {
            crc.update(b, off, read)
            count(read)
        }
        return read
    }

    override fun skip(n: Long): Long {
        val buffer = ByteArray(8192)
        var skipped = 0L
        while (skipped < n) {
            val read = read(buffer, 0, minOf(buffer.size.toLong(), n - skipped).toInt())
            if (read < 0) break
            skipped += read
        }
        return skipped
    }

    override fun markSupported(): Boolean = false

    private fun count(read: Int) {
        count += read
        if (count > record.size) throw IOException("${record.name} is longer than its ${record.size} bytes")
    }

    private fun verifyEnd() {
        if (count != record.size) throw IOException("${record.name} ended at $count of ${record.size} bytes")
        if (crc.value != record.crc) throw IOException("${record.name} failed its CRC check")
    }
}

/** Raw deflate data; releases its inflater on close, which [InflaterInputStream] leaves to its caller. */
internal class InflatingStream(input: InputStream) : InflaterInputStream(input, Inflater(true), 8192) {
    private var inflaterClosed = false

    override fun close() {
        if (inflaterClosed) return
        inflaterClosed = true
        try {
            super.close()
        } finally {
            inf.end()
        }
    }
}
