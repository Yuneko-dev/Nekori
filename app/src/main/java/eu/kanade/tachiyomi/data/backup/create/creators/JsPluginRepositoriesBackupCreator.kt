package eu.kanade.tachiyomi.data.backup.create.creators

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupJsPluginRepository
import eu.kanade.tachiyomi.data.backup.models.toBackupRepository
import eu.kanade.tachiyomi.jsplugin.JsPluginManager

@Inject
class JsPluginRepositoriesBackupCreator(
    private val jsPluginManager: JsPluginManager,
) {
    operator fun invoke(): List<BackupJsPluginRepository> =
        jsPluginManager.repositories.value.map { it.toBackupRepository() }
}
