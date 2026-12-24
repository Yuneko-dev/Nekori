package mihon.core.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import me.zhanghai.android.libarchive.ArchiveException
import java.io.Closeable
import java.io.InputStream
import java.nio.channels.FileChannel

/** [indexEntries] is useful only when repeatedly reading entries during one bounded scan. */
class ArchiveReader(pfd: ParcelFileDescriptor, indexEntries: Boolean = false) : Closeable {
    private val size = pfd.statSize
    private val address = Os.mmap(0, size, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, pfd.fileDescriptor, 0)
    private val indexedFile: FileChannel?
    private val index: Map<String, ZipEntryRecord>?
    private var closed = false

    init {
        var channel: FileChannel? = null
        var recordsByName: Map<String, ZipEntryRecord>? = null
        try {
            val records = if (indexEntries) {
                channel = ParcelFileDescriptor.AutoCloseInputStream(pfd.dup()).channel
                ZipCentralDirectory.read(channel)?.takeIf { records ->
                    useEntries { entries ->
                        ZipCentralDirectory.matchesEntries(entries.map { it.name }.toList(), records)
                    }
                }
            } else {
                null
            }
            recordsByName = records?.associateBy { it.name }
            if (recordsByName == null) {
                channel?.close()
                channel = null
            }
        } catch (error: Throwable) {
            try {
                channel?.close()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
            }
            channel = null
            recordsByName = null
            if (error !is Exception) {
                Os.munmap(address, size)
                throw error
            }
        }
        index = recordsByName
        indexedFile = channel
    }

    fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T = ArchiveInputStream(address, size).use {
        block(generateSequence { it.getNextEntry() })
    }

    /** Visits every entry with the same archive stream. The callback must not close [InputStream]. */
    fun forEachEntry(block: (ArchiveEntry, InputStream) -> Unit) = ArchiveInputStream(address, size).use { archive ->
        generateSequence { archive.getNextEntry() }.forEach { block(it, archive) }
    }

    fun getInputStream(entryName: String): InputStream? {
        index?.let { records ->
            val record = records[entryName] ?: return null
            ZipCentralDirectory.open(indexedFile!!, record)?.let { return it }
        }
        val archive = ArchiveInputStream(address, size)
        try {
            while (true) {
                val entry = archive.getNextEntry() ?: break
                if (entry.name == entryName) {
                    return archive
                }
            }
        } catch (e: ArchiveException) {
            archive.close()
            throw e
        }
        archive.close()
        return null
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        try {
            Os.munmap(address, size)
        } finally {
            indexedFile?.close()
        }
    }
}

/** Reads a SAF descriptor directly, preserving native ZIP seeking without reopening a filesystem path. */
suspend fun forEachArchiveEntry(pfd: ParcelFileDescriptor, block: suspend (ArchiveEntry, InputStream) -> Unit) {
    ArchiveInputStream(pfd.fd).use { archive ->
        var entry = archive.getNextEntry()
        while (entry != null) {
            block(entry, archive)
            entry = archive.getNextEntry()
        }
    }
}
