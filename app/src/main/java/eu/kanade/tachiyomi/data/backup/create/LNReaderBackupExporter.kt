package eu.kanade.tachiyomi.data.backup.create

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.ChapterContentReader
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.util.chapter.ContentTypeCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.novel.repository.NovelStructureRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.source.local.LocalNovelSource
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes the library into a backup file that LNReader can restore, the counterpart of `LNReaderBackupImporter`. */
@Inject
class LNReaderBackupExporter(
    private val context: Context,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val categoryRepository: CategoryRepository,
    private val getCategories: GetCategories,
    private val getHistory: GetHistory,
    private val novelStructureRepository: NovelStructureRepository,
    private val sourceManager: SourceManager,
    private val jsPluginManager: JsPluginManager,
    private val chapterContentReader: ChapterContentReader,
    private val coverCache: CoverCache,
) {
    data class Result(
        val novelCount: Int,
        val downloadedChapterCount: Int,
        /** Entries LNReader has no kind of source for, such as those of Android extensions, or that are not novels. */
        val skippedNovels: List<String>,
        /** Plugins the exported novels need, but which only run in Nekori. */
        val missingPlugins: List<String>,
        val errors: List<String>,
    ) {
        val hasNotes: Boolean get() = skippedNovels.isNotEmpty() || missingPlugins.isNotEmpty() || errors.isNotEmpty()
    }

    private class ExportNovel(val id: Long, val title: String, val pluginId: String)

    private val json = Json { encodeDefaults = true }

    suspend fun export(
        uri: Uri,
        options: LNReaderExportOptions,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Result = withContext(Dispatchers.IO) {
        val file = UniFile.fromUri(context, uri)?.takeIf { it.isFile }
            ?: throw IOException(context.stringResource(MR.strings.create_backup_file_error))
        try {
            val output = file.openOutputStream()
            (output as? FileOutputStream)?.channel?.truncate(0)
            ZipOutputStream(output.buffered()).use { zip -> writeBackup(zip, options, onProgress) }
        } catch (e: Exception) {
            if (!file.delete()) logcat(LogPriority.WARN) { "Failed to delete the partial LNReader backup" }
            throw e
        }
    }

    internal suspend fun writeBackup(
        zip: ZipOutputStream,
        options: LNReaderExportOptions,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Result {
        val errors = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val installedPlugins = jsPluginManager.installedPlugins.value
        val novels = findNovels(options, installedPlugins, skipped)
        if (novels.isEmpty()) {
            val reason = when {
                skipped.isEmpty() -> MR.strings.information_empty_library
                else -> TDMR.strings.lnreader_export_none
            }
            throw IOException(context.stringResource(reason))
        }

        val withFiles = novels.filter { options.downloadedChapters || it.isLocal }
        val total = novels.size + withFiles.size
        var done = 0
        onProgress(done, total)

        zip.writeJson(
            "Version.json",
            LNReaderBackupFormat.Version(
                appVersion = LNReaderBackupFormat.APP_VERSION,
                formatVersion = LNReaderBackupFormat.FORMAT_VERSION,
                sections = LNReaderBackupFormat.Sections(
                    library = true,
                    settings = false,
                    plugins = options.plugins,
                    downloadedFiles = withFiles.isNotEmpty(),
                ),
            ),
        )

        val (sharedPlugins, nekoriPlugins) = installedPlugins.partition(LNReaderBackupFormat::runsInLnReader)
        if (options.plugins) {
            zip.writeJson("Plugins.json", sharedPlugins.map(LNReaderBackupFormat::plugin))
            zip.writeArchive("plugins.zip") { writePlugins(it, sharedPlugins) }
        }

        // Written before the novels, which have to say which of their chapters are in here.
        val downloadedChapterIds = mutableSetOf<Long>()
        if (withFiles.isNotEmpty()) {
            zip.writeArchive("novel-files.zip") { archive ->
                withFiles.forEach { novel ->
                    downloadedChapterIds += writeChapterFiles(archive, novel, errors)
                    onProgress(++done, total)
                }
            }
        }

        val exportedIds = mutableListOf<Long>()
        novels.forEach { novel ->
            try {
                writeNovel(zip, novel, options, downloadedChapterIds)
                exportedIds += novel.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: NovelReadException) {
                logcat(LogPriority.WARN, e) { "LNReaderExport: failed to read ${novel.title}" }
                errors += "${novel.title}: ${e.message}"
            }
            onProgress(++done, total)
        }
        if (exportedIds.isEmpty()) {
            throw IOException("${context.stringResource(TDMR.strings.lnreader_export_none)}\n${errors.last()}")
        }

        val categories = if (options.categories) {
            getCategories.await().filter { it.contentType != Category.CONTENT_TYPE_MANGA }
        } else {
            emptyList()
        }
        val categoryIdsByNovel = categoryRepository.getAllMangaCategoryPairs().groupBy({ it.first }, { it.second })
        zip.writeJson("Category.json", LNReaderBackupFormat.categories(categories, exportedIds, categoryIdsByNovel))

        val usedPluginIds = novels.mapTo(HashSet()) { it.pluginId }
        return Result(
            novelCount = exportedIds.size,
            downloadedChapterCount = downloadedChapterIds.size,
            skippedNovels = skipped,
            missingPlugins = nekoriPlugins.filter { it.plugin.id in usedPluginIds }.map { it.plugin.name },
            errors = errors,
        )
    }

    /** The library without the text of each entry, which is only read when its novel is written. */
    private suspend fun findNovels(
        options: LNReaderExportOptions,
        installedPlugins: List<InstalledJsPlugin>,
        skipped: MutableList<String>,
    ): List<ExportNovel> {
        // A novel keeps its source id when the plugin is uninstalled, so the store listing is searched as well.
        val pluginIdBySource = (jsPluginManager.availableCatalog.value.plugins + installedPlugins.map { it.plugin })
            .associate { it.sourceId() to it.id }
        val novels = mutableListOf<ExportNovel>()
        var afterId = 0L
        while (true) {
            val page = mangaRepository.getFavoritesEntryPaged(afterId, PAGE_SIZE)
            if (page.isEmpty()) return novels
            afterId = page.last().id
            page.filter { it.isNovel || sourceManager.getOrStub(it.source).isNovelSource() }.forEach { manga ->
                val pluginId = when (manga.source) {
                    LocalNovelSource.ID -> LNReaderBackupFormat.LOCAL_PLUGIN_ID
                    else -> pluginIdBySource[manga.source]
                }
                when {
                    pluginId == null -> skipped += "${manga.title} (${sourceManager.getOrStub(manga.source).name})"
                    pluginId == LNReaderBackupFormat.LOCAL_PLUGIN_ID && !options.localNovels -> Unit
                    !isNovelWork(manga) -> skipped += manga.title
                    else -> novels += ExportNovel(manga.id, manga.title, pluginId)
                }
            }
        }
    }

    /** LNReader has no videos or images. The library query leaves out the memo, which has the type of a single work. */
    private suspend fun isNovelWork(entry: Manga): Boolean {
        val memo = try {
            mangaRepository.getMangaById(entry.id).memo
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "LNReaderExport: no content type for ${entry.title}" }
            return true // It fails again when it is written, and is reported there.
        }
        val type = ContentTypeCapabilities.resolveWorkContentType(sourceManager.getOrStub(entry.source), memo)
        return ContentTypeCapabilities.isNovelWork(type)
    }

    private suspend fun writeNovel(
        zip: ZipOutputStream,
        novel: ExportNovel,
        options: LNReaderExportOptions,
        downloadedChapterIds: Set<Long>,
    ) {
        // Reading comes first: once an entry is started, a failure would leave half a file in the archive.
        val (content, cover) = try {
            val manga = mangaRepository.getMangaById(novel.id)
            val cover = if (options.covers) readCover(manga) else null
            val content = LNReaderBackupFormat.novel(
                manga = manga,
                pluginId = novel.pluginId,
                chapters = chapterRepository.getChapterByMangaId(novel.id),
                structure = novelStructureRepository.get(novel.id),
                history = if (options.history) getHistory.await(novel.id) else emptyList(),
                downloadedChapterIds = downloadedChapterIds,
                hasCoverFile = cover != null,
            )
            json.encodeToString(content) to cover
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw NovelReadException(e)
        }
        zip.writeEntry(LNReaderBackupFormat.novelFilePath(novel.id)) { it.write(content.toByteArray()) }
        if (cover != null) {
            zip.writeEntry(LNReaderBackupFormat.coverFilePath(novel.id)) { it.write(cover) }
        }
    }

    /** A cover LNReader can't download itself: one picked by the user, or the one of a local novel. */
    private fun readCover(manga: Manga): ByteArray? {
        val custom: File? = coverCache.getCustomCoverFile(manga.id).takeIf { it.isFile && it.length() > 0 }
        if (custom != null) return custom.readBytes()
        val address = manga.thumbnailUrl?.takeIf { it.startsWith("content://") || it.startsWith("file://") }
            ?: return null
        return try {
            context.contentResolver.openInputStream(address.toUri())?.use(InputStream::readBytes)
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "LNReaderExport: no cover file for ${manga.title}" }
            null
        } catch (e: SecurityException) {
            logcat(LogPriority.WARN, e) { "LNReaderExport: cover of ${manga.title} can't be opened" }
            null
        }
    }

    /** @return the ids of the chapters that were written */
    private suspend fun writeChapterFiles(
        archive: ZipOutputStream,
        novel: ExportNovel,
        errors: MutableList<String>,
    ): Set<Long> {
        val manga = mangaRepository.getMangaById(novel.id)
        val source = sourceManager.getOrStub(manga.source)
        val chapters = chapterRepository.getChapterByMangaId(novel.id)
        val files = if (novel.isLocal) emptyMap() else chapterContentReader.findChapterFiles(manga, chapters, source)
        val written = mutableSetOf<Long>()
        chapters.forEach { chapter ->
            currentCoroutineContext().ensureActive()
            val html = try {
                when {
                    novel.isLocal -> readLocalChapter(source as? LocalNovelSource ?: return@forEach, chapter)
                    else -> readDownloadedChapter(files[chapter.id] ?: return@forEach)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "LNReaderExport: failed to read ${chapter.name}" }
                null
            }
            if (html.isNullOrBlank()) {
                errors += "${novel.title}: ${chapter.name} could not be read"
                return@forEach
            }
            archive.writeEntry(LNReaderBackupFormat.chapterFilePath(novel.pluginId, novel.id, chapter.id)) {
                it.write(html.toByteArray())
            }
            written += chapter.id
        }
        return written
    }

    private suspend fun readDownloadedChapter(file: UniFile): String? {
        val content = chapterContentReader.readExportContent(file) ?: return null
        return LNReaderBackupFormat.embedImages(content.content) { path -> content.images[path] }
    }

    private suspend fun readLocalChapter(source: LocalNovelSource, chapter: Chapter): String {
        val content = source.fetchChapterContent(Page(0, chapter.url))
        val sourceChapter = SChapter.create().apply {
            url = chapter.url
            name = chapter.name
        }
        return LNReaderBackupFormat.embedImages(content.html) { path ->
            source.getChapterImage(sourceChapter, path)?.use(InputStream::readBytes)
        }
    }

    private fun writePlugins(archive: ZipOutputStream, plugins: List<InstalledJsPlugin>) {
        plugins.forEach { installed ->
            mapOf("index.js" to installed.code, "custom.js" to installed.customJS, "custom.css" to installed.customCSS)
                .filterValues(String::isNotBlank)
                .forEach { (name, text) ->
                    archive.writeEntry("${installed.plugin.id}/$name") { it.write(text.toByteArray()) }
                }
        }
    }

    private inline fun <reified T> ZipOutputStream.writeJson(name: String, value: T) =
        writeEntry(name) { it.write(json.encodeToString(value).toByteArray()) }

    private inline fun ZipOutputStream.writeEntry(name: String, write: (OutputStream) -> Unit) {
        putNextEntry(ZipEntry(name))
        write(this)
        closeEntry()
    }

    /** Writes a zip into this one without a temporary copy. Its contents are compressed once, inside. */
    private inline fun ZipOutputStream.writeArchive(name: String, write: (ZipOutputStream) -> Unit) {
        setLevel(Deflater.NO_COMPRESSION)
        writeEntry(name) { entry ->
            var isEmpty = true
            val unclosed = object : FilterOutputStream(entry) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() = flush()
            }
            val archive = object : ZipOutputStream(unclosed) {
                override fun putNextEntry(e: ZipEntry) {
                    isEmpty = false
                    super.putNextEntry(e)
                }
            }
            archive.use {
                write(it)
                if (isEmpty) it.writeEntry(LNReaderBackupFormat.EMPTY_SECTION_MARKER) {}
            }
        }
        setLevel(Deflater.DEFAULT_COMPRESSION)
    }

    private val ExportNovel.isLocal: Boolean get() = pluginId == LNReaderBackupFormat.LOCAL_PLUGIN_ID

    private class NovelReadException(cause: Exception) : Exception(cause.message ?: cause::class.simpleName, cause)

    companion object {
        private const val PAGE_SIZE = 500L

        fun getFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.ENGLISH).format(Date())
            return "nekori_lnreader_backup_$date.zip"
        }
    }
}
