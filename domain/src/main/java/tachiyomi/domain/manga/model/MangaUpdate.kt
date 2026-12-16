package tachiyomi.domain.manga.model

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.serialization.json.JsonObject
import mihon.domain.common.PartialUpdate
import kotlin.time.Instant

class MangaUpdate(val id: Long, block: MangaUpdate.() -> Unit = {}) : PartialUpdate() {
    var favoriteAt: Instant? by field(null)
    var lastUpdate: Instant? by field(null)
    var nextUpdate: Instant? by field(null)
    var fetchInterval: Int? by field(null)
    var viewerFlags: Long? by field(null)
    var chapterFlags: Long? by field(null)
    var coverLastModified: Instant? by field(null)
    var notes: String? by field(null)

    // Fork: details the user can edit, and fields set by imports and source changes
    var source: Long? by field(null)
    var url: String? by field(null)
    var title: String? by field(null)
    var alternativeTitles: List<String>? by field(null)
    var artist: String? by field(null)
    var author: String? by field(null)
    var description: String? by field(null)
    var genre: List<String>? by field(null)
    var status: Long? by field(null)
    var thumbnailUrl: String? by field(null)
    var updateStrategy: UpdateStrategy? by field(null)
    var initialized: Boolean? by field(null)
    var version: Long? by field(null)
    var isNovel: Boolean? by field(null)
    var memo: JsonObject? by field(null)

    init {
        block()
    }
}

fun Manga.toMangaUpdate(): MangaUpdate {
    return MangaUpdate(id) {
        source = this@toMangaUpdate.source
        favoriteAt = this@toMangaUpdate.favoriteAt
        lastUpdate = this@toMangaUpdate.lastUpdate
        nextUpdate = this@toMangaUpdate.nextUpdate
        fetchInterval = this@toMangaUpdate.fetchInterval
        viewerFlags = this@toMangaUpdate.viewerFlags
        chapterFlags = this@toMangaUpdate.chapterFlags
        coverLastModified = this@toMangaUpdate.coverLastModified
        url = this@toMangaUpdate.url
        title = this@toMangaUpdate.title
        alternativeTitles = this@toMangaUpdate.alternativeTitles
        artist = this@toMangaUpdate.artist
        author = this@toMangaUpdate.author
        description = this@toMangaUpdate.description
        genre = this@toMangaUpdate.genre
        status = this@toMangaUpdate.status
        thumbnailUrl = this@toMangaUpdate.thumbnailUrl
        updateStrategy = this@toMangaUpdate.updateStrategy
        initialized = this@toMangaUpdate.initialized
        version = this@toMangaUpdate.version
        notes = this@toMangaUpdate.notes
        isNovel = this@toMangaUpdate.isNovel
        memo = this@toMangaUpdate.memo
    }
}
