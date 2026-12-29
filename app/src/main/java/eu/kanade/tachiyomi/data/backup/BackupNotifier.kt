package eu.kanade.tachiyomi.data.backup

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.workManager
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import mihon.icons.materialsymbols.R as MaterialSymbolsR

@Inject
class BackupNotifier(
    private val context: Context,
    private val preferences: SecurityPreferences,
    private val backupRestoreStatus: BackupRestoreStatus,
) {

    private val progressNotificationBuilder = createProgressBuilder()
    private val completeNotificationBuilder = createCompleteBuilder()

    // The export can run next to a backup, and a shared builder would mix their texts and actions.
    private val exportProgressNotificationBuilder = createProgressBuilder()
    private val exportCompleteNotificationBuilder = createCompleteBuilder()

    private fun createProgressBuilder() = context.notificationBuilder(
        Notifications.CHANNEL_BACKUP_RESTORE_PROGRESS,
    ) {
        setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
        setSmallIcon(R.drawable.ic_mihon)
        setAutoCancel(false)
        setOngoing(true)
        setOnlyAlertOnce(true)
    }

    private fun createCompleteBuilder() = context.notificationBuilder(
        Notifications.CHANNEL_BACKUP_RESTORE_COMPLETE,
    ) {
        setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
        setSmallIcon(R.drawable.ic_mihon)
        setAutoCancel(false)
    }

    private fun NotificationCompat.Builder.show(id: Int) {
        context.notify(id, build())
    }

    fun showBackupProgress(): NotificationCompat.Builder {
        val builder = with(progressNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.creating_backup))

            setProgress(0, 0, true)
        }

        builder.show(Notifications.ID_BACKUP_PROGRESS)

        return builder
    }

    fun showBackupError(error: String?) {
        context.cancelNotification(Notifications.ID_BACKUP_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.creating_backup_error))
            setContentText(error)

            show(Notifications.ID_BACKUP_COMPLETE)
        }
    }

    fun showBackupComplete(file: UniFile) {
        context.cancelNotification(Notifications.ID_BACKUP_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.backup_created))
            setContentText(file.displayablePath)

            clearActions()
            addAction(
                MaterialSymbolsR.drawable.rounded_share,
                context.stringResource(MR.strings.action_share),
                NotificationReceiver.shareBackupPendingActivity(context, file.uri),
            )

            show(Notifications.ID_BACKUP_COMPLETE)
        }
    }

    fun showLNReaderExportProgress(workId: UUID, progress: Int, maxAmount: Int): NotificationCompat.Builder {
        val builder = with(exportProgressNotificationBuilder) {
            setContentTitle(context.stringResource(TDMR.strings.lnreader_export_progress))
            setProgress(maxAmount, progress, maxAmount == 0)

            clearActions()
            addAction(
                MaterialSymbolsR.drawable.rounded_close,
                context.stringResource(MR.strings.action_cancel),
                context.workManager.createCancelPendingIntent(workId),
            )
        }

        builder.show(Notifications.ID_LNREADER_EXPORT_PROGRESS)

        return builder
    }

    /** @param notes a text file on what LNReader won't have after a restore, or null when there is nothing to tell. */
    fun showLNReaderExportComplete(file: UniFile, message: String, notes: File?) {
        context.cancelNotification(Notifications.ID_LNREADER_EXPORT_PROGRESS)

        with(exportCompleteNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.backup_created))
            setContentText(message)

            clearActions()
            addAction(
                MaterialSymbolsR.drawable.rounded_share,
                context.stringResource(MR.strings.action_share),
                NotificationReceiver.shareBackupPendingActivity(context, file.uri),
            )
            if (notes != null) {
                addAction(
                    MaterialSymbolsR.drawable.rounded_filled_folder,
                    context.stringResource(TDMR.strings.lnreader_export_show_notes),
                    NotificationReceiver.openErrorLogPendingActivity(context, notes.getUriCompat(context)),
                )
            }

            show(Notifications.ID_LNREADER_EXPORT_COMPLETE)
        }
    }

    fun showLNReaderExportError(error: String?) {
        context.cancelNotification(Notifications.ID_LNREADER_EXPORT_PROGRESS)

        with(exportCompleteNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.creating_backup_error))
            setContentText(error)
            clearActions()

            show(Notifications.ID_LNREADER_EXPORT_COMPLETE)
        }
    }

    fun showRestoreProgress(
        content: String = "",
        progress: Int = 0,
        maxAmount: Int = 100,
        sync: Boolean = false,
        indeterminate: Boolean = false,
    ): NotificationCompat.Builder {
        if (!sync) {
            backupRestoreStatus.updateProgress(progress, if (indeterminate) 0 else maxAmount)
        }
        val builder = with(progressNotificationBuilder) {
            val contentTitle = if (sync) {
                context.stringResource(MR.strings.syncing_library)
            } else {
                context.stringResource(MR.strings.restoring_backup)
            }
            setContentTitle(contentTitle)

            if (!preferences.hideNotificationContent.get()) {
                setContentText(content)
            }

            setProgress(maxAmount, progress, indeterminate)
            setOnlyAlertOnce(true)

            clearActions()
            addAction(
                MaterialSymbolsR.drawable.rounded_close,
                context.stringResource(MR.strings.action_cancel),
                NotificationReceiver.cancelRestorePendingBroadcast(context, Notifications.ID_RESTORE_PROGRESS),
            )
        }

        builder.show(Notifications.ID_RESTORE_PROGRESS)

        return builder
    }

    fun showRestoreError(error: String?) {
        context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.restoring_backup_error))
            setContentText(error)

            show(Notifications.ID_RESTORE_COMPLETE)
        }
    }

    fun showRestoreComplete(
        time: Long,
        errorCount: Int,
        path: String?,
        file: String?,
        sync: Boolean,
        customMessage: String? = null,
    ) {
        val contentTitle = if (sync) {
            context.stringResource(MR.strings.library_sync_complete)
        } else {
            context.stringResource(MR.strings.restore_completed)
        }

        context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)

        val timeString = context.stringResource(
            MR.strings.restore_duration,
            time.milliseconds.inWholeMinutes,
            time.milliseconds.inWholeSeconds - (time.milliseconds.inWholeMinutes * 60),
        )

        with(completeNotificationBuilder) {
            setContentTitle(contentTitle)
            setContentText(
                customMessage ?: context.pluralStringResource(
                    MR.plurals.restore_completed_message,
                    errorCount,
                    timeString,
                    errorCount,
                ),
            )

            clearActions()
            if (errorCount > 0 && !path.isNullOrEmpty() && !file.isNullOrEmpty()) {
                val destFile = File(path, file)
                val uri = destFile.getUriCompat(context)

                val errorLogIntent = NotificationReceiver.openErrorLogPendingActivity(context, uri)
                setContentIntent(errorLogIntent)
                addAction(
                    MaterialSymbolsR.drawable.rounded_filled_folder,
                    context.stringResource(MR.strings.action_show_errors),
                    errorLogIntent,
                )
            } else {
                setContentIntent(openMainActivityPendingActivity())
            }

            show(Notifications.ID_RESTORE_COMPLETE)
        }
    }

    private fun openMainActivityPendingActivity(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
