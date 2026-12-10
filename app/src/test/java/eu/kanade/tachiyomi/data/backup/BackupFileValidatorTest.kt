package eu.kanade.tachiyomi.data.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.Source
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.JS_SOURCE_MARKER
import tachiyomi.domain.source.service.SourceManager
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.zip.GZIPOutputStream

class BackupFileValidatorTest {
    private val context = mockk<Context>()
    private val resolver = mockk<ContentResolver>()
    private val uri = mockk<Uri>()
    private val sources = mockk<SourceManager>()
    private val trackers = mockk<TrackerManager>()
    private val validator = BackupFileValidator(context, sources, trackers, ProtoBuf)

    private fun provide(bytes: ByteArray) {
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } answers { bytes.inputStream() }
    }

    @Test
    fun `raw and compressed backups report only dependencies of novels`() = runBlocking {
        fun entry(source: Long, novel: Boolean, vararg ids: Int) = BackupManga(
            source = source,
            url = "/$source",
            isNovel = novel,
            tracking = ids.map { BackupTracking(syncId = it, libraryId = 1) },
        )

        val backup = Backup(
            backupManga = listOf(entry(1, true, 11, 12), entry(2, true, 11, 13), entry(3, false, 14), entry(4, true)),
            backupSources = listOf(
                BackupSource("Zulu", 1),
                BackupSource("2", 2),
                BackupSource("Manga only", 3),
                BackupSource("Installed", 4),
                BackupSource("Unused", 5),
            ),
        )
        every { sources.get(1) } returns null
        every { sources.get(2) } returns null
        val stub = mockk<Source>()
        every { stub.toString() } returns "Alpha$JS_SOURCE_MARKER"
        every { sources.getOrStub(2) } returns stub
        every { sources.get(4) } returns mockk()
        every { trackers.get(11) } returns mockk {
            every { isLoggedIn } returns false
            every { name } returns "Signed out"
        }
        every { trackers.get(12) } returns mockk { every { isLoggedIn } returns true }
        every { trackers.get(13) } returns null

        val raw = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)
        val compressed = ByteArrayOutputStream().also { GZIPOutputStream(it).use { gzip -> gzip.write(raw) } }
        for (payload in listOf(raw, compressed.toByteArray())) {
            provide(payload)
            assertEquals(
                BackupFileValidator.Results(listOf("Alpha", "Zulu"), listOf("Signed out")),
                validator.validate(uri),
            )
        }
        verify(exactly = 0) { trackers.get(14) }
    }

    @Test
    fun `truncated record after a valid source fails validation instead of returning partial results`() {
        val valid = Backup(backupManga = emptyList(), backupSources = listOf(BackupSource("Source", 1)))
        provide(ProtoBuf.encodeToByteArray(Backup.serializer(), valid) + byteArrayOf(0x0a, 0x03, 0x08))

        val failure = assertThrows(IllegalStateException::class.java) { runBlocking { validator.validate(uri) } }
        assertInstanceOf(EOFException::class.java, failure.cause)
    }
}
