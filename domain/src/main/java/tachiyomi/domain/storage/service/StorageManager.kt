package tachiyomi.domain.storage.service

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.domain.storage.model.StorageStats
import java.util.concurrent.ConcurrentHashMap

@Inject
@SingleIn(AppScope::class)
class StorageManager(
    private val context: Context,
    private val storagePreferences: StoragePreferences,
) {

    private val scope = CoroutineScope(Dispatchers.IO)

    private val baseDirectoryLock = Any()
    private var cachedBaseDirectory: Pair<String, UniFile?>? = null
    private val baseDir: UniFile?
        get() = synchronized(baseDirectoryLock) {
            // Read the preference here: its asynchronous observer may not have run yet.
            val uri = storagePreferences.baseStorageDirectory.get()
            cachedBaseDirectory?.takeIf { it.first == uri }?.let { return@synchronized it.second }
            getBaseDir(uri).also { cachedBaseDirectory = uri to it }
        }

    // On SAF, createDirectory lists the whole base directory to find an existing child, so a resolved child
    // is reused while it's under the current base directory and still exists; it can be deleted outside the app
    private val childDirectories = ConcurrentHashMap<String, Pair<UniFile, UniFile>>()

    private val _changes: Channel<Unit> = Channel(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .shareIn(scope, SharingStarted.Lazily, 1)

    private val directoryLocks = ConcurrentHashMap<Pair<String, String>, Any>()

    init {
        storagePreferences.baseStorageDirectory.changes()
            .drop(1)
            .distinctUntilChanged()
            .onEach {
                baseDir?.let { parent ->
                    getOrCreateDirectory(parent, AUTOMATIC_BACKUPS_PATH)
                    getOrCreateDirectory(parent, LOCAL_SOURCE_PATH)
                    getOrCreateDirectory(parent, LOCAL_NOVEL_SOURCE_PATH).also {
                        DiskUtil.createNoMediaFile(it, context)
                    }
                    getOrCreateDirectory(parent, PLUGINS_PATH, exactName = true).also {
                        DiskUtil.createNoMediaFile(it, context)
                    }
                    getOrCreateDirectory(parent, FONTS_PATH)
                    getOrCreateDirectory(parent, BACKGROUNDS_PATH).also { DiskUtil.createNoMediaFile(it, context) }
                    getOrCreateDirectory(parent, TRANSLATIONS_PATH)
                    getOrCreateDirectory(parent, DOWNLOADS_PATH).also {
                        DiskUtil.createNoMediaFile(it, context)
                    }
                }
                _changes.send(Unit)
            }
            .launchIn(scope)
    }

    private fun getBaseDir(uri: String): UniFile? {
        return UniFile.fromUri(context, uri.toUri())
            .takeIf { it?.exists() == true }
    }

    private fun getOrCreateDirectory(parent: UniFile?, name: String, exactName: Boolean = false): UniFile? {
        parent ?: return null
        childDirectories[name]
            ?.takeIf { (cachedParent, directory) ->
                cachedParent === parent && directory.exists() && (!exactName || directory.name == name)
            }
            ?.let { (_, directory) -> return directory }
        val lock = directoryLocks.getOrPut(parent.uri.toString() to name) { Any() }
        synchronized(lock) {
            val existing = parent.findFile(name)
            if (exactName && existing != null && (!existing.isDirectory || existing.name != name)) return null
            val directory = (existing?.takeIf { it.isDirectory } ?: parent.createDirectory(name))
                ?.takeIf { !exactName || (it.isDirectory && it.name == name) }
            return directory?.also { childDirectories[name] = parent to it }
        }
    }

    fun getAutomaticBackupsDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, AUTOMATIC_BACKUPS_PATH)
    }

    fun getDownloadsDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, DOWNLOADS_PATH)
    }

    fun getLocalNovelSourceDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, LOCAL_NOVEL_SOURCE_PATH)
    }

    fun getPluginsDirectory(): UniFile? {
        val parent = baseDir ?: return null
        return checkNotNull(getOrCreateDirectory(parent, PLUGINS_PATH, exactName = true))
            .also { DiskUtil.createNoMediaFile(it, context) }
    }

    /** Lookup only: successful migration must not recreate the retired directory. */
    fun getLegacyPluginsDirectory(): UniFile? {
        return baseDir?.findFile(LEGACY_PLUGINS_PATH)
            ?.takeIf { it.isDirectory && it.name == LEGACY_PLUGINS_PATH }
    }

    fun getFontsDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, FONTS_PATH)
    }

    fun getBackgroundsDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, BACKGROUNDS_PATH).also { DiskUtil.createNoMediaFile(it, context) }
    }

    fun getTranslationsDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, TRANSLATIONS_PATH)
    }

    fun getMassImportDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, MASS_IMPORT_PATH)
    }

    fun getQuotesDirectory(): UniFile? {
        return getOrCreateDirectory(baseDir, QUOTES_PATH)
    }

    fun getStats(): StorageStats? {
        val root = baseDir?.takeIf { it.exists() } ?: return null
        val sizes = root.uri
            .takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
            ?.let(::getSafDirectorySizes)
            ?: root.listFiles()?.mapNotNull { file -> file.name?.let { it to file.sizeInBytes() } }?.toMap()
            ?: return null
        fun sizeOf(vararg paths: String) = paths.sumOf { sizes[it] ?: 0L }

        return StorageStats(
            path = root.displayablePath,
            downloadedChaptersBytes = sizeOf(DOWNLOADS_PATH),
            localNovelsBytes = sizeOf(LOCAL_NOVEL_SOURCE_PATH),
            translationsBytes = sizeOf(TRANSLATIONS_PATH),
            pluginsAndFontsBytes = sizeOf(PLUGINS_PATH, LEGACY_PLUGINS_PATH, FONTS_PATH),
            backupsAndOtherBytes = sizeOf(
                AUTOMATIC_BACKUPS_PATH,
                LOCAL_SOURCE_PATH,
                MASS_IMPORT_PATH,
                QUOTES_PATH,
                BACKGROUNDS_PATH,
            ),
            availableBytes = DiskUtil.getAvailableStorageSpace(root).takeIf { it >= 0L },
        )
    }

    private fun getSafDirectorySizes(treeUri: Uri): Map<String, Long>? {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: runCatching { DocumentsContract.getDocumentId(treeUri) }.getOrNull()
            ?: return null
        val sizes = mutableMapOf<String, Long>()
        val success = queryChildren(treeUri, rootId) { id, name, mimeType, size ->
            if (name != null && name in MANAGED_PATHS) {
                sizes[name] = if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    getTreeSize(treeUri, id) ?: return@queryChildren false
                } else {
                    size ?: return@queryChildren false
                }
            }
            true
        }
        return sizes.takeIf { success }
    }

    private fun getTreeSize(treeUri: Uri, documentId: String): Long? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            runCatching { DocumentsContract.getDocumentMetadata(context.contentResolver, documentUri) }
                .getOrNull()
                ?.takeIf { it.containsKey(DocumentsContract.METADATA_TREE_SIZE) }
                ?.let { return it.getLong(DocumentsContract.METADATA_TREE_SIZE) }
        }

        val pending = ArrayDeque<String>().apply { add(documentId) }
        var total = 0L
        while (pending.isNotEmpty()) {
            val success = queryChildren(treeUri, pending.removeFirst()) { id, _, mimeType, size ->
                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    pending.add(id)
                } else {
                    total += size ?: return@queryChildren false
                }
                true
            }
            if (!success) return null
        }
        return total
    }

    private fun queryChildren(
        treeUri: Uri,
        parentId: String,
        consume: (id: String, name: String?, mimeType: String?, size: Long?) -> Boolean,
    ): Boolean {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        return runCatching {
            context.contentResolver.query(childrenUri, DOCUMENT_PROJECTION, null, null, null)?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    if (
                        !consume(
                            cursor.getString(idColumn),
                            cursor.getString(nameColumn),
                            cursor.getString(mimeColumn),
                            if (cursor.isNull(sizeColumn)) null else cursor.getLong(sizeColumn),
                        )
                    ) {
                        return@use false
                    }
                }
                true
            } ?: false
        }.getOrDefault(false)
    }
}

