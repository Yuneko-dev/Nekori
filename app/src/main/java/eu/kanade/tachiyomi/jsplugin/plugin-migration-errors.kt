@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR

internal fun reportPluginMigrationErrors(context: Context, errors: Map<String, String>) {
    val file = context.createFileInCacheDir("nekori_plugin_update_errors.txt")
    file.bufferedWriter().use { writer ->
        writer.appendLine(context.stringResource(TDMR.strings.plugin_migration_errors))
        writer.appendLine()
        errors.forEach { (id, failure) ->
            writer.appendLine("- ${id.replace('\n', ' ').replace('\r', ' ')}")
            writer.appendLine("  $failure")
        }
    }
    context.notify(Notifications.ID_PLUGIN_MIGRATION_ERROR, Notifications.CHANNEL_EXTENSIONS_UPDATE) {
        setContentTitle(context.stringResource(TDMR.strings.plugin_migration_errors))
        setContentText(context.stringResource(MR.strings.action_show_errors))
        setSmallIcon(R.drawable.ic_mihon)
        setContentIntent(NotificationReceiver.openErrorLogPendingActivity(context, file.getUriCompat(context)))
        setAutoCancel(true)
    }
}
