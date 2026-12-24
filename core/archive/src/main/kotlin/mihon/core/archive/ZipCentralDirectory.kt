package mihon.core.archive

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException

/** An entry as the central directory of a ZIP archive lists it. */
internal class ZipEntryRecord(
    val name: String,
    val method: Int,
    val crc: Long,
    val compressedSize: Long,
    val size: Long,
    val localHeaderOffset: Long,
    val dataLimit: Long = Long.MAX_VALUE,
)

/**
 * Reads entries of a plain ZIP archive straight from its file, using the sizes and offsets of its central
 * directory. The central directory is the authoritative list, and it carries every entry's sizes even when
 * the local header leaves them to a data descriptor after the data.
 */
internal object ZipCentralDirectory {
    private const val EOCD_SIGNATURE = 0x06054b50
    private const val CENTRAL_SIGNATURE = 0x02014b50
    private const val LOCAL_SIGNATURE = 0x04034b50
    private const val EOCD_SIZE = 22
    private const val CENTRAL_HEADER_SIZE = 46
    private const val LOCAL_HEADER_SIZE = 30
    private const val MAX_COMMENT = 0xFFFF
    private const val SUPPORTED_FLAGS = 0x080E

    /** Largest central directory read into memory; a bigger one is left to the regular lookup. */
    private const val MAX_DIRECTORY_SIZE = 16L * 1024 * 1024
    const val METHOD_STORED = 0
    const val METHOD_DEFLATED = 8

    /** Duplicate or differently decoded names must retain libarchive's ordinary lookup semantics. */
    fun matchesEntries(names: List<String>, records: List<ZipEntryRecord>): Boolean {
        val indexedNames = records.map { it.name }.toSet()
        return indexedNames.size == records.size && names.size == indexedNames.size && names.toSet() == indexedNames
    }

    /**
     * Every entry of the archive in [file], or null when this reader cannot stand in for the regular one:
     * ZIP64, split or encrypted archives, or anything malformed.
     */
    fun read(file: FileChannel): List<ZipEntryRecord>? {
        val fileSize = file.size()
        val tailStart = maxOf(0L, fileSize - EOCD_SIZE - MAX_COMMENT)
        val tail = file.readAt(tailStart, (fileSize - tailStart).toInt()) ?: return null
        val eocdInTail = findEndOfCentralDirectory(tail) ?: return null
        val eocd = tailStart + eocdInTail
        if (eocdInTail >= 20 && tail.getInt(eocdInTail - 20) == 0x07064b50) return null
        val disk = tail.getShort(eocdInTail + 4).toUShort().toInt()
        val cdDisk = tail.getShort(eocdInTail + 6).toUShort().toInt()
        val entriesOnDisk = tail.getShort(eocdInTail + 8).toUShort().toInt()
        val totalEntries = tail.getShort(eocdInTail + 10).toUShort().toInt()
        val cdSize = tail.getInt(eocdInTail + 12).toUInt().toLong()
        val cdOffset = tail.getInt(eocdInTail + 16).toUInt().toLong()
        if (disk != 0 || cdDisk != 0 || entriesOnDisk != totalEntries) return null
        if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) return null
        // Data prepended to the archive shifts every offset the archive records by the same amount.
        val cdStart = eocd - cdSize
        val shift = cdStart - cdOffset
        if (cdStart < 0 || shift < 0 || cdSize > MAX_DIRECTORY_SIZE) return null
        if (cdSize < totalEntries.toLong() * CENTRAL_HEADER_SIZE) return null
        val directory = file.readAt(cdStart, cdSize.toInt()) ?: return null
        val cdEnd = directory.limit()