internal fun UniFile.sizeInBytes(): Long {
    return if (isDirectory) {
        listFiles()?.sumOf { it.sizeInBytes() } ?: 0L
    } else {
        length().coerceAtLeast(0L)
    }
}

private const val AUTOMATIC_BACKUPS_PATH = "autobackup"
private const val DOWNLOADS_PATH = "downloads"
private const val LOCAL_SOURCE_PATH = "local"
private const val LOCAL_NOVEL_SOURCE_PATH = "localnovels"
private const val PLUGINS_PATH = "plugins"
private const val LEGACY_PLUGINS_PATH = "lnreader_plugins"
private const val FONTS_PATH = "fonts"
private const val BACKGROUNDS_PATH = "backgrounds"
private const val TRANSLATIONS_PATH = "translations"
private const val MASS_IMPORT_PATH = "mass_import"
private const val QUOTES_PATH = "quotes"

private val MANAGED_PATHS = setOf(
    AUTOMATIC_BACKUPS_PATH,
    DOWNLOADS_PATH,
    LOCAL_SOURCE_PATH,
    LOCAL_NOVEL_SOURCE_PATH,
    PLUGINS_PATH,
    LEGACY_PLUGINS_PATH,
    FONTS_PATH,
    BACKGROUNDS_PATH,
    TRANSLATIONS_PATH,
    MASS_IMPORT_PATH,
    QUOTES_PATH,
)

private val DOCUMENT_PROJECTION = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_SIZE,
)
