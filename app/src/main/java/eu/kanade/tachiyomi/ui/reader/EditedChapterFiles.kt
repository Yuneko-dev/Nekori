package eu.kanade.tachiyomi.ui.reader

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.ChapterPolicySidecar
import eu.kanade.tachiyomi.data.download.isHtmlContentFileName
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import mihon.core.archive.archiveReader

/** Mounted chapters outlive their ReaderPages. Never retain a page, a loader or chapter HTML here. */
internal data class ChapterEditTarget(
    val name: String,
    val url: String,
    val scanlator: String?,
    val policy: ChapterContentPolicy,
    val isDocumentProducer: Boolean,
)

/** Validate every mounted chapter before writing any of them; no policy is inferred from edited HTML. */
internal fun preflightChapterEdits(
    targets: Map<Long, ChapterEditTarget>,
    contents: Map<Long, String>,
    workContentType: String = ContentTypeCapabilities.CONTENT_TYPE_NOVEL,
): List<Pair<ChapterEditTarget, String>> {
    check(ContentTypeCapabilities.allowsEditChapter(workContentType)) {
        "Editing is only supported for novel works"
    }
    check(targets.isNotEmpty() && targets.keys == contents.keys) { "Edited chapters no longer match the document" }
    return contents.map { (id, html) ->
        val target = targets.getValue(id)
        check(!target.isDocumentProducer) { "A live document has no offline chapter to edit" }
        check(!target.policy.isCheckpoint) { target.policy.checkpointMessage ?: "Chapter requires interaction" }
        check(ContentTypeCapabilities.allowsEditChapter(target.policy.type)) {
            "Editing is only supported for novel chapters"
        }
        target.policy.withHtml(html).requireDownloadable()
        target to html
    }
}

internal fun String.isEditedChapterAsset(): Boolean =
    !isHtmlContentFileName() && this != ChapterPolicySidecar.FILE_NAME

internal fun UniFile.requireEditableChapterLayout(context: Context) {
    val names = if (isFile) {
        archiveReader(context).use { reader ->
            reader.useEntries { entries ->
                entries.map {
                    check(it.isFile) { "Nested chapter assets cannot be edited" }
                    it.name
                }.toList()
            }
        }
    } else {
        check(isDirectory)
        checkNotNull(listFiles()).map {
            check(it.isFile) { "Nested chapter assets cannot be edited" }
            checkNotNull(it.name)
        }
    }
    requireSingleEditableChapterPage(names)
}

internal fun requireSingleEditableChapterPage(names: List<String>) {
    check(names.count { it.isHtmlContentFileName() } == 1) { "Expected one editable chapter page" }
    check(names.distinct().size == names.size && names.none { '/' in it || '\\' in it || it == "." || it == ".." }) {
        "Chapter contains nested or duplicate files"
    }
}

/** Keep the original until the provider has accepted the new ZIP under its exact final name. */
internal fun publishEditedChapter(
    directory: UniFile,
    original: UniFile?,
    staged: UniFile,
    finalName: String,
    backupName: String,
) {
    val originalName = original?.let { checkNotNull(it.name) }
    val target = directory.findFile(finalName)
    check(target == null || target.uri == original?.uri) { "Another chapter already occupies the destination" }
    if (original != null) {
        check(directory.findFile(backupName) == null && original.renameTo(backupName)) {
            "Unable to preserve original chapter"
        }
    }
    try {
        check(staged.renameTo(finalName) && staged.name == finalName) { "Unable to publish edited chapter" }
    } catch (error: Exception) {
        if (original != null && originalName != null) {
            check(original.renameTo(originalName)) { "Original chapter retained as $backupName" }
        }
        throw error
    }
    if (original != null) directory.findFile(backupName)?.delete()
}
