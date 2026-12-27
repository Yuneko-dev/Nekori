@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalPluginMetadataCache

/** One storage selection, retained until the next exclusive scan. */
internal class PluginStorage(
    private val context: Context,
    val base: String,
    val root: UniFile,
    legacyFolder: UniFile?,
) {
    private var legacy = legacyFolder?.let { PluginDirectory(context, it) }

    data class Entry(val name: String, val folder: UniFile?, val legacyId: String? = null)

    fun entries(): List<Entry> {
        val current = PluginDirectory(context, root)
        val entries = current.folders.filterNot { it.startsWith(".") }
            .associateWith { Entry(it, current.folder(it)) }.toMutableMap()
        for (name in legacy?.names.orEmpty()) {
            if (!name.endsWith(".js") || JsPluginManager.isCustomAssetFileName(name)) continue
            val id = name.removeSuffix(".js")
            val key = pluginFolderName(id)
            val existing = entries[key]
            check(existing?.legacyId == null) { "Conflicting legacy plugin IDs" }
            entries[key] = Entry(key, existing?.folder, id)
        }
        return entries.values.toList()
    }

    fun directory(entry: Entry): PluginDirectory =
        entry.folder?.let { PluginDirectory(context, it) } ?: checkNotNull(legacy)

    // Staging is invisible to the scanner. A restart retries from the untouched flat files.
    fun publishNew(id: String, files: Map<String, String?>): PluginDirectory {
        val key = pluginFolderName(id)
        val stageName = ".$key.migrating"
        val stage = checkNotNull(root.findFile(stageName) ?: root.createDirectory(stageName))
        check(stage.isDirectory && stage.name == stageName)
        val directory = PluginDirectory(context, stage)
        check(directory.names.all { it in files }) { "Unexpected migration files" }
        directory.read(METADATA)?.let { raw ->
            val existing = runCatching { decodeCanonicalPluginMetadataCache(raw) }.getOrNull()
            check(existing == null || existing.metadata.id == id) { "Staging owner mismatch" }
        }
        directory.replace(files)
        check(root.findFile(key) == null && stage.renameTo(key)) { "Could not publish migrated plugin" }
        try {
            val published = stage.ownedPluginDirectory(context, id)
            check(published.snapshot() == files) { "Plugin publication verification failed" }
            return published
        } catch (failure: Exception) {
            // The caller has no handle yet. Keep a failed publication out of the next scan.
            if (!stage.renameTo(stageName)) error("Could not withdraw unverified plugin")
            throw failure
        }
    }

    // Also used for explicit removal while another legacy plugin still needs migration.
    @Synchronized
    fun retireLegacy(id: String) {
        val old = legacy ?: return
        if ("$id.js" !in old.names) return
        old.remove("$id.js")
        old.remove("$id.json")
        old.remove("$id.json.previous")
    }

    /** Only after the complete inventory has been read and all destinations verified. */
    fun finishMigration(entries: List<Entry>) {
        val old = legacy ?: return
        entries.mapNotNull { it.legacyId }.forEach(::retireLegacy)
        old.names.filter { it == ".nomedia" || JsPluginManager.isCustomAssetFileName(it) }
            .forEach(old::remove)
        // Never recursively remove unknown data, including documents added during the copy.
        if (PluginDirectory(context, old.dir).names.isEmpty()) check(old.dir.delete())
        legacy = null
    }
}
