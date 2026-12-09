package tachiyomi.source.local

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga

/** Exact child name and kind captured when the browse row was produced, never reconstructed at confirmation. */
data class LocalNovelEntryRef(val name: String, val isDirectory: Boolean)

/** Transient listing metadata retained by the paging handoff instead of being persisted in the database model. */
class LocalNovelListedManga(val entry: LocalNovelEntryRef?, manga: SManga) : SManga by manga

internal fun findLocalNovelEntryToDelete(target: LocalNovelEntryRef, entries: List<UniFile>): UniFile? {
    // Resolve only from a direct-child listing. A literal backslash is a valid Android filename, not a path.
    if (!isLocalNovelChildName(target.name)) return null
    val entry = entries.singleOrNull { it.name == target.name } ?: return null
    return entry.takeIf {
        if (target.isDirectory) it.isDirectory && !it.isFile else it.isFile && !it.isDirectory
    }
}

internal fun isLocalNovelChildName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
