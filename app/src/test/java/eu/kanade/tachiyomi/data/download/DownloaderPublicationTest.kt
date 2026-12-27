package eu.kanade.tachiyomi.data.download

import android.net.Uri
import android.text.TextUtils
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.translation.TranslationService
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.ChapterContent
import eu.kanade.tachiyomi.source.model.Page
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.app.di.AppBindings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File

class DownloaderPublicationTest {
    @BeforeEach
    fun installAndroidFileHelpers() {
        mockkStatic(Uri::class, TextUtils::class)
        val fileUri = mockk<Uri> { every { scheme } returns "file" }
        every { Uri.fromFile(any()) } returns fileUri
        every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Uri::class, TextUtils::class)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a directory blocking ZIP publication keeps the chapter queued until recovery`(
        collisionAfterStaging: Boolean,
        @TempDir root: File,
    ) = runBlocking {
        val fixture = Fixture(root)
        if (collisionAfterStaging) {
            // The target becomes occupied after the initial lookup and both page writes.
            every { fixture.notifier.onProgressChange(any(), any()) } answers {
                if (fixture.download.pages!!.all { it.status == Page.State.Ready }) fixture.blockTarget()
            }
        } else {
            fixture.blockTarget()
        }

        fixture.runQueue(Download.State.ERROR)

        assertSame(fixture.download, fixture.downloader.queueState.value.single())
        assertEquals("keep", fixture.obstacle.readText())
        assertTrue(fixture.download.error.orEmpty().isNotBlank())
        if (collisionAfterStaging) {
            val staging = fixture.directory.resolve(fixture.name + Downloader.TMP_DIR_SUFFIX)
            assertEquals("<p>1</p>", staging.resolve("001.html").readText())
            assertEquals("<p>2</p>", staging.resolve("002.html").readText())
            assertTrue(staging.resolve(ChapterPolicySidecar.FILE_NAME).length() > 0)
            assertTrue(staging.resolve(COMIC_INFO_FILE).length() > 0)
            val error = fixture.download.error.orEmpty()
            assertTrue(error.startsWith("Chapter ZIP destination already exists"), error)
        }
        verify(exactly = 1) { fixture.notifier.onError(any(), "Chapter", "Novel", 1L) }
        verify(exactly = 0) { fixture.store.remove(any()) }
        coVerify(exactly = 0) { fixture.cache.addChapter(any(), any(), any()) }
        verify(exactly = 0) { fixture.translation.enqueue(any(), any(), any(), any()) }

        // A complete legacy folder becomes available before retry, without a policy sidecar.
        val existing = fixture.directory.resolve(fixture.name)
        assertTrue(existing.mkdir())
        fixture.runQueue(Download.State.ERROR)
        assertTrue(fixture.directory.resolve(fixture.name + Downloader.TMP_DIR_SUFFIX).isDirectory)
        coVerify(exactly = 0) { fixture.cache.addChapter(any(), any(), any()) }
        existing.resolve("001.html").writeText("offline")
        fixture.runQueue(Download.State.DOWNLOADED)

        assertNull(fixture.download.error)
        assertTrue(fixture.downloader.queueState.value.isEmpty())
        assertEquals("offline", existing.resolve("001.html").readText())
        assertEquals("keep", fixture.obstacle.readText())
        verify(exactly = 1) { fixture.store.remove(fixture.download) }
        coVerify(exactly = 1) { fixture.cache.addChapter(fixture.name, any(), fixture.manga) }
        verify(exactly = 0) { fixture.translation.enqueue(any(), any(), any(), any()) }
    }

    private class Fixture(root: File) {
        private val preferences = InMemoryPreferenceStore()
        private val source = mockk<CatalogueSource> {
            every { this@mockk.name } returns "Source"
            every { this@mockk.toString() } returns "Source"
        }
        val manga = Manga.create().copy(id = 1, title = "Novel", source = 3, isNovel = true)
        private val chapter = Chapter.create().copy(id = 2, mangaId = manga.id, name = "Chapter", url = "/chapter")
        val download = Download.from(manga, chapter, source).apply {
            pages = List(2) { Page(it).apply { chapterContent = ChapterContent(html = "<p>$number</p>") } }
        }
        private val provider = DownloadProvider(
            mockk(),
            mockk { every { getDownloadsDirectory() } answers { UniFile.fromFile(root) } },
            LibraryPreferences(preferences),
        )
        val name = provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
        val directory = root.resolve("Source/Novel")
        val obstacle = directory.resolve("$name.zip/other")
        val store = mockk<DownloadStore>(relaxUnitFun = true) {
            coEvery { restore() } returns listOf(download)
        }
        val cache = mockk<DownloadCache>(relaxUnitFun = true)
        val translation = mockk<TranslationService>()
        private val stopped = Channel<Unit>(Channel.UNLIMITED)
        val notifier = mockk<DownloadNotifier>(relaxUnitFun = true) {
            every { onComplete() } answers { stopped.trySend(Unit) }
        }
        val downloader = Downloader(
            context = mockk {
                every { contentResolver.openInputStream(any()) } answers {
                    directory.resolve(name).resolve("001.html").inputStream()
                }
            },
            provider = provider,
            cache = cache,
            sourceManager = mockk(),
            novelDownloadPreferences = NovelDownloadPreferences(preferences).apply {
                downloadChapterImages().set(false)
            },
            translationPreferences = TranslationPreferences(preferences).apply {
                translationEnabled().set(true)
                autoTranslateDownloads().set(true)
            },
            translationService = translation,
            xml = AppBindings.providesXML(),
            getCategories = mockk { coEvery { await(manga.id) } returns emptyList() },
            getTracks = mockk { coEvery { await(manga.id) } returns emptyList() },
            getManga = mockk { coEvery { await(manga.id) } returns manga },
            getChapter = mockk { coEvery { await(chapter.id) } returns chapter },
            networkHelper = mockk(),
            videoChapterDownloader = mockk(),
            store = store,
            notifier = notifier,
            chapterImageEmbedder = mockk(),
        )

        fun blockTarget() {
            checkNotNull(obstacle.parentFile).mkdirs()
            obstacle.writeText("keep")
        }

        suspend fun runQueue(expected: Download.State) = withTimeout(15_000) {
            downloader.queueState.first { it.isNotEmpty() }
            val terminal = async(Dispatchers.Unconfined) {
                // Ignore the previous run's error when retrying the same queue item.
                download.statusFlow.drop(1).first { it == Download.State.DOWNLOADED || it == Download.State.ERROR }
            }
            assertNotNull(downloader.start())
            stopped.receive()
            assertEquals(expected, terminal.await(), download.error)
            assertEquals(expected, download.status, download.error)
        }
    }
}
