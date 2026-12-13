package eu.kanade.tachiyomi.source.model

import android.net.Uri
import eu.kanade.tachiyomi.network.ProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import tachiyomi.source.model.SourceMetadata

@Serializable
open class Page(
    val index: Int,
    val url: String = "",
    var imageUrl: String? = null,
    @Transient var uri: Uri? = null, // Deprecated but can't be deleted due to extensions
) : ProgressListener {

    /**
     * Novel text content. This is a body property (not a constructor parameter)
     * to preserve binary compatibility with extensions compiled against the
     * upstream 4-param Page(index, url, imageUrl, uri) constructor.
     */
    @Transient
    var chapterContent: ChapterContent? = null
        set(value) {
            field = value
            chapterPolicy = value?.policy
        }

    /** Retained separately so dropping no-cache HTML does not discard document/cache policy. */
    @Transient
    var chapterPolicy: ChapterContentPolicy? = null
        private set

    /** Opaque parent novel identity for sources whose chapter call also needs its work path. */
    @Transient
    var workPath: String? = null

    /** Null is unhydrated/omitted; an empty value is authoritative absence of persisted type hints. */
    @Transient
    var contentHints: SourceMetadata.ContentHints? = null

    /** Compatibility view for text-only consumers; chapter policy stays on the page. */
    var text: String?
        get() = chapterContent?.html
        set(value) {
            val policy = chapterPolicy
            chapterContent = value?.let { policy?.withHtml(it) ?: ChapterContent.fromLegacy(it) }
            if (value == null) chapterPolicy = policy
        }

    /** Preserve typed state during reindexing, including policy whose no-cache HTML was discarded. */
    fun copyChapterContentFrom(page: Page) {
        chapterContent = page.chapterContent
        chapterPolicy = page.chapterPolicy
        contentHints = page.contentHints
    }

    val number: Int
        get() = index + 1

    @Transient
    private val _statusFlow = MutableStateFlow<State>(State.Queue)

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State
        get() = _statusFlow.value
        set(value) {
            _statusFlow.value = value
        }

    /** Changes the state only if another page loader has not already moved it forward. */
    fun tryClaim(from: State, to: State): Boolean = _statusFlow.compareAndSet(from, to)

    @Transient
    private val _progressFlow = MutableStateFlow(0)

    @Transient
    val progressFlow = _progressFlow.asStateFlow()
    var progress: Int
        get() = _progressFlow.value
        set(value) {
            _progressFlow.value = value
        }

    override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
        progress = if (contentLength > 0) {
            (100 * bytesRead / contentLength).toInt()
        } else {
            -1
        }
    }

    sealed interface State {
        data object Queue : State
        data object LoadPage : State
        data object DownloadImage : State
        data object Ready : State
        data class Error(val error: Throwable) : State
    }
}
