@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.jsplugin.model.decodeCanonicalPluginMetadataCache
import java.io.File

/** Only a filesystem locator. Runtime, settings and backup identities use the exact original ID. */
internal fun pluginFolderName(id: String): String {
    var hash = 0xcbf29ce484222325uL
    for (byte in id.encodeToByteArray()) {
        hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
    }
    return hash.toString(36)
}

internal const val CODE = "plugin.js"
internal const val METADATA = "metadata.json"
internal const val CUSTOM_JS = "custom.js"
internal const val CUSTOM_CSS = "custom.css"

internal fun pluginFiles(code: String?, metadata: String?, js: String?, css: String?) =
    mapOf(CODE to code, CUSTOM_JS to js, CUSTOM_CSS to css, METADATA to metadata)

internal fun PluginDirectory.snapshot(): Map<String, String?> =
    pluginFiles(read(CODE), read(METADATA) ?: read("$METADATA.previous"), read(CUSTOM_JS), read(CUSTOM_CSS))

internal fun UniFile.pluginDirectory(context: Context, id: String): PluginDirectory =
    checkNotNull(findFile(pluginFolderName(id))) { "Plugin folder unavailable" }.ownedPluginDirectory(context, id)

/** Never write through a hash collision or an unidentified, occupied directory. */
internal fun UniFile.ownedPluginDirectory(context: Context, id: String): PluginDirectory {
    check(isDirectory && name == pluginFolderName(id))
    val directory = PluginDirectory(context, this)
    val metadata = directory.read(METADATA) ?: checkNotNull(directory.read("$METADATA.previous"))
    check(decodeCanonicalPluginMetadataCache(metadata).metadata.id == id) { "Wrong plugin folder owner" }
    return directory
}

/** Publish metadata last. Rollback uses the same verified writer, including absent optional files. */
internal fun PluginDirectory.replace(files: Map<String, String?>) {
    files.forEach { (name, content) ->
        if (content == null) remove(name) else write(name, content)
    }
}

private const val PREVIOUS_METADATA = ".$METADATA.previous"
private const val PREVIOUS_ICON = ".icon.previous"

internal fun File.replacePluginIcon(bytes: ByteArray?) {
    if (bytes == null) {
        if (exists()) check(delete()) { "Could not remove previous icon" }
    } else {
        writeBytes(bytes)
        check(readBytes().contentEquals(bytes)) { "Icon readback failed" }
    }
}

/** Stage the known-good bundle before replacing any live bytes. The last backup is the undo marker. */
internal fun PluginDirectory.stagePrevious(previous: Map<String, String?>, icon: ByteArray?) {
    check(PREVIOUS_METADATA !in names) { "Interrupted plugin update needs recovery" }
    checkNotNull(previous[METADATA])
    try {
        if (icon == null) remove(PREVIOUS_ICON) else writeBytes(PREVIOUS_ICON, icon)
        replace(previous.mapKeys { (name, _) -> ".$name.previous" })
    } catch (failure: Exception) {
        finishReplacement()
        throw failure
    }
}

internal fun PluginDirectory.finishReplacement() {
    remove(PREVIOUS_METADATA)
    runCatching { remove(PREVIOUS_ICON) }
    for (name in listOf(CODE, CUSTOM_JS, CUSTOM_CSS)) {
        runCatching { remove(".$name.previous") }
    }
}

/** A remaining marker means the process stopped before dispatching host.activationCommit. */
internal fun PluginDirectory.recoverReplacement(folder: String, icons: File) {
    val metadata = read(PREVIOUS_METADATA) ?: return
    val id = decodeCanonicalPluginMetadataCache(metadata).metadata.id
    check(pluginFolderName(id) == folder)
    val current = read(METADATA)?.let { runCatching { decodeCanonicalPluginMetadataCache(it) }.getOrNull() }
    check(current == null || current.metadata.id == id)
    val code = checkNotNull(read(".$CODE.previous"))
    replace(pluginFiles(code, metadata, read(".$CUSTOM_JS.previous"), read(".$CUSTOM_CSS.previous")))
    File(icons, "$id.png").replacePluginIcon(readBytes(PREVIOUS_ICON))
    finishReplacement()
}
