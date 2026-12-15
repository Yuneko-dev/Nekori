package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import tachiyomi.domain.source.model.JS_SOURCE_MARKER
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class BackupFileValidator(
    private val context: Context,

    private val sourceManager: SourceManager = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
    private val parser: ProtoBuf = Injekt.get(),
) {

    /**
     * Checks for critical backup file data.
     *
     * @return List of missing sources or missing trackers.
     */
    suspend fun validate(uri: Uri): Results {
        val backupSources = mutableListOf<BackupSource>()
        val novelSourceIds = mutableSetOf<Long>()
        val trackerIds = mutableSetOf<Long>()
        val reader = BackupProtoReader(context)
        try {
            reader.read(uri) { fieldNumber, data ->
                when (fieldNumber) {
                    1 -> {
                        val migrated = BackupProtoMigration.migrateManga(data)
                        val manga = parser.decodeFromByteArray(ValidationManga.serializer(), migrated)
                        if (manga.isNovel) {
                            novelSourceIds += manga.source
                            manga.tracking.forEach { trackerIds.add(it.syncId.toLong()) }
                        }
                    }
                    101 -> {
                        val source = parser.decodeFromByteArray(BackupSource.serializer(), data)
                        backupSources.add(source)
                    }
                }
            }
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }

        val sources = backupSources
            .filter { it.sourceId in novelSourceIds }
            .associate { it.sourceId to it.name }
        val missingSources = sources
            .filterKeys { sourceManager.get(it) == null }
            .map { (id, name) ->
                if (name.isBlank() || name.toLongOrNull() != null) {
                    sourceManager.getOrStub(id).toString().removeSuffix(JS_SOURCE_MARKER)
                } else {
                    name
                }
            }
            .distinct()
            .sorted()

        val missingTrackers = trackerIds
            .mapNotNull { trackerManager.get(it) }
            .filter { !it.isLoggedIn }
            .map { it.name }
            .sorted()

        return Results(missingSources, missingTrackers)
    }

    data class Results(
        val missingSources: List<String>,
        val missingTrackers: List<String>,
    )

    // Only the fields validation reads, so decoding skips the rest of each entry
    @Serializable
    private class ValidationManga(
        @ProtoNumber(1) val source: Long = 0L,
        @ProtoNumber(18) val tracking: List<BackupTracking> = emptyList(),
        @ProtoNumber(8000) val isNovel: Boolean = false,
    )
}
