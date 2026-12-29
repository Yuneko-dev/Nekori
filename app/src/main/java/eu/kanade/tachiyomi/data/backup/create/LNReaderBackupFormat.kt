package eu.kanade.tachiyomi.data.backup.create

import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable
import mihon.core.archive.EpubWriter
import mihon.core.archive.HtmlAssetRewriter
import mihon.core.archive.NOVEL_IMAGE_SCHEME
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.model.History
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.novel.model.NovelLayout
import tachiyomi.domain.novel.model.NovelStructureSnapshot
import java.net.URLDecoder
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlin.time.toJavaInstant

/**
 * The files of an LNReader backup in format 2, which LNReader 2.1.1 and newer read:
 * ```
 * backup.zip
 * ├── Version.json
 * ├── Category.json
 * ├── Plugins.json                 (section "plugins")
 * ├── plugins.zip                  {pluginId}/index.js, custom.js, custom.css
 * ├── novel-files.zip              {pluginId}/{novelId}/{chapterId}/index.html (section "downloadedFiles")
 * ├── Covers/{novelId}
 * └── NovelAndChapters/{novelId}.json
 * ```
 * LNReader writes the JSON fields into database columns of the same name, so names and types have to match.
 */
internal object LNReaderBackupFormat {
    const val FORMAT_VERSION = 2

    /** The LNReader release whose format is written. */
    const val APP_VERSION = "2.1.5"

    const val LOCAL_PLUGIN_ID = "local"

    /** LNReader shows uncategorized novels in the category with this id. */
    const val DEFAULT_CATEGORY_ID = 1L

    /** LNReader's own categories take the ids 1 (default) and 2 (local). */
    const val FIRST_CATEGORY_ID = 3L

    /** Android 9 and older can't open a zip without entries. LNReader removes this file after a restore. */
    const val EMPTY_SECTION_MARKER = ".lnreader-empty-section"

    @Serializable
    data class Version(
        val appVersion: String,
        val formatVersion: Int,
        val sections: Sections,
    )

    @Serializable
    data class Sections(
        val library: Boolean,
        val settings: Boolean,
        val plugins: Boolean,
        val downloadedFiles: Boolean,
    )

    @Serializable
    data class Novel(
        val id: Long,
        val path: String,
        val pluginId: String,
        val name: String,
        val cover: String?,
        val summary: String?,
        val author: String?,
        val artist: String?,
        val status: String,
        val genres: String?,
        val inLibrary: Boolean,
        val isLocal: Boolean,
        val totalPages: Long,
        val chapters: List<NovelChapter>,
    )

    @Serializable
    data class NovelChapter(
        val id: Long,
        val novelId: Long,
        val path: String,
        val name: String,
        val releaseTime: String?,
        val readTime: String?,
        val bookmark: Boolean,
        val unread: Boolean,
        val isDownloaded: Boolean,
        val updatedTime: String?,
        val chapterNumber: Double?,
        val page: String,
        val position: Int,
        val progress: Int,
        val scanlator: String?,
        val timeSpent: Long,
    )

    @Serializable
    data class NovelCategory(
        val id: Long,
        val name: String,
        val sort: Long,
        val novelIds: List<Long>,
    )

    @Serializable
    data class Plugin(
        val id: String,
        val name: String,
        val site: String,
        val lang: String,
        val version: String,
        val url: String,
        val iconUrl: String,
        val customJS: String?,
        val customCSS: String?,
    )

    fun novelFilePath(novelId: Long) = "NovelAndChapters/$novelId.json"

    fun coverFilePath(novelId: Long) = "Covers/$novelId"

    fun chapterFilePath(pluginId: String, novelId: Long, chapterId: Long) = "$pluginId/$novelId/$chapterId/index.html"

