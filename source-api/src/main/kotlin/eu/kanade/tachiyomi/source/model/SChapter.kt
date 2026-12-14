@file:Suppress("PropertyName")

package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject
import java.io.Serializable

interface SChapter : Serializable {

    var url: String

    var name: String

    var chapter_number: Float

    var scanlator: String?

    var date_upload: Long

    var locked: Boolean

    // TODO(content-access): add canonical Open/Unlocked/Locked/Scheduled after thumbnail support.
    var thumbnail: Thumbnail?

    class Thumbnail(val url: String, val aspectRatio: Double = 1.0)

    /** Local reading state supplied by the app for existing chapters. */
    var read: Boolean

    var last_page_read: Int

    /**
     * Extra metadata associated with the chapter.
     *
     * The JSON object is not visible to users and intended for internal or source-specific
     * purposes. Apps may define their own namespaced keys (e.g., `"mihon.*"`) for sources to populate.
     *
     * This allows apps to attach and ask for custom information without affecting the visible
     * chapter data.
     */
    var memo: JsonObject

    fun copyFrom(other: SChapter) {
        name = other.name
        url = other.url
        date_upload = other.date_upload
        chapter_number = other.chapter_number
        scanlator = other.scanlator
        locked = other.locked
        memo = other.memo
        thumbnail = other.thumbnail
    }

    companion object {
        fun create(): SChapter {
            return SChapterImpl()
        }
    }
}
