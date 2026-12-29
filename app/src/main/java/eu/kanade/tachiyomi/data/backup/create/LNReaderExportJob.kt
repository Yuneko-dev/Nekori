package eu.kanade.tachiyomi.data.backup.create

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.awaitInitialized
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.novel.TDMR
import java.io.File

class LNReaderExportJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val notifier by lazy { context.appGraph.backupNotifier }

    override suspend fun doWork(): Result {
        val uri = inputData.getString(LOCATION_URI_KEY)?.toUri() ?: return Result.failure()
        val options = inputData.getBooleanArray(OPTIONS_KEY)?.let(LNReaderExportOptions::fromBooleanArray)
            ?: LNReaderExportOptions()

        setForegroundSafely()

        return try {
            // Plugins and the local source are only known once the sources have loaded.
            if (!context.appGraph.sourceManager.awaitInitialized()) return Result.retry()

            var lastProgress = 0L
            val result = context.appGraph.lnReaderBackupExporter.export(uri, options) { current, total ->
                val now = System.currentTimeMillis()
                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    notifier.showLNReaderExportProgress(id, current, total)
                }
            }
            notifier.showLNReaderExportComplete(
                file = UniFile.fromUri(context, uri)!!,
                message = context.pluralStringResource(
                    TDMR.plurals.lnreader_export_complete,
                    result.novelCount,
                    result.novelCount,
                ),
                notes = if (result.hasNotes) writeNotes(result) else null,
            )
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "LNReader export failed" }
            notifier.showLNReaderExportError(e.message)
            Result.failure()
        } finally {
            context.cancelNotification(Notifications.ID_LNREADER_EXPORT_PROGRESS)
        }
    }

    private fun writeNotes(result: LNReaderBackupExporter.Result): File {
        val sections = listOf(
            TDMR.strings.lnreader_export_note_plugins to result.missingPlugins,
            TDMR.strings.lnreader_export_note_skipped to result.skippedNovels,
            TDMR.strings.lnreader_export_note_errors to result.errors,
        )
        return File(context.cacheDir, "lnreader_export_notes.txt").apply {
            writeText(
                sections.filter { (_, lines) -> lines.isNotEmpty() }
                    .joinToString("\n\n") { (title, lines) ->
                        context.stringResource(title) + "\n" + lines.joinToString("\n") { "- $it" }
                    },
            )
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_LNREADER_EXPORT_PROGRESS,
            notifier.showLNReaderExportProgress(id, 0, 0).build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    companion object {
        private const val TAG = "LNReaderExport"
        private const val LOCATION_URI_KEY = "location_uri" // String
        private const val OPTIONS_KEY = "options" // BooleanArray
        private const val PROGRESS_INTERVAL_MS = 500L

        fun isRunning(context: Context): Boolean = context.workManager.isRunning(TAG)

        fun start(context: Context, uri: Uri, options: LNReaderExportOptions) {
            val request = OneTimeWorkRequestBuilder<LNReaderExportJob>()
                .addTag(TAG)
                .setInputData(
                    workDataOf(
                        LOCATION_URI_KEY to uri.toString(),
                        OPTIONS_KEY to options.asBooleanArray(),
                    ),
                )
                .build()
            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
        }
    }
}
