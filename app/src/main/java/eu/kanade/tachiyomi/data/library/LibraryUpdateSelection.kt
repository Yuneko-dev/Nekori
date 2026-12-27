package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import androidx.work.Operation
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.flow.first
import tachiyomi.core.common.util.lang.launchIO
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.zip.CRC32

internal sealed interface LibraryUpdateSelection {
    data object General : LibraryUpdateSelection
    data object Invalid : LibraryUpdateSelection
    class Selected(val ids: LongArray) : LibraryUpdateSelection

    companion object {
        private const val INLINE_LIMIT = 500
        private const val KEY_IDS = "manga_ids"
        private const val KEY_FILE = "ids_file"
        private const val KEY_COUNT = "ids_count"
        private const val KEY_CHECKSUM = "ids_checksum"

        private fun file(cacheDir: File, workId: UUID) = File(cacheDir, "update_job_ids_$workId.txt")

        fun write(builder: Data.Builder, cacheDir: File, workId: UUID, ids: LongArray): File? {
            if (ids.size <= INLINE_LIMIT) {
                builder.putLongArray(KEY_IDS, ids)
                return null
            }

            val bytes = ids.joinToString(",").encodeToByteArray()
            val file = file(cacheDir, workId)
            if (!file.createNewFile()) throw IOException("Cannot create library selection")
            try {
                file.writeBytes(bytes)
                builder.putString(KEY_FILE, file.absolutePath)
                    .putInt(KEY_COUNT, ids.size)
                    .putLong(KEY_CHECKSUM, checksum(bytes))
                return file
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }

        fun read(input: Data, cacheDir: File, workId: UUID): LibraryUpdateSelection {
            val keys = input.keyValueMap.keys
            if (KEY_FILE !in keys) {
                if (KEY_COUNT in keys || KEY_CHECKSUM in keys) return Invalid
                if (KEY_IDS !in keys) return General
                // WorkManager boxes primitive arrays. Its getter alone accepts any empty array.
                if (!input.hasKeyWithValueOfType(KEY_IDS, Array<Long>::class.java)) return Invalid
                val ids = input.getLongArray(KEY_IDS) ?: return Invalid
                return if (ids.size <= INLINE_LIMIT) Selected(ids) else Invalid
            }

            // Legacy files have no evidence of completeness. Never follow a path from worker input.
            val file = file(cacheDir, workId)
            if (KEY_IDS in keys || input.getString(KEY_FILE) != file.absolutePath) return Invalid
            val count = input.getInt(KEY_COUNT, -1)
            if (count <= INLINE_LIMIT) return Invalid
            return try {
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return Invalid
                // At most 20 characters per signed Long plus its separator.
                if (file.length() !in (2L * count - 1)..(21L * count - 1)) return Invalid
                val bytes = file.readBytes()
                if (checksum(bytes) != input.getLong(KEY_CHECKSUM, -1)) return Invalid
                val tokens = bytes.decodeToString().split(',')
                if (tokens.size != count) return Invalid
                val ids = LongArray(count) { tokens[it].toLongOrNull() ?: return Invalid }
                Selected(ids)
            } catch (_: IOException) {
                Invalid
            } catch (_: SecurityException) {
                Invalid
            }
        }

        private fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

        // KEEP reports a successful operation even when another job won the race. Conversely,
        // scheduling can fail after commit. Only a confirmed missing WorkSpec releases the file.
        fun enqueue(wm: WorkManager, workId: UUID, spill: File?, submit: () -> Operation): Boolean {
            val operation = try {
                submit()
            } catch (e: Exception) {
                spill?.delete()
                throw e
            }
            val error = try {
                operation.result.get()
                null
            } catch (e: ExecutionException) {
                e
            }
            val info = wm.getWorkInfoById(workId).get()
            if (info == null) {
                spill?.delete()
                if (error != null) throw error
                return false
            }
            if (spill != null) watchCompletion(wm, workId, spill)
            return true
        }

        fun resumeCleanup(wm: WorkManager, input: Data, cacheDir: File, workId: UUID) {
            val file = file(cacheDir, workId)
            if (input.getString(KEY_FILE) == file.absolutePath) watchCompletion(wm, workId, file)
        }

        private val watching = ConcurrentHashMap.newKeySet<UUID>()

        // The worker can be stopped after doWork returns, before WorkManager commits its result.
        // Observe the committed state outside the worker and reattach after process death.
        @OptIn(DelicateCoroutinesApi::class)
        private fun watchCompletion(wm: WorkManager, workId: UUID, file: File) {
            if (!watching.add(workId)) return
            launchIO {
                try {
                    val terminal = wm.getWorkInfoByIdFlow(workId).first { it == null || it.state.isFinished }
                    if (terminal != null && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        file.delete()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // An uncertain state must leave the retry payload in cache.
                } finally {
                    watching.remove(workId)
                }
            }
        }
    }
}
