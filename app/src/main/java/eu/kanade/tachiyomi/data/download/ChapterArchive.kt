package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import mihon.core.archive.verifyZipEntries
import tachiyomi.core.common.util.system.logcat

/** Keep the expected files independent of SAF listings, which can silently return only part of a directory. */
internal class ChapterArchive {
    private val pages = mutableListOf<ChapterPolicySidecar.Entry>()
    private val sizes = linkedMapOf<String, Long>()

    val policies: List<ChapterPolicySidecar.Entry> get() = pages

    fun addPage(name: String, size: Int, policy: ChapterContentPolicy) {
        check(name.isHtmlContentFileName()) { "Invalid downloaded page filename" }
        record(name, size)
        pages += ChapterPolicySidecar.Entry(name, policy)
    }

    fun record(name: String, size: Int) {
        check(size > 0 && name !in sizes) { "Empty or duplicate chapter file" }
        sizes[name] = size.toLong()
    }

    fun writePolicy(stage: UniFile, pageCount: Int) {
        check(pages.size == pageCount) { "Missing downloaded chapter pages" }
        record(ChapterPolicySidecar.FILE_NAME, ChapterPolicySidecar.write(stage, pages))
    }

    suspend fun publish(context: Context, parent: UniFile, name: String, stage: UniFile, compressionLevel: Int) {
        val destination = "$name.zip"
        check(parent.findFile(destination) == null) { "Chapter ZIP destination already exists" }
        check(pages.isNotEmpty() && ChapterPolicySidecar.FILE_NAME in sizes) { "Missing chapter policy" }
        val files = checkNotNull(stage.listFiles()) { "Unable to list chapter files" }
        // A retry may leave unrelated pages and images from the last attempt. Never publish those.
        val current = files.filter { it.name in sizes }
        check(current.size == sizes.size && current.map { it.name }.toSet() == sizes.keys) {
            "Incomplete chapter staging directory"
        }

        val temporary = checkNotNull(parent.createFile(destination + Downloader.TMP_DIR_SUFFIX)) {
            "Unable to create chapter ZIP"
        }
        check(temporary.name == destination + Downloader.TMP_DIR_SUFFIX) { "Unexpected temporary ZIP filename" }
        ZipWriter(context, temporary, compressionLevel).use { writer ->
            for (file in current) {
                currentCoroutineContext().ensureActive()
                check(file.isFile) { "Invalid staged chapter file" }
                writer.write(file)
            }
        }
        temporary.verifyZipEntries(context, sizes)
        currentCoroutineContext().ensureActive()
        check(parent.findFile(destination) == null) { "Chapter ZIP destination already exists" }
        check(temporary.renameTo(destination) && temporary.isFile && temporary.name == destination) {
            "Failed to finalize chapter ZIP"
        }
        stage.discardChapterStage()
    }
}

/** Cleanup after publication must not turn a successfully committed chapter into a failed download. */
internal fun UniFile.discardChapterStage() {
    try {
        if (!delete()) logcat(LogPriority.WARN) { "Unable to remove chapter staging directory" }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        logcat(LogPriority.WARN, error) { "Unable to remove chapter staging directory" }
    }
}
