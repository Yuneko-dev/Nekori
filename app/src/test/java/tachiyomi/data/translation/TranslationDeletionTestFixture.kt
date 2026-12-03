package tachiyomi.data.translation

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.mockk.every
import io.mockk.mockk
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.model.TranslationLocator
import java.io.File

/** Stateful provider fake shared by the repository and real NovelInfo action regressions. */
internal class TranslationDeletionTestFixture(
    filesDir: File,
    val languages: List<String> = listOf("en"),
    private val caseInsensitiveLookup: Boolean = false,
    private val freshLookupHandles: Boolean = caseInsensitiveLookup,
    private val lookupUsesDistinctUri: Boolean = false,
) {
    val deletionOrder = mutableListOf<String>()
    val root = node("translations", directory = true)
    val source = node("Source", directory = true)
    val novel = node("Novel", directory = true)
    private val languageNodes = languages.associateWith { node(it, directory = true) }

    val context = mockk<Context> {
        every { this@mockk.filesDir } returns filesDir
    }
    private val storage = mockk<StorageManager> {
        every { getTranslationsDirectory() } returns root.file
    }

    init {
        root.add(source)
        source.add(novel)
        languageNodes.values.forEach(novel::add)
    }

    fun repository() = TranslatedChapterRepositoryImpl(context, storage)

    fun language(language: String): Node = languageNodes.getValue(language)

    fun addChapterFiles(language: String, locator: TranslationLocator): List<Node> {
        val base = translationChapterFileBase(locator)
        return listOf(".previous", ".html.saving", ".tmp.new", ".tmp.old", ".html.tmp", ".html")
            .map { suffix -> addFile(language, "$base$suffix") }
    }

    fun addFile(
        language: String,
        name: String,
        rejectDeletion: Boolean = false,
        content: String = "<p>Translation</p>",
    ): Node = node(name, directory = false, rejectDeletion = rejectDeletion, content = content)
        .also(language(language)::add)

    fun node(
        name: String,
        directory: Boolean,
        rejectDeletion: Boolean = false,
        content: String = "",
    ): Node = Node(
        name,
        directory,
        deletionOrder,
        rejectDeletion,
        content,
        caseInsensitiveLookup,
        freshLookupHandles,
        lookupUsesDistinctUri,
    )

    class Node(
        var name: String,
        private val directory: Boolean,
        private val deletionOrder: MutableList<String>,
        var rejectDeletion: Boolean,
        var content: String,
        private val caseInsensitiveLookup: Boolean,
        private val freshLookupHandles: Boolean,
        private val lookupUsesDistinctUri: Boolean,
    ) {
        var present = true
        var nullListing = false
        var listFailure: Exception? = null
        var deleteFailure: Exception? = null
        var readFailure: Exception? = null
        var keepAfterDelete = false
        var onDelete: () -> Unit = {}
        val children = mutableListOf<Node>()
        private var parent: Node? = null
        private val uri = mockk<Uri>()
        val file = mockk<UniFile>(relaxed = true)

        init {
            configure(file)
        }

        // TreeDocumentFile.findFile can return a fresh handle whose cached name is the requested
        // spelling, while enumeration reports the actual display name for the very same URI.
        private fun lookupHandle(displayName: String): UniFile = mockk<UniFile>(relaxed = true).also {
            val handleUri = if (lookupUsesDistinctUri && displayName != name) mockk<Uri>() else uri
            configure(it, displayName, handleUri)
        }

        private fun configure(handle: UniFile, displayName: String? = null, handleUri: Uri = uri) {
            every { handle.name } answers { displayName ?: name }
            every { handle.uri } returns handleUri
            every { handle.parentFile } answers { parent?.file }
            every { handle.isDirectory } returns directory
            every { handle.isFile } returns !directory
            every { handle.exists() } answers { present }
            every { handle.length() } answers { content.length.toLong() }
            every { handle.listFiles() } answers {
                listFailure?.let { throw it }
                if (nullListing) null else children.filter { it.present }.map { it.file }.toTypedArray()
            }
            every { handle.findFile(any()) } answers {
                listFailure?.let { throw it }
                val requested = firstArg<String>()
                val child = children.firstOrNull {
                    it.present && it.name.equals(requested, ignoreCase = caseInsensitiveLookup)
                }
                when {
                    nullListing || child == null -> null
                    freshLookupHandles -> child.lookupHandle(requested)
                    else -> child.file
                }
            }
            every { handle.delete() } answers {
                deletionOrder += name
                deleteFailure?.let { throw it }
                onDelete()
                if (rejectDeletion || children.any { it.present }) {
                    false
                } else {
                    if (!keepAfterDelete) present = false
                    true
                }
            }
            every { handle.openInputStream() } answers {
                readFailure?.let { throw it }
                content.byteInputStream()
            }
            // Read-back must also work with providers that cannot promote a surviving backup.
            every { handle.renameTo(any()) } returns false
        }

        fun add(child: Node) {
            child.parent = this
            children += child
        }
    }
}

internal fun translationChapterFileBase(locator: TranslationLocator): String {
    val reserved = 1 + 8 + ".html.tmp".length
    val sanitized = DiskUtil.buildValidFilename(locator.chapterName, DiskUtil.MAX_FILE_NAME_BYTES - reserved)
    return sanitized.ifEmpty { "chapter" } + "_" + Hash.md5(locator.chapterUrl).take(8)
}
