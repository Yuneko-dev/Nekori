package tachiyomi.domain.chapter.model

import kotlinx.serialization.json.JsonObject
import tachiyomi.source.model.SourceMetadata

data class ChapterUpdate(
    val id: Long,
    val mangaId: Long? = null,
    val read: Boolean? = null,
    val bookmark: Boolean? = null,
    val lastPageRead: Long? = null,
    val dateFetch: Long? = null,
    val sourceOrder: Long? = null,
    val url: String? = null,
    val name: String? = null,
    val dateUpload: Long? = null,
    val chapterNumber: Double? = null,
    val scanlator: String? = null,
    val version: Long? = null,
    val memo: JsonObject? = null,
    val sourceMetadata: SourceMetadata.Chapter? = null,
    val thumbnail: ChapterThumbnail? = null,
    val updateThumbnail: Boolean = false,
)

fun Chapter.toChapterUpdate(): ChapterUpdate {
    return ChapterUpdate(
        id,
        mangaId,
        read,
        bookmark,
        lastPageRead,
        dateFetch,
        sourceOrder,
        url,
        name,
        dateUpload,
        chapterNumber,
        scanlator,
        version,
        memo,
        thumbnail = thumbnail,
        updateThumbnail = true,
    )
}