        val records = ArrayList<ZipEntryRecord>(totalEntries)
        var at = 0
        repeat(totalEntries) {
            if (at + CENTRAL_HEADER_SIZE > cdEnd || directory.getInt(at) != CENTRAL_SIGNATURE) return null
            val flags = directory.getShort(at + 8).toUShort().toInt()
            val method = directory.getShort(at + 10).toUShort().toInt()
            val crc = directory.getInt(at + 16).toUInt().toLong()
            val compressedSize = directory.getInt(at + 20).toUInt().toLong()
            val size = directory.getInt(at + 24).toUInt().toLong()
            val nameLength = directory.getShort(at + 28).toUShort().toInt()
            val extraLength = directory.getShort(at + 30).toUShort().toInt()
            val commentLength = directory.getShort(at + 32).toUShort().toInt()
            val localOffset = directory.getInt(at + 42).toUInt().toLong()
            if (flags and SUPPORTED_FLAGS.inv() != 0 || directory.getShort(at + 34).toInt() != 0) return null
            if (compressedSize == 0xFFFFFFFFL || size == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) return null
            val nameStart = at + CENTRAL_HEADER_SIZE
            val end = nameStart + nameLength + extraLength + commentLength
            if (end > cdEnd || localOffset + shift + LOCAL_HEADER_SIZE > cdStart) return null
            val name = directory.utf8At(nameStart, nameLength) ?: return null
            if (hasUnsupportedExtra(directory, nameStart + nameLength, extraLength)) return null
            records += ZipEntryRecord(name, method, crc, compressedSize, size, localOffset + shift, cdStart)
            at = end
        }
        return records.takeIf { at == cdEnd }
    }

    /**
     * The data of [record] in [file], or null when it cannot be read directly: its local header does not
     * match the central directory, or it uses a compression method other than stored or deflated. The
     * stream throws an [IOException] at the end of data whose length or CRC differs from the record's.
     */
    fun open(file: FileChannel, record: ZipEntryRecord): InputStream? {
        val header = record.localHeaderOffset
        if (header < 0) return null
        val local = file.readAt(header, LOCAL_HEADER_SIZE) ?: return null
        if (local.getInt(0) != LOCAL_SIGNATURE) return null
        val flags = local.getShort(6).toUShort().toInt()
        val method = local.getShort(8).toUShort().toInt()
        val nameLength = local.getShort(26).toUShort().toInt()
        val extraLength = local.getShort(28).toUShort().toInt()
        if (flags and SUPPORTED_FLAGS.inv() != 0 || method != record.method) return null
        val name = file.readAt(header + LOCAL_HEADER_SIZE, nameLength) ?: return null
        if (name.utf8At(0, nameLength) != record.name) return null
        val dataStart = header + LOCAL_HEADER_SIZE + nameLength + extraLength
        if (dataStart > minOf(file.size(), record.dataLimit) - record.compressedSize) return null
        val data = FileSliceStream(file, dataStart, record.compressedSize)
        val stream = when (record.method) {
            METHOD_STORED -> if (record.compressedSize == record.size) data else null
            METHOD_DEFLATED -> InflatingStream(data)
            else -> null
        } ?: return null
        return VerifyingStream(stream, record)
    }

    private fun findEndOfCentralDirectory(buffer: ByteBuffer): Int? {
        val last = buffer.limit() - EOCD_SIZE
        if (last < 0) return null
        for (at in last downTo 0) {
            if (buffer.getInt(at) != EOCD_SIGNATURE) continue
            // The comment must run exactly to the end of the file.
            val commentLength = buffer.getShort(at + 20).toUShort().toInt()
            if (at + EOCD_SIZE + commentLength == buffer.limit()) return at
        }
        return null
    }

    private fun hasUnsupportedExtra(directory: ByteBuffer, start: Int, length: Int): Boolean {
        var at = start
        val end = start + length
        while (at < end) {
            if (at + 4 > end) return true
            val id = directory.getShort(at).toUShort().toInt()
            val size = directory.getShort(at + 2).toUShort().toInt()
            if (id == 1) return true // ZIP64 stays with libarchive even without sentinel sizes.
            at += 4 + size
        }
        return at != end
    }

    /** [length] bytes from [position], little-endian, or null when the file ends first. */
    private fun FileChannel.readAt(position: Long, length: Int): ByteBuffer? {
        val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.hasRemaining()) {
            if (read(buffer, position + buffer.position()) <= 0) return null
        }
        buffer.flip()
        return buffer
    }

    private fun ByteBuffer.bytesAt(index: Int, length: Int): ByteArray {
        val bytes = ByteArray(length)
        val reader = duplicate()
        reader.position(index)
        reader.get(bytes)
        return bytes
    }

    private fun ByteBuffer.utf8At(index: Int, length: Int): String? = try {
        bytesAt(index, length).decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}