    fun novel(
        manga: Manga,
        pluginId: String,
        chapters: List<Chapter>,
        structure: NovelStructureSnapshot?,
        history: List<History>,
        downloadedChapterIds: Set<Long>,
        hasCoverFile: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Novel = Novel(
        id = manga.id,
        path = manga.url,
        pluginId = pluginId,
        name = manga.title,
        cover = when {
            // LNReader takes any cover that isn't a web address from Covers/.
            hasCoverFile -> "/Novels/$pluginId/${manga.id}/cover.png"
            else -> manga.thumbnailUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        },
        summary = manga.description,
        author = manga.author,
        artist = manga.artist,
        status = status(manga.status),
        genres = manga.genre?.filter(String::isNotBlank)?.takeIf { it.isNotEmpty() }?.joinToString(","),
        inLibrary = true,
        isLocal = pluginId == LOCAL_PLUGIN_ID,
        totalPages = structure?.takeIf { it.layout == NovelLayout.PAGED }?.totalPages ?: 0,
        chapters = chapters(chapters, structure, history, downloadedChapterIds, zone),
    )

    private fun chapters(
        chapters: List<Chapter>,
        structure: NovelStructureSnapshot?,
        history: List<History>,
        downloadedChapterIds: Set<Long>,
        zone: ZoneId,
    ): List<NovelChapter> {
        val historyByChapter = history.associateBy { it.chapterId }
        // LNReader goes from page to page by number, so the chapters of a novel in volumes share a single page.
        val pageByChapter = structure
            ?.takeIf { it.layout == NovelLayout.PAGED }
            ?.sections
            ?.flatMap { section -> section.chapterIds.map { it to section.name } }
            ?.toMap()
            .orEmpty()
        // LNReader counts from the oldest chapter. Here only the pages of paged novels are stored in that order,
        // with the last page first, see pagedSourceOrder.
        val ordered = if (structure?.layout == NovelLayout.PAGED) {
            chapters.sortedWith(
                compareBy({ pageByChapter[it.id]?.toLongOrNull() ?: FIRST_PAGE }, { it.sourceOrder }),
            )
        } else {
            chapters.sortedByDescending { it.sourceOrder }
        }
        val nextPosition = mutableMapOf<String, Int>()
        return ordered.map { chapter ->
            val page = pageByChapter[chapter.id]?.takeIf(String::isNotBlank) ?: DEFAULT_PAGE
            val position = nextPosition.getOrDefault(page, 0)
            nextPosition[page] = position + 1
            val read = historyByChapter[chapter.id]
            NovelChapter(
                id = chapter.id,
                novelId = chapter.mangaId,
                path = chapter.url,
                name = chapter.name,
                releaseTime = chapter.dateUpload?.let(::releaseTime),
                readTime = read?.readAt?.let { readTime(it, zone) },
                bookmark = chapter.bookmark,
                unread = !chapter.read,
                isDownloaded = chapter.id in downloadedChapterIds,
                // A time here would list the chapter as a new update.
                updatedTime = null,
                chapterNumber = chapter.chapterNumber.takeIf { chapter.isRecognizedNumber },
                page = page,
                position = position,
                progress = chapter.lastPageRead.coerceIn(0, 100),
                scanlator = chapter.scanlator?.ifBlank { null },
                timeSpent = read?.readDuration?.coerceAtLeast(0) ?: 0,
            )
        }
    }

    /**
     * @param novelIds the exported novels
     * @param categoryIdsByNovel the categories of each novel; without [categories] every novel is uncategorized
     */
    fun categories(
        categories: List<Category>,
        novelIds: Collection<Long>,
        categoryIdsByNovel: Map<Long, List<Long>>,
    ): List<NovelCategory> {
        val userCategories = categories.filterNot(Category::isSystemCategory).sortedBy { it.order }
        val userCategoryIds = userCategories.mapTo(HashSet()) { it.id }
        val uncategorized = novelIds.filter { id -> categoryIdsByNovel[id].orEmpty().none(userCategoryIds::contains) }
        return listOf(NovelCategory(DEFAULT_CATEGORY_ID, "Default", DEFAULT_CATEGORY_ID, uncategorized)) +
            userCategories.mapIndexed { index, category ->
                NovelCategory(
                    id = FIRST_CATEGORY_ID + index,
                    name = category.name,
                    sort = FIRST_CATEGORY_ID + index,
                    novelIds = novelIds.filter { category.id in categoryIdsByNovel[it].orEmpty() },
                )
            }
    }

    fun plugin(installed: InstalledJsPlugin): Plugin = with(installed.plugin) {
        Plugin(
            id = id,
            name = name,
            site = baseUrl,
            lang = lang,
            version = installed.installedVersion,
            url = url,
            iconUrl = assets.iconUrl,
            customJS = assets.customJSUrl,
            customCSS = assets.customCSSUrl,
        )
    }

    /** The runtime reports this since 0.2.0. A plugin cached before that needs Nekori if it imports its modules. */
    fun runsInLnReader(installed: InstalledJsPlugin): Boolean =
        installed.isLNReader ?: !NEKORI_MODULE.containsMatchIn(installed.code)

    /**
     * Puts the images of a chapter into its HTML. LNReader refers to saved images by a path with the novel and
     * chapter id, and a restore gives both a new id.
     */
    suspend fun embedImages(html: String, readImage: suspend (String) -> ByteArray?): String {
        if (NOVEL_IMAGE_SCHEME !in html) return html
        val images = HtmlAssetRewriter.extractImageUrls(html)
            .filter { it.startsWith(NOVEL_IMAGE_SCHEME) }
            .mapNotNull { url ->
                val path = URLDecoder.decode(url.removePrefix(NOVEL_IMAGE_SCHEME), "UTF-8")
                readImage(path)?.let { url to "data:${imageType(path, it)};base64,${Base64.encode(it)}" }
            }
            .toMap()
        return HtmlAssetRewriter.rewriteImageUrls(html, toScheme = images::get)
    }

    private fun imageType(path: String, bytes: ByteArray): String =
        when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "svg" -> "image/svg+xml"
            "avif" -> "image/avif"
            else -> EpubWriter.detectImageType(bytes).first
        }

    private fun status(status: Long): String = when (status.toInt()) {
        SManga.ONGOING -> "Ongoing"
        SManga.COMPLETED -> "Completed"
        SManga.LICENSED -> "Licensed"
        SManga.PUBLISHING_FINISHED -> "Publishing Finished"
        SManga.CANCELLED -> "Cancelled"
        SManga.ON_HIATUS -> "On Hiatus"
        else -> "Unknown"
    }

    private fun releaseTime(time: Instant): String =
        RELEASE_TIME.format(time.toJavaInstant().atOffset(ZoneOffset.UTC))

    /** LNReader stores `datetime('now','localtime')` and compares it as text. */
    private fun readTime(time: Instant, zone: ZoneId): String = READ_TIME.format(time.toJavaInstant().atZone(zone))

    private const val DEFAULT_PAGE = "1"
    private const val FIRST_PAGE = 1L
    private val NEKORI_MODULE = Regex("""\brequire\(\s*["'`]@nekori/""")
    private val RELEASE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)
    private val READ_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
}
