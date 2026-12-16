package tachiyomi.source.local.io

import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalNovelEntryRef
import tachiyomi.source.local.findLocalNovelEntryToDelete
import tachiyomi.source.local.isLocalNovelChildName

@Inject
@SingleIn(AppScope::class)
class LocalNovelSourceFileSystem(
    private val storageManager: StorageManager,
) {

    fun getBaseDirectory(): UniFile? {
        return storageManager.getLocalNovelSourceDirectory()
    }

    fun getFilesInBaseDirectory(): List<UniFile> {
        return getBaseDirectory()?.listFiles().orEmpty().toList()
    }

    fun getNovelDirectory(name: String): UniFile? {
        return getBaseDirectory()
            ?.findFile(name)
            ?.takeIf { it.isDirectory }
    }

    fun getNovelEntry(name: String): UniFile? {
        val base = getBaseDirectory() ?: return null
        return base.findFile(name)
            ?: base.listFiles().orEmpty().firstOrNull {
                !it.isDirectory && it.nameWithoutExtension.orEmpty().equals(name, ignoreCase = true)
            }
    }

    fun getChapterFile(filePath: String): UniFile? {
        val pathParts = filePath.split('/', limit = 2)
        val novelEntry = getNovelEntry(pathParts[0]) ?: return null
        if (pathParts.size == 1) return novelEntry

        val chapterName = pathParts[1]
        return if (novelEntry.isDirectory) {
            novelEntry.findFile(chapterName)
        } else {
            // Root-file chapters repeat the actual filename after the novel's entry name (or legacy stem).
            novelEntry.takeIf { it.isFile && chapterName.isNotEmpty() && it.name == chapterName }
        }
    }

    fun deleteNovel(name: String): Boolean {
        if (!isLocalNovelChildName(name)) return false
        val entries = getFilesInBaseDirectory()
        val entry = entries.singleOrNull { it.name == name } ?: return false
        return findLocalNovelEntryToDelete(LocalNovelEntryRef(name, entry.isDirectory), entries)?.delete() == true
    }

    fun deleteNovelEntry(target: LocalNovelEntryRef): Boolean =
        findLocalNovelEntryToDelete(target, getFilesInBaseDirectory())?.delete() == true

    fun getFilesInNovelDirectory(name: String): List<UniFile> {
        return getNovelDirectory(name)?.listFiles().orEmpty().toList()
    }
}
