package eu.kanade.tachiyomi.data.library

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.interactor.RemoveChapters
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalNovelSource
import java.io.File
import java.io.IOException

class LibraryClearJobCleanupTest {
    @TempDir
    lateinit var cacheDir: File

    private val coverCache = mockk<CoverCache>()
    private val removeChapters = mockk<RemoveChapters>()
    private val repository = mockk<MangaRepository>()
    private val library = mockk<GetLibraryManga>()
    private val graph = mockk<AppGraph>(relaxed = true) {
        every { coverCache } returns this@LibraryClearJobCleanupTest.coverCache
        every { removeChapters } returns this@LibraryClearJobCleanupTest.removeChapters
        every { mangaRepository } returns this@LibraryClearJobCleanupTest.repository
        every { getLibraryManga } returns this@LibraryClearJobCleanupTest.library
    }
    private val context = mockk<Context>(moreInterfaces = arrayOf(GraphProvider::class)) {
        every { applicationContext } returns this@mockk
        every { (this@mockk as GraphProvider<*>).graph } returns graph
    }

    @BeforeEach
    fun setUp() {
        // Only Android presentation is stubbed. The real worker dispatch, chunks, checked helper
        // calls, exception handling and Result production run without Robolectric or a scheduler.
        mockkStatic(
            "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt",
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
        )
        coEvery { any<CoroutineWorker>().setForegroundSafely() } just Runs
        every { context.stringResource(any<StringResource>()) } returns "Cleanup"
        every { context.stringResource(any<StringResource>(), *anyVararg()) } returns "Complete"
        every { context.cancelNotification(any()) } just Runs
        every { context.notify(any(), any<Notification>()) } just Runs
        every { library.notifyChanged() } just Runs
        val builder = mockk<NotificationCompat.Builder>()
        every { builder.setContentTitle(any()) } returns builder
        every { builder.setContentText(any()) } returns builder
        every { builder.setProgress(any(), any(), any()) } returns builder
        every { builder.build() } returns mockk()
        every { context.notificationBuilder(any(), any()) } returns builder
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(
            "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt",
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
        )
    }

    @Test
    fun `requested cover cleanup uses the checked custom inclusive API before clearing cover metadata`() = runTest {
        val remote = Manga.create().copy(id = 11L, source = 72L, thumbnailUrl = "https://example.test/cover")
        val local = remote.copy(id = 12L, source = LocalNovelSource.ID)
        val ids = listOf(remote.id, local.id)
        coEvery { repository.getMangasByIds(ids) } returns listOf(remote, local)
        every { coverCache.deleteFromCacheChecked(remote, true) } just Runs
        coEvery { repository.clearCoversForMangaIds(ids, any()) } just Runs

        assertEquals(ListenableWorker.Result.success(), worker(ids, LibraryClearJob.OP_CLEAR_COVERS).doWork())

        verify(exactly = 1) { coverCache.deleteFromCacheChecked(remote, true) }
        verify(exactly = 0) { coverCache.deleteFromCacheChecked(local, any()) }
        verify(exactly = 0) { coverCache.deleteFromCache(any(), any()) }
        coVerify(exactly = 1) { repository.clearCoversForMangaIds(ids, any()) }
        verify(exactly = 1) { library.notifyChanged() }
    }

    @Test
    fun `requested cover refusal fails the real worker before metadata or later phases`() = runTest {
        val manga = Manga.create().copy(id = 11L, source = 72L)
        coEvery { repository.getMangasByIds(listOf(11L)) } returns listOf(manga)
        every { coverCache.deleteFromCacheChecked(manga, true) } throws IOException("cover refused")

        val result = worker(
            listOf(11L),
            LibraryClearJob.OP_CLEAR_COVERS,
            LibraryClearJob.OP_CLEAR_CHAPTERS,
        ).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        coVerify(exactly = 0) { repository.clearCoversForMangaIds(any(), any()) }
        coVerify(exactly = 0) { removeChapters.awaitByMangaIds(any()) }
        verify(exactly = 0) { context.notify(Notifications.ID_LIBRARY_CLEAR_COMPLETE, any<Notification>()) }
        verify(exactly = 1) { library.notifyChanged() }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `checked chapter helper failure cannot become worker success`(cancelled: Boolean) = runTest {
        val failure = if (cancelled) CancellationException("chapter cancelled") else IOException("chapter refused")
        coEvery { removeChapters.awaitByMangaIds(listOf(11L)) } throws failure
        val worker = worker(listOf(11L), LibraryClearJob.OP_CLEAR_CHAPTERS)

        if (cancelled) {
            assertThrows<CancellationException> { worker.doWork() }
        } else {
            assertEquals(ListenableWorker.Result.failure(), worker.doWork())
        }

        coVerify(exactly = 1) { removeChapters.awaitByMangaIds(listOf(11L)) }
        verify(exactly = 0) { context.notify(Notifications.ID_LIBRARY_CLEAR_COMPLETE, any<Notification>()) }
        verify(exactly = 1) { library.notifyChanged() }
    }

    @Test
    fun `legacy file input is consumed by the real worker and forwards the exact ID snapshot`() = runTest {
        val ids = listOf(3L, Long.MAX_VALUE, 1L)
        val inputFile = File(cacheDir, "clear_job_ids_legacy.txt").apply { writeText(ids.joinToString(",")) }
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns workDataOf(
                "ids_file" to inputFile.absolutePath,
                "operations" to LibraryClearJob.OP_CLEAR_CHAPTERS,
            )
        }
        coEvery { removeChapters.awaitByMangaIds(ids) } just Runs

        assertEquals(ListenableWorker.Result.success(), LibraryClearJob(context, parameters).doWork())

        assertFalse(inputFile.exists())
        coVerify(exactly = 1) { removeChapters.awaitByMangaIds(ids) }
    }

    @Test
    fun `cancellation returned by the first chapter chunk stops the next chunk and completion`() = runTest {
        val ids = (1L..201L).toList()
        val firstChunk = ids.take(200)
        coEvery { removeChapters.awaitByMangaIds(firstChunk) } coAnswers {
            currentCoroutineContext().job.cancel()
        }
        val work = async { worker(ids, LibraryClearJob.OP_CLEAR_CHAPTERS).doWork() }

        assertThrows<CancellationException> { work.await() }

        coVerify(exactly = 1) { removeChapters.awaitByMangaIds(firstChunk) }
        coVerify(exactly = 0) { removeChapters.awaitByMangaIds(listOf(201L)) }
        verify(exactly = 0) { context.notify(Notifications.ID_LIBRARY_CLEAR_COMPLETE, any<Notification>()) }
        verify(exactly = 1) { library.notifyChanged() }
    }

    private fun worker(ids: List<Long>, vararg operations: String): LibraryClearJob {
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns workDataOf(
                "manga_ids" to ids.toLongArray(),
                "operations" to operations.joinToString(","),
            )
        }
        return LibraryClearJob(context, parameters)
    }
}
