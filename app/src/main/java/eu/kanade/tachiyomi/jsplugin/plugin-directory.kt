@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import tachiyomi.core.common.storage.createFileWithExactName

/** One directory snapshot. The owner coordinates mutations and creates a fresh snapshot for rescans. */
internal class PluginDirectory(val context: Context, val dir: UniFile) {
    private class Entry(val uri: Uri, val raw: UniFile? = null)
    private val indexed = linkedMapOf<String, Entry>()
    private val directoryNames = linkedSetOf<String>()
    private val isSaf = dir.uri.scheme == ContentResolver.SCHEME_CONTENT
    val names: Set<String> get() = indexed.keys
    val folders: Set<String> get() = directoryNames

    fun folder(name: String): UniFile {
        require(name in folders)
        val entry = indexed.getValue(name)
        return entry.raw ?: checkNotNull(UniFile.fromUri(context, entry.uri))
    }

    init {
        if (isSaf) {
            val parentId = runCatching { DocumentsContract.getDocumentId(dir.uri) }
                .getOrElse { DocumentsContract.getTreeDocumentId(dir.uri) }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(dir.uri, parentId)
            val ids = hashSetOf<String>()
            val cursor = context.contentResolver.query(children, PROJECTION, null, null, null)
                ?: error("Plugin directory listing unavailable")
            cursor.use {
                checkComplete(it.extras)
                val idColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (it.moveToNext()) {
                    val id = checkNotNull(it.getString(idColumn)) { "Missing plugin document ID" }
                    check(id.isNotEmpty() && ids.add(id)) { "Invalid or duplicate plugin document ID" }
                    val name = checkNotNull(it.getString(nameColumn)) { "Missing plugin document name" }
                    val mime = checkNotNull(it.getString(mimeColumn)) { "Missing plugin document type" }
                    val uri = DocumentsContract.buildDocumentUriUsingTree(dir.uri, id)
                    add(name, Entry(uri), mime == DIRECTORY_MIME)
                }
                checkComplete(it.extras)
            }
        } else {
            val children = dir.listFiles() ?: error("Plugin directory listing unavailable")
            children.forEach { file ->
                add(checkNotNull(file.name), Entry(file.uri, file), file.isDirectory)
            }
        }
    }

    fun read(name: String): String? = readBytes(name)?.let { it.decodeToString(throwOnInvalidSequence = true) }

    fun readBytes(name: String): ByteArray? {
        checkName(name)
        val file = indexed[name] ?: return null
        check(name !in directoryNames) { "Plugin artifact is a directory" }
        return readBytes(file)
    }

    fun write(name: String, content: String) = writeBytes(name, content.encodeToByteArray())

    fun writeBytes(name: String, bytes: ByteArray) {
        checkName(name)
        check(name !in directoryNames) { "Plugin artifact is a directory" }
        // Delete/create avoids providers whose ordinary write mode leaves an old trailing suffix.
        remove(name)
        val file = checkNotNull(dir.createFileWithExactName(context, name)) { "Could not create plugin artifact" }
        val entry = Entry(file.uri, file)
        indexed[name] = entry
        if (isSaf) {
            checkNotNull(context.contentResolver.openOutputStream(file.uri, "wt")) {
                "Could not open plugin artifact for writing"
            }.use { it.write(bytes) }
        } else {
            file.openOutputStream().use { it.write(bytes) }
        }
        check(readBytes(entry).contentEquals(bytes)) { "Plugin artifact readback failed" }
    }

    fun remove(name: String) {
        checkName(name)
        val file = indexed[name] ?: return
        check(name !in directoryNames) { "Refusing to remove a plugin directory as an artifact" }
        if (isSaf) {
            check(DocumentsContract.deleteDocument(context.contentResolver, file.uri)) {
                "Could not remove plugin artifact"
            }
        } else {
            val raw = checkNotNull(file.raw)
            check(raw.delete() && !raw.exists()) { "Could not remove plugin artifact" }
        }
        indexed.remove(name)
    }

    private fun readBytes(file: Entry): ByteArray = if (isSaf) {
        checkNotNull(context.contentResolver.openInputStream(file.uri)) { "Could not read plugin artifact" }
            .use { it.readBytes() }
    } else {
        checkNotNull(file.raw).openInputStream().use { it.readBytes() }
    }

    private fun add(name: String, file: Entry, directory: Boolean) {
        checkName(name)
        check(name !in indexed) { "Duplicate plugin directory entry" }
        indexed[name] = file
        if (directory) directoryNames += name
    }

    private fun checkName(name: String) {
        require(JsPluginManager.isSafePluginId(name)) { "Invalid plugin artifact filename" }
    }

    private fun checkComplete(extras: android.os.Bundle) {
        check(!extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) { "Plugin directory listing is incomplete" }
        check(!extras.containsKey(DocumentsContract.EXTRA_ERROR)) { "Plugin directory listing failed" }
    }

    private companion object {
        const val DIRECTORY_MIME = DocumentsContract.Document.MIME_TYPE_DIR
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
    }
}
