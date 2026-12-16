package eu.kanade.tachiyomi.data.massimport

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.manga.interactor.MassImport
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeImageRequestInit
import eu.kanade.tachiyomi.jsplugin.model.JsRuntimeMetadata
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.JsRuntime
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.NovelDownloadPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant

/** Real staging/store/worker flows; Android, typed Hermes transport and repository boundaries are substituted. */
class MassImportFlowTest {

    @TempDir
    lateinit var root: File

    private lateinit var previousQueue: List<MassImportJob.Batch>
    private lateinit var graph: AppGraph
    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var directory: UniFile
    private lateinit var cacheDir: File
    private lateinit var storeDir: File
    private val requests = LinkedBlockingQueue<OneTimeWorkRequest>()
    private val storeFiles = ConcurrentHashMap<File, UniFile>()
    private var presentationMocked = false
    private var sourceScope: CoroutineScope? = null
    private var replayRuntime: JsRuntime? = null
    private var replayForwarding: DomainForwarding? = null

    @Suppress("UNCHECKED_CAST")
    private fun queue(): MutableStateFlow<List<MassImportJob.Batch>> =
        MassImportJob::class.java.getDeclaredField("_sharedQueue").apply { isAccessible = true }
            .get(null) as MutableStateFlow<List<MassImportJob.Batch>>

    @BeforeEach
    fun setUp() {
        previousQueue = queue().value
        queue().value = emptyList()
        cacheDir = File(root, "cache").apply { mkdirs() }
        storeDir = File(root, "store").apply { mkdirs() }
        graph = mockk(relaxed = true)
        context = mockk(moreInterfaces = arrayOf(GraphProvider::class)) {
            every { applicationContext } returns this@mockk
            every { (this@mockk as GraphProvider<*>).graph } returns graph
            every { cacheDir } returns this@MassImportFlowTest.cacheDir
            every { externalCacheDir } returns null
        }
        directory = mockk {
            every { findFile(any()) } answers {
                File(storeDir, firstArg<String>()).takeIf { it.exists() }?.let(::storeFile)
            }
            every { createFile(any()) } answers {
                File(storeDir, firstArg<String>()).apply { createNewFile() }.let(::storeFile)
            }
            every { listFiles() } answers { storeDir.listFiles().orEmpty().map(::storeFile).toTypedArray() }
        }
        val storage = mockk<StorageManager> {
            every { getMassImportDirectory() } returns directory
        }
        every { graph.storageManager } returns storage

        workManager = mockk(relaxed = true)
        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(context) } returns workManager
        every { workManager.getWorkInfosByTag(any()) } returns mockk<ListenableFuture<List<WorkInfo>>> {
            every { get() } returns emptyList()
        }
        every {
            workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>())
        } answers {
            requests.add(thirdArg())
            mockk(relaxed = true)
        }
    }

    @AfterEach
    fun tearDown() {
        // The production entrypoints launch on process scopes. Join their children before restoring
        // global services so no pending store write can race the next test's fixture.
        try {
            awaitPersistence()
        } finally {
            sourceScope?.cancel()
            if (presentationMocked) {
                unmockkStatic(
                    "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
                    "tachiyomi.core.common.i18n.LocalizeKt",
                )
            }
            queue().value = previousQueue
            unmockkObject(WorkManager.Companion)
        }
    }

    @Test
    fun `small arrays are records and persist once before enqueue`() {
        val urls = listOf("HTTPS://example.com/Novel//A,B)#tail", "https://example.com/wiki/A_(B,C)")
        MassImportJob.start(context, urls)

        val request = nextRequest()
        val input = request.workSpec.input
        assertEquals(urls, input.getStringArray(MassImportJob.KEY_URLS)?.toList())
        assertEquals(null, input.getString(MassImportJob.KEY_URLS_FILE))
        val batchId = requireNotNull(input.getString(MassImportJob.KEY_BATCH_ID))
        assertEquals(urls, MassImportStore.loadUrls(context, batchId))
        awaitPersistence()
        verify(exactly = 1) { directory.createFile("mi_$batchId.txt") }
    }

    @Test
    fun `array count byte and UTF8 thresholds offload without rescanning records`() {
        val punctuation = "HTTPS://example.com/Novel//A,B)#tail"
        val inputs = listOf(
            List(50) { "$punctuation$it" },
            List(51) { "$punctuation$it" },
            listOf("https://example.com/" + "a".repeat(8_001) + ",B)"),
            listOf("https://example.com/" + "漢".repeat(4_000) + ",B)"),
        )
        for ((index, urls) in inputs.withIndex()) {
            MassImportJob.start(context, urls)
            val request = nextRequest()
            if (index == 0) {
                assertEquals(urls, request.workSpec.input.getStringArray(MassImportJob.KEY_URLS)?.toList())
            } else {
                assertRecordRequest(request, urls)
            }
        }
    }

    @Test
    fun `raw fast path extracts quoted punctuation once then queues records`() {
        val urls = listOf(
            "https://example.com/Novel//A,B)#tail",
            "https://second.example.com/https://nested.example.com/Part_(C,D)",
        )
        val text = "Header,".repeat(15_000) + "\n" + urls.joinToString("\n") { "Title,\"$it\",3" }
        assertTrue(text.length > 100_000)
        MassImportJob.start(context, emptyList(), rawText = text)

        assertRecordRequest(nextRequest(), urls)
    }

    @Test
    fun `picked raw file and pretokenized retry file reach the same worker records`() {
        val urls = listOf("https://example.com/A,B)", "https://example.com/wiki/C_(D,E)")
        val raw = File(root, "picked.txt").apply {
            writeText(urls.joinToString("\n") { "\"$it\",Title" })
        }
        MassImportJob.startFromFile(context, raw)
        assertRecordRequest(nextRequest(), urls)
        assertFalse(raw.exists())

        val records = File(root, "records.txt").apply { writeText(urls.joinToString("\n")) }
        MassImportJob.startFromFile(context, records, preTokenized = true)
        assertRecordRequest(nextRequest(), urls)
        assertFalse(records.exists())
    }

    @Test
    fun `host split passes its unquoted outputs as records`() {
        val first = "https://example.com/A,B)"
        val second = "https://other.example.com/https://nested.example.com/C,D)"
        val raw = File(root, "split.txt").apply { writeText("\"$first\",\"$second\"") }

        MassImportJob.startFromFileSplitByHost(context, raw)

        val byUrl = List(2) { nextRequest() }.associateBy {
            File(requireNotNull(it.workSpec.input.getString(MassImportJob.KEY_URLS_FILE)))
                .readLines().single()
        }
        assertEquals(setOf(first, second), byUrl.keys)
        for ((url, request) in byUrl) assertRecordRequest(request, listOf(url))
        assertFalse(raw.exists())
    }

    @Test
    fun `split overflow and reopened host writers retain complete token bytes`() = runBlocking {
        val urls = (0..301).map { "https://host$it.example.com/A,B)" } +
            "https://host0.example.com/C,D)"
        val raw = File(root, "many-hosts.txt").apply { writeText(urls.joinToString("\n") { "\"$it\"" }) }
        val parts = MassImportJob.splitFileByHost(cacheDir, raw)

        assertEquals(301, parts.size) // 300 hosts plus one shared overflow.
        val emitted = parts.flatMap { part ->
            val staged = File(root, "restaged-${part.name}")
            part.bufferedReader().useLines {
                MassImportJob.stageRecordFile(staged, it, MassImportJob.Companion.InputFormat.Records)
            }
            MassImportJob.recordFileFlow(staged).toList()
        }
        assertEquals(urls.sorted(), emitted.sorted())
        assertFalse(raw.exists())
    }

    @Test
    fun `both unmarked file keys retain old worker count stream and offset units`() = runBlocking {
        for (key in listOf(MassImportJob.KEY_URLS_FILE, MassImportJob.KEY_RAW_TEXT_FILE)) {
            val raw = File(root, "$key.txt").apply {
                writeText("Title,https://example.com/A,B)\nhttps://example.com/Last\n")
            }
            val prepared = MassImportJob.prepareWorkerFile(workDataOf(key to raw.absolutePath))
            val expected = listOf("Title", "https://example.com/A", "B)", "https://example.com/Last")
            assertEquals(expected.size, prepared.total)
            assertEquals(expected, MassImportJob.recordFileFlow(prepared.file).toList())
            assertEquals(expected.drop(2), MassImportJob.recordFileFlow(prepared.file).drop(2).toList())
            assertTrue(raw.exists())
        }
    }

    @Test
    fun `explicit record marker is authoritative for either historical file key`() = runBlocking {
        val records = listOf("HTTPS://example.com/A,B)", "Title", "https://example.com/C_(D,E)")
        for (key in listOf(MassImportJob.KEY_URLS_FILE, MassImportJob.KEY_RAW_TEXT_FILE)) {
            val file = File(root, "marked-$key.txt").apply { writeText(records.joinToString("\n")) }
            val prepared = MassImportJob.prepareWorkerFile(
                workDataOf(key to file.absolutePath, MassImportJob.KEY_TOKEN_RECORDS to true),
            )
            assertEquals(file, prepared.file)
            assertEquals(records.size, prepared.total)
            assertEquals(records, MassImportJob.recordFileFlow(prepared.file).toList())
        }
    }

    @Test
    fun `persisted legacy records keep invalid fields and offset zero resume intent`() {
        val records = listOf("Title", "https://example.com/A,B)", "3", "https://example.com/Last")
        val meta = meta("legacy", progress = 3, total = records.size, status = "Paused")
            .copy(added = 1, skipped = 1, errored = 1)
        MassImportStore.saveUrls(context, meta.id, records)
        MassImportStore.saveMeta(context, meta)
        MassImportStore.appendErrors(context, meta.id, listOf(records[1] to "old error"))
        MassImportJob.restoreActiveJobsFromWorkManager(context)

        MassImportJob.resumeBatch(context, meta.id)

        val request = nextRequest()
        assertRecordRequest(request, records)
        assertEquals(0, request.workSpec.input.getInt(MassImportJob.KEY_RESUME_OFFSET, -1))
        assertTrue(request.workSpec.input.getBoolean(MassImportJob.KEY_IS_RESUME, false))
        val restored = MassImportJob.sharedQueue.value.single { it.id == meta.id }
        assertEquals(listOf(3, 1, 1, 1), listOf(restored.progress, restored.added, restored.skipped, restored.errored))
        assertEquals(listOf(records[1] to "old error"), MassImportStore.loadErrors(context, meta.id))
    }

    @Test
    fun `completed retry decodes CSV before staging without paste parsing`() {
        val urls = listOf("https://example.com/A,B)", "https://other.example.com/C_(D,E)")
        val meta = meta("completed", progress = 2, total = 2, status = "Completed")
        MassImportStore.saveMeta(context, meta)
        MassImportStore.saveUrls(context, meta.id, listOf("https://example.com/not-a-failure"))
        MassImportStore.appendErrors(context, meta.id, urls.map { it to "Error, \"quoted\"" })
        val queued = CompletableFuture<Int>()

        MassImportJob.retryFailed(context, meta.id) { queued.complete(it) }

        assertEquals(2, queued.get(10, TimeUnit.SECONDS))
        assertRecordRequest(nextRequest(), urls)
    }

    @Test
    fun `cancelled retry uses record units for error prefix and overlap tail`() {
        val records = List(550) { index ->
            if (index % 2 == 0) "Title$index" else "https://example.com/A$index,B)"
        }
        val meta = meta("cancelled", progress = 545, total = records.size, status = "Cancelled")
        MassImportStore.saveMeta(context, meta)
        MassImportStore.saveUrls(context, meta.id, records)
        MassImportStore.appendErrors(context, meta.id, listOf(records[1] to "failed before overlap"))
        val queued = CompletableFuture<Int>()

        MassImportJob.retryFailed(context, meta.id) { queued.complete(it) }

        // 545 - (512 + 30) = 3 old records, not 3 recognized URLs.
        val expected = listOf(records[1]) + records.drop(3)
        assertEquals(expected.size, queued.get(10, TimeUnit.SECONDS))
        assertRecordRequest(nextRequest(), expected)
    }

    @Test
    fun `current skipped logs are whole lines while legacy CSV and error logs decode fields`() {
        val url = "https://example.com/A,B)"
        MassImportStore.appendSkipped(context, "current", listOf(url to "unused"))
        assertEquals(listOf(url to ""), MassImportStore.loadSkipped(context, "current"))

        File(storeDir, "mi_legacy_skipped.csv").writeText("\"$url\",Legacy reason\n")
        assertEquals(listOf(url to "Legacy reason"), MassImportStore.loadSkipped(context, "legacy"))
        File(storeDir, "mi_tab_errors.txt").writeText("$url\tLegacy error\n")
        assertEquals(listOf(url to "Legacy error"), MassImportStore.loadErrors(context, "tab"))

        MassImportStore.appendErrors(context, "errors", listOf(url to "Error, \"quoted\""))
        assertEquals(listOf(url to "Error, \"quoted\""), MassImportStore.loadErrors(context, "errors"))
    }

    @Test
    fun `error consumer failure is not silently converted to a successful partial retry`() {
        MassImportStore.appendErrors(context, "errors", listOf("https://example.com/A,B)" to "failed"))
        val failure = IOException("retry sink failed")

        assertSame(
            failure,
            assertThrows(IOException::class.java) {
                MassImportStore.forEachError(context, "errors") { _, _ -> throw failure }
            },
        )
    }

    @Test
    fun `cancelled legacy preparation and host split keep recovery input and remove partial output`() {
        val text = "\"https://example.com/A,B)\"\n\"https://other.example.com/C,D)\""
        val raw = File(root, "cancelled.txt").apply { writeText(text) }
        var checks = 0
        assertThrows(CancellationException::class.java) {
            MassImportJob.prepareWorkerFile(workDataOf(MassImportJob.KEY_RAW_TEXT_FILE to raw.absolutePath)) {
                if (++checks == 4) throw CancellationException("stopped")
            }
        }
        assertEquals(text, raw.readText())
        assertFalse(File(raw.parentFile, "${raw.name}.tokens").exists())
        assertEquals(
            setOf(raw),
            root.listFiles().orEmpty().filter { it.isFile }.toSet(),
            "cancelled preparation must not leave invocation-owned partial files",
        )

        checks = 0
        assertThrows(CancellationException::class.java) {
            MassImportJob.splitFileByHost(cacheDir, raw) {
                if (++checks == 3) throw CancellationException("stopped")
            }
        }
        assertEquals(text, raw.readText())
        assertEquals(emptyList<File>(), cacheDir.listFiles().orEmpty().toList())
    }

    @Test
    fun `cancelled legacy restaging preserves the previous complete tokens and raw input`() {
        val text = "Title,https://example.invalid/new,A)\nhttps://example.invalid/last,B)\n"
        val raw = File(root, "legacy-restage.txt").apply { writeText(text) }
        val previous = "https://example.invalid/previous,A)\nhttps://example.invalid/previous,B)\n"
        val tokens = File(root, "${raw.name}.tokens").apply { writeText(previous) }
        val cancellation = CancellationException("controlled legacy restage cancellation")
        var checks = 0

        assertSame(
            cancellation,
            assertThrows(CancellationException::class.java) {
                MassImportJob.prepareWorkerFile(workDataOf(MassImportJob.KEY_RAW_TEXT_FILE to raw.absolutePath)) {
                    if (++checks == 4) throw cancellation
                }
            },
        )

        assertAll(
            { assertEquals(text, raw.readText(), "interrupted restaging must preserve raw recovery input") },
            {
                assertEquals(
                    previous,
                    tokens.takeIf { it.isFile }?.readText(),
                    "the prior complete tokens still own input",
                )
            },
            {
                assertEquals(
                    setOf(raw, tokens),
                    root.listFiles().orEmpty().filter { it.isFile }.toSet(),
                    "failed legacy restaging must clean only its own partial output",
                )
            },
        )
    }

    enum class UrlWriteFailure {
        Create,
        Write,
        Close,
    }

    enum class RecoveryInput {
        Records,
        RawText,
        PickedFile,
    }

    enum class StagedInputCleanup {
        Cancel,
        Remove,
    }

    @ParameterizedTest
    @EnumSource(UrlWriteFailure::class)
    fun `Resume recovers all 101 records after observable SAF refusal and a missing stored list`(
        failure: UrlWriteFailure,
    ) {
        assertOffloadRecovery(failure, partialStore = false)
    }

    @ParameterizedTest
    @EnumSource(UrlWriteFailure::class)
    fun `Resume does not overwrite complete recovery input with a partial stored list`(failure: UrlWriteFailure) {
        assertOffloadRecovery(failure, partialStore = true)
    }

    @ParameterizedTest
    @EnumSource(RecoveryInput::class, names = ["RawText", "PickedFile"])
    fun `raw and picked input transfer complete Records ownership before a failed SAF copy`(input: RecoveryInput) {
        assertOffloadRecovery(UrlWriteFailure.Create, partialStore = false, input = input)
    }

    @Test
    fun `unpublished partial Records and an old raw cache cannot authorize Resume and are explicitly cleaned`() {
        val id = "incomplete-record-stage"
        val part = File(cacheDir, "mass_import_$id.records.part").apply {
            writeText("https://example.invalid/only-a-prefix,A)\n")
        }
        val legacy = File(cacheDir, "mass_import_$id.txt").apply {
            writeText("Title,\"https://example.invalid/not-a-record,B)\",3\n")
        }
        val legacyTokens = File(cacheDir, "mass_import_$id.txt.tokens").apply { writeText("old adapter") }
        val anotherAttempt = File(cacheDir, "mass_import_$id.records.another-attempt.part").apply {
            writeText("another attempt's unpublished input")
        }
        MassImportStore.saveMeta(context, meta(id, progress = 0, total = 101, status = "Paused"))
        MassImportJob.restoreActiveJobsFromWorkManager(context)

        MassImportJob.resumeBatch(context, id)
        awaitPersistence()

        assertTrue(requests.isEmpty(), "neither a .part nor unmarked old .txt proves complete Records")
        assertEquals(MassImportJob.BatchStatus.Paused, MassImportJob.sharedQueue.value.single().status)
        assertFalse(File(cacheDir, "mass_import_$id.records").exists())
        assertFalse(part.exists(), "an abandoned partial stage is not recovery input")
        assertEquals(
            "another attempt's unpublished input",
            anotherAttempt.takeIf { it.isFile }?.readText(),
            "an ordinary Resume refusal cannot sweep another invocation's scratch",
        )
        MassImportJob.removeBatch(context, id)
        awaitPersistence()
        assertFalse(legacy.exists())
        assertFalse(legacyTokens.exists())
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
        assertEquals(null, MassImportStore.loadMeta(context, id))
    }

    @Test
    fun `failed record publication preserves the last complete file and removes its partial sibling`() {
        val complete = File(root, "complete.records").apply { writeText("https://example.invalid/last,A)\n") }
        var checks = 0

        assertThrows(IOException::class.java) {
            MassImportJob.stageRecordFile(
                complete,
                sequenceOf("https://example.invalid/new,B)", "https://example.invalid/new,C)"),
                MassImportJob.Companion.InputFormat.Records,
            ) {
                if (++checks == 3) throw IOException("stopped before close/publication")
            }
        }

        assertEquals("https://example.invalid/last,A)\n", complete.readText())
        assertFalse(File(root, "${complete.name}.part").exists())
        assertEquals(
            setOf(complete),
            root.listFiles().orEmpty().filter { it.isFile }.toSet(),
            "failed publication must clean its scratch regardless of its invocation-specific name",
        )
    }

    @Test
    fun `overlapping record publication retains the closed winner when another writer fails`() {
        val id = "overlapping-record-publication"
        val records = List(101) { "HTTPS://example.invalid/Novel//A$it,漢)#tail" }
        val complete = File(cacheDir, "mass_import_$id.records")
        val unrelated = File(cacheDir, "mass_import_$id-other.records.attempt.part").apply {
            writeText("another batch's incomplete input")
        }
        MassImportStore.saveUrls(context, id, records)
        MassImportStore.saveMeta(context, meta(id, progress = 0, total = records.size, status = "Paused"))
        MassImportJob.restoreActiveJobsFromWorkManager(context)
        awaitPersistence()

        val winnerClosed = CountDownLatch(1)
        val publishWinner = CountDownLatch(1)
        val loserWriting = CountDownLatch(1)
        val failLoser = CountDownLatch(1)
        val readFailure = IOException("controlled overlapping provider read failure")
        val workers = Executors.newFixedThreadPool(2)
        try {
            // The real Resume -> Resume All admission is source-traced, not driven here. This
            // helper witness controls the publication window without an Android filesystem claim.
            val winner = CompletableFuture.supplyAsync(
                {
                    runCatching {
                        var checks = 0
                        MassImportJob.stageRecordFile(
                            complete,
                            records.asSequence(),
                            MassImportJob.Companion.InputFormat.Records,
                        ) {
                            // Two checks per record, then the check after the writer has closed.
                            if (++checks == 2 * records.size + 1) {
                                winnerClosed.countDown()
                                check(publishWinner.await(10, TimeUnit.SECONDS)) {
                                    "winner publication was not released"
                                }
                            }
                        }
                    }
                },
                workers,
            )
            assertTrue(winnerClosed.await(10, TimeUnit.SECONDS), "winner must close its complete stage before B starts")
            val loser = CompletableFuture.supplyAsync(
                {
                    runCatching {
                        val failingRead = sequence {
                            yieldAll(records.take(7))
                            // Every yielded record has reached the writer; the writer stays open.
                            loserWriting.countDown()
                            check(failLoser.await(10, TimeUnit.SECONDS)) { "failed provider read was not released" }
                            throw readFailure
                        }
                        MassImportJob.stageRecordFile(
                            complete,
                            failingRead,
                            MassImportJob.Companion.InputFormat.Records,
                        )
                    }
                },
                workers,
            )
            assertTrue(
                loserWriting.await(10, TimeUnit.SECONDS),
                "B must hold its prefix writer open during A publication",
            )

            publishWinner.countDown()
            val published = winner.get(10, TimeUnit.SECONDS)
            val beforeFailure = complete.takeIf { it.isFile }?.readLines()
            failLoser.countDown()
            val failed = loser.get(10, TimeUnit.SECONDS)
            val afterFailure = complete.takeIf { it.isFile }?.readLines()
            val settledFiles = cacheDir.listFiles().orEmpty().toSet()

            // On Windows the old shared scratch makes A's rename fail. A Linux rename may
            // instead publish B's open prefix. Neither outcome satisfies closed-input ownership.
            // After both writers settle, use the actual Resume/store path, not a copied request.
            MassImportJob.resumeBatch(context, id)
            awaitPersistence()
            val resumed = requests.poll()
            val batch = MassImportJob.sharedQueue.value.single { it.id == id }
            assertAll(
                {
                    assertTrue(
                        published.isSuccess,
                        "A must publish its own closed complete stage: ${published.exceptionOrNull()}",
                    )
                },
                { assertEquals(records.size, published.getOrNull()?.total) },
                { assertEquals(records.take(100), published.getOrNull()?.preview) },
                { assertEquals(records, beforeFailure, "A cannot publish another attempt's unfinished bytes") },
                { assertSame(readFailure, failed.exceptionOrNull()) },
                { assertEquals(records, afterFailure, "B's failure cleanup cannot delete or alter A's winning input") },
                {
                    assertEquals(
                        setOf(complete, unrelated),
                        settledFiles,
                        "each settled attempt must clean its own scratch",
                    )
                },
                { assertEquals("another batch's incomplete input", unrelated.readText()) },
                {
                    assertNotNull(resumed, "later Resume must still receive all 101 original Records")
                    assertRecordRequest(requireNotNull(resumed), records)
                },
                { assertEquals(records.size, batch.total) },
                { assertEquals(records.take(100), batch.sourceUrls) },
                { assertEquals(records.size, MassImportStore.loadMeta(context, id)?.total) },
            )
        } finally {
            publishWinner.countDown()
            failLoser.countDown()
            workers.shutdownNow()
            try {
                assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS), "staging fixture threads must terminate")
            } finally {
                MassImportJob.removeBatch(context, id)
                awaitPersistence()
            }
        }
    }

    @Test
    fun `Resume cannot promote an ordinary EOF prefix while the stored list is still growing`() {
        val id = "growing-store-recovery"
        val records = List(101) { "HTTPS://example.invalid/Novel//A$it,漢)#tail" }
        val prefix = records.take(7)
        val originalBytes = records.joinToString("\n").toByteArray(Charsets.UTF_8)
        val prefixBytes = prefix.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        val complete = File(cacheDir, "mass_import_$id.records")
        val storedFile = File(storeDir, "mi_$id.txt")
        MassImportStore.saveUrls(context, id, records)
        MassImportStore.saveMeta(context, meta(id, progress = 0, total = records.size, status = "Paused"))
        MassImportJob.restoreActiveJobsFromWorkManager(context)
        awaitPersistence()
        assertFalse(complete.exists())

        val storeMonitor = MassImportStore::class.java.getDeclaredField("ioLock")
            .apply { isAccessible = true }.get(null)
        val prefixVisible = CountDownLatch(1)
        val finishWriter = CountDownLatch(1)
        val unsafeEof = CountDownLatch(1)
        val blockNextOutput = AtomicBoolean(true)
        val recoveryThread = AtomicReference<Thread>()
        val recoveryReads = AtomicInteger()
        val unlockedReads = AtomicInteger()
        val recoveryCloses = AtomicInteger()
        val unlockedCloses = AtomicInteger()
        every { context.cacheDir } answers {
            recoveryThread.compareAndSet(null, Thread.currentThread())
            cacheDir
        }
        val stored = storeFile(storedFile)
        every { stored.openOutputStream() } answers {
            val output = storedFile.outputStream()
            if (!blockNextOutput.compareAndSet(true, false)) {
                output
            } else {
                object : OutputStream() {
                    override fun write(value: Int) = output.write(value)

                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        check(length >= prefixBytes.size) { "first buffered write must contain the selected prefix" }
                        check(Thread.holdsLock(storeMonitor)) { "the producer must own the real Store monitor" }
                        output.write(bytes, offset, prefixBytes.size)
                        output.flush()
                        prefixVisible.countDown()
                        check(finishWriter.await(10, TimeUnit.SECONDS)) { "growing Store writer was not released" }
                        output.write(bytes, offset + prefixBytes.size, length - prefixBytes.size)
                    }

                    override fun close() = output.close()
                }
            }
        }
        every { stored.openInputStream() } answers {
            val input = storedFile.inputStream()
            object : InputStream() {
                override fun read(): Int = input.read().also(::observeRead)

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    input.read(bytes, offset, length).also(::observeRead)

                override fun close() {
                    if (Thread.currentThread() === recoveryThread.get()) {
                        recoveryCloses.incrementAndGet()
                        if (!Thread.holdsLock(storeMonitor)) unlockedCloses.incrementAndGet()
                    }
                    input.close()
                }

                private fun observeRead(count: Int) {
                    if (Thread.currentThread() !== recoveryThread.get()) return
                    recoveryReads.incrementAndGet()
                    if (!Thread.holdsLock(storeMonitor)) unlockedReads.incrementAndGet()
                    if (count == -1 && finishWriter.count > 0L) unsafeEof.countDown()
                }
            }
        }

        val writer = Executors.newSingleThreadExecutor()
        try {
            // The producer uses the actual Store writer, not a second Resume. Its File stream
            // exposes a normal temporary EOF, without throwing a provider/read IOException.
            val saved = CompletableFuture.supplyAsync(
                { MassImportStore.saveUrlsStreaming(context, id, records.asSequence()) },
                writer,
            )
            assertTrue(prefixVisible.await(10, TimeUnit.SECONDS), "producer must expose its prefix before Resume")
            assertEquals(prefix, storedFile.readLines())
            MassImportJob.resumeBatch(context, id)

            // Old code reads the prefix and reaches EOF. Safe code blocks on this exact Store
            // monitor. Either observation releases the producer; no timed sleep chooses a winner.
            val threads = ManagementFactory.getThreadMXBean()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var observedBoundary = false
            while (System.nanoTime() < deadline) {
                if (unsafeEof.count == 0L) {
                    observedBoundary = true
                    break
                }
                val thread = recoveryThread.get()
                val info = thread?.let { threads.getThreadInfo(it.id) }
                if (info?.threadState == Thread.State.BLOCKED &&
                    info.lockInfo?.className == storeMonitor.javaClass.name &&
                    info.lockInfo?.identityHashCode == System.identityHashCode(storeMonitor)
                ) {
                    observedBoundary = true
                    break
                }
                Thread.yield()
            }
            assertTrue(observedBoundary, "Resume must reach temporary EOF or wait on the actual Store monitor")
            finishWriter.countDown()
            assertEquals(records.size, saved.get(10, TimeUnit.SECONDS), "the producer must complete all 101 Records")
            awaitPersistence()
            val firstRequest = requests.poll()
            val firstRecords = complete.takeIf { it.isFile }?.readLines()
            val firstStored = storedFile.takeIf { it.isFile }?.readBytes()
            val firstTotal = MassImportJob.sharedQueue.value.single { it.id == id }.total

            // A wrongly closed seven-record stage must not become authoritative on the next
            // cache-first Resume either. No real WorkManager worker is executed in this fixture.
            MassImportJob.pauseBatch(context, id)
            awaitPersistence()
            MassImportJob.resumeBatch(context, id)
            awaitPersistence()
            val laterRequest = requests.poll()
            val batch = MassImportJob.sharedQueue.value.single { it.id == id }
            assertAll(
                { assertEquals(records, firstRecords, "ordinary EOF during Store replacement is not complete input") },
                {
                    assertArrayEquals(
                        originalBytes,
                        firstStored,
                        "recovery must not replace the good Store with its prefix",
                    )
                },
                { assertEquals(records.size, firstTotal, "a temporary prefix cannot reset the batch total") },
                { assertTrue(recoveryReads.get() > 0, "Resume must consume the actual Store input stream") },
                { assertTrue(recoveryCloses.get() > 0, "Resume must close its actual Store input stream") },
                {
                    assertEquals(
                        0,
                        unlockedReads.get(),
                        "a locked reader open is insufficient: full staging must consume it under ioLock",
                    )
                },
                { assertEquals(0, unlockedCloses.get(), "the recovery reader must close before releasing ioLock") },
                {
                    assertNotNull(firstRequest, "the initial Resume must enqueue all 101 Records")
                    assertRecordRequest(requireNotNull(firstRequest), records)
                },
                {
                    assertNotNull(laterRequest, "later Resume must retain all 101 Records")
                    assertRecordRequest(requireNotNull(laterRequest), records)
                },
                { assertArrayEquals(originalBytes, storedFile.readBytes()) },
                { assertEquals(records.size, batch.total) },
                { assertEquals(records.take(100), batch.sourceUrls) },
                { assertEquals(records.size, MassImportStore.loadMeta(context, id)?.total) },
            )
        } finally {
            finishWriter.countDown()
            writer.shutdownNow()
            try {
                assertTrue(writer.awaitTermination(10, TimeUnit.SECONDS), "Store fixture writer must terminate")
            } finally {
                awaitPersistence()
                MassImportJob.removeBatch(context, id)
                awaitPersistence()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StagedInputCleanup::class)
    fun `explicit batch cleanup removes abandoned attempt parts without touching another batch`(
        cleanup: StagedInputCleanup,
    ) {
        val id = "attempt-cleanup-${cleanup.name.lowercase()}"
        val otherId = "$id-other"
        val inputNames = listOf("mass_import_$id.records", "mass_import_$id.txt", "mass_import_$id.txt.tokens")
        val owned = inputNames.flatMap { name ->
            listOf(name, "$name.part", "$name.first-attempt.part", "$name.second-attempt.part")
        }.map { name -> File(cacheDir, name).apply { writeText("owned input: $name") } }
        val unrelatedNames = inputNames.flatMap { name ->
            listOf(
                name.replace(id, otherId),
                "${name.replace(id, otherId)}.part",
                "${name.replace(id, otherId)}.attempt.part",
                "$name.attempt.part.keep",
            )
        } + listOf("mass_import_$id.records-not-an-input.attempt.part", "mass_import_$id.txt-not-an-input.attempt.part")
        val unrelated = unrelatedNames.associate { name ->
            val contents = "unrelated input: $name"
            File(cacheDir, name).apply { writeText(contents) } to contents
        }
        MassImportStore.saveUrls(context, id, listOf("https://example.invalid/owned,A)"))
        MassImportStore.saveMeta(context, meta(id, progress = 0, total = 1, status = "Paused"))
        MassImportStore.saveUrls(context, otherId, listOf("https://example.invalid/other,B)"))
        MassImportStore.saveMeta(context, meta(otherId, progress = 0, total = 1, status = "Paused"))
        MassImportJob.restoreActiveJobsFromWorkManager(context)
        awaitPersistence()
        val otherMeta = MassImportStore.loadMeta(context, otherId)

        when (cleanup) {
            StagedInputCleanup.Cancel -> MassImportJob.cancelBatch(context, id)
            StagedInputCleanup.Remove -> MassImportJob.removeBatch(context, id)
        }
        awaitPersistence()

        assertAll(
            {
                assertEquals(
                    emptyList<File>(),
                    owned.filter { it.exists() },
                    "explicit cleanup must include abandoned invocation-owned .part siblings",
                )
            },
            {
                for ((file, contents) in unrelated) {
                    assertEquals(contents, file.takeIf { it.isFile }?.readText(), "must retain ${file.name}")
                }
            },
            { assertEquals(otherMeta, MassImportStore.loadMeta(context, otherId)) },
            { assertEquals(listOf("https://example.invalid/other,B)"), MassImportStore.loadUrls(context, otherId)) },
            { assertTrue(requests.isEmpty(), "cleanup must not admit a worker") },
        )
    }

    @Test
    fun `replay error estimates remain positive and bounded without repeated overlap inflation`() {
        var saved = 0
        repeat(20) {
            saved = MassImportJob.importErrorCount(saved, counted = 0, replayed = 2, total = 3)
            assertEquals(2, saved, "re-observing the same overlap must not add it on every resume")
        }
        assertEquals(5, MassImportJob.importErrorCount(saved = 1, counted = 2, replayed = 3, total = 10))
        assertEquals(5, MassImportJob.importErrorCount(saved = 3, counted = 2, replayed = 1, total = 10))
        assertEquals(3, MassImportJob.importErrorCount(saved = 3, counted = 3, replayed = 3, total = 3))
        assertEquals(0, MassImportJob.importErrorCount(saved = 0, counted = 0, replayed = 0, total = 3))
    }

    @Test
    fun `offset zero worker replay retains the previously uncompleted failure for export and retry`() {
        assertReplayFailureRetained(
            records = listOf(
                "https://a.example.invalid/u0,A)",
                "https://b.example.invalid/u1",
                "https://b.example.invalid/u2",
            ),
            progress = 1,
            failedIndex = 0,
            favoriteIndices = listOf(1),
        )
    }

    @Test
    fun `offset zero worker replay preserves earlier errors as well as its new failure`() {
        assertReplayFailureRetained(
            records = listOf(
                "https://a.example.invalid/u0,A)",
                "https://b.example.invalid/old,B)",
                "https://b.example.invalid/u1",
                "https://b.example.invalid/u2",
            ),
            progress = 2,
            failedIndex = 0,
            favoriteIndices = listOf(2),
            previousErrorIndex = 1,
        )
    }

    @Test
    fun `positive offset worker replay retains failures in the baseline overlap window`() {
        // The positive-offset weakness predates the sync; exercise the same retention fix without
        // representing this as another introduced regression. Three records are safely dropped.
        val records = List(550) { index ->
            if (index == 3) "https://a.example.invalid/u3,A)" else "https://b.example.invalid/u$index"
        }
        assertReplayFailureRetained(
            records = records,
            progress = 545,
            failedIndex = 3,
            favoriteIndices = (0..545).filter { it != 3 },
        )
    }

    private fun assertOffloadRecovery(
        failure: UrlWriteFailure,
        partialStore: Boolean,
        input: RecoveryInput = RecoveryInput.Records,
    ) {
        val refuse = AtomicBoolean(true)
        val observedFailures = AtomicInteger()
        every { directory.createFile(match { it.startsWith("mi_") && it.endsWith(".txt") }) } answers {
            if (refuse.get() && failure == UrlWriteFailure.Create) {
                observedFailures.incrementAndGet()
                null
            } else {
                val file = File(storeDir, firstArg<String>()).apply { createNewFile() }
                storeFile(file).also { stored ->
                    every { stored.openOutputStream() } answers {
                        if (!refuse.get()) {
                            file.outputStream()
                        } else {
                            val output = file.outputStream()
                            object : OutputStream() {
                                override fun write(value: Int) {
                                    output.write(value)
                                    if (failure == UrlWriteFailure.Write) failWrite()
                                }

                                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                    if (failure == UrlWriteFailure.Write) {
                                        output.write(bytes, offset, minOf(length, 32))
                                        failWrite()
                                    }
                                    output.write(bytes, offset, length)
                                }

                                override fun close() {
                                    output.close()
                                    if (failure == UrlWriteFailure.Close) failWrite()
                                }

                                private fun failWrite(): Nothing {
                                    observedFailures.incrementAndGet()
                                    throw IOException("controlled SAF ${failure.name.lowercase()} refusal")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Already-extracted Records, not new raw paste: commas, inner slashes, case and closing
        // punctuation must survive persistence/recovery without going through urlTokens again.
        val records = List(101) { "https://example.invalid/Novel//A$it,B)#tail" }
        val authored = records.joinToString("\n") { "Title,\"$it\",3" }
        when (input) {
            RecoveryInput.Records -> MassImportJob.start(context, records)
            RecoveryInput.RawText -> MassImportJob.start(
                context,
                emptyList(),
                rawText = "Header,".repeat(15_000) + "\n" + authored,
            )
            RecoveryInput.PickedFile -> MassImportJob.startFromFile(
                context,
                File(root, "picked-recovery.txt").apply { writeText(authored) },
            )
        }
        awaitPersistence()

        val interrupted = MassImportJob.sharedQueue.value.single()
        assertTrue(observedFailures.get() > 0, "the real URL-list persistence must observe the refusal")
        assertEquals(MassImportJob.BatchStatus.Paused, interrupted.status)
        assertTrue(interrupted.interrupted)
        assertEquals(101, interrupted.total)
        assertEquals(records.take(100), interrupted.sourceUrls)
        assertTrue(requests.isEmpty(), "failed persistence must not authorize a worker")
        assertTrue(MassImportStore.loadUrls(context, interrupted.id).isEmpty())

        // A second persistence refusal must not consume the complete fallback either.
        MassImportJob.resumeBatch(context, interrupted.id)
        awaitPersistence()
        assertEquals(MassImportJob.BatchStatus.Paused, MassImportJob.sharedQueue.value.single().status)
        assertTrue(requests.isEmpty())
        assertEquals(records, File(cacheDir, "mass_import_${interrupted.id}.records").readLines())

        if (partialStore) {
            // Model a provider exposing a stale prefix on recovery (for example after failed
            // partial-file cleanup). It must not replace the complete app-owned recovery input.
            File(storeDir, "mi_${interrupted.id}.txt").writeText(records.take(7).joinToString("\n"))
        }
        refuse.set(false)
        // Exercise restart metadata discovery too, rather than retaining an unpublished full list
        // in the live Batch or reaching directly into a private staging helper.
        queue().value = emptyList()
        MassImportJob.restoreActiveJobsFromWorkManager(context)
        awaitPersistence()
        assertEquals(MassImportJob.BatchStatus.Paused, MassImportJob.sharedQueue.value.single().status)

        MassImportJob.resumeBatch(context, interrupted.id)
        awaitPersistence()

        val resumed = requests.poll()
        assertNotNull(resumed, "Resume must enqueue after SAF recovery without re-pasting the 101st record")
        assertRecordRequest(requireNotNull(resumed), records)
        assertEquals(0, resumed.workSpec.input.getInt(MassImportJob.KEY_RESUME_OFFSET, -1))
        assertTrue(resumed.workSpec.input.getBoolean(MassImportJob.KEY_IS_RESUME, false))
        assertTrue(requests.isEmpty(), "one Resume must enqueue one complete record stream")
        MassImportJob.cancelBatch(context, interrupted.id)
        awaitPersistence()
        assertFalse(File(requireNotNull(resumed.workSpec.input.getString(MassImportJob.KEY_URLS_FILE))).exists())
        assertFalse(File(cacheDir, "mass_import_${interrupted.id}.records.part").exists())
        assertTrue(
            cacheDir.listFiles().orEmpty().isEmpty(),
            "cancellation must clean invocation-owned partial files too",
        )
    }

    private fun assertReplayFailureRetained(
        records: List<String>,
        progress: Int,
        failedIndex: Int,
        favoriteIndices: List<Int>,
        previousErrorIndex: Int? = null,
    ) = runBlocking {
        withTimeout(30_000) {
            mockWorkerPresentation()
            val preferences = InMemoryPreferenceStore()
            val forwarding = DomainForwarding(preferences.getString("replay-forwarding", "[]"))
            val runtime = mockk<JsRuntime>()
            sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            replayRuntime = runtime
            replayForwarding = forwarding
            val plugins = listOf(
                JsPlugin("replay-a", "Replay source A", "https://a.example.invalid", "English", "1"),
                JsPlugin("replay-b", "Replay source B", "https://b.example.invalid", "English", "1"),
            )
            val sources = plugins.map(::replaySource)
            assertNotEquals(sources[0].id, sources[1].id)

            val failedUrl = records[failedIndex]
            val failedPath = URI(failedUrl).rawPath
            val calls = ConcurrentLinkedQueue<String>()
            val loads = ConcurrentLinkedQueue<String>()
            val failures = AtomicInteger()
            val successes = AtomicInteger()
            coEvery { runtime.call(any(), any()) } coAnswers {
                val method = firstArg<String>()
                val payload = Json.parseToJsonElement(secondArg<String>()).jsonObject
                when (method) {
                    "plugin.load" -> {
                        val key = payload.getValue("key").jsonPrimitive.content
                        val plugin = plugins.single { it.id == key }
                        assertEquals(plugin.id, payload.getValue("id").jsonPrimitive.content)
                        loads.add(key)
                        Json.encodeToString(
                            JsRuntimeMetadata(
                                apiVersion = 3,
                                id = plugin.id,
                                name = plugin.name,
                                version = plugin.version,
                                lang = plugin.lang,
                                baseUrl = plugin.baseUrl,
                                defaultContentType = plugin.defaultContentType,
                                contentWarning = plugin.contentWarning,
                                imageRequestInit = JsRuntimeImageRequestInit(),
                            ),
                        )
                    }
                    "plugin.details" -> {
                        val key = requireNotNull(payload["key"]).jsonPrimitive.content
                        val path = requireNotNull(payload["path"]).jsonPrimitive.content
                        calls.add("$key:$path")
                        if (key == "replay-a" && path == failedPath) {
                            failures.incrementAndGet()
                            throw IOException("controlled replay details failure")
                        }
                        check(key == "replay-b") { "Unexpected source call $key:$path" }
                        successes.incrementAndGet()
                        """{"title":"Replay novel","path":"$path","layout":"flat","chapters":[]}"""
                    }
                    else -> error("Unexpected typed RPC: $method")
                }
            }

            val rows = ConcurrentHashMap<Pair<Long, String>, Manga>()
            val nextId = AtomicLong()
            for (index in favoriteIndices) {
                val path = URI(records[index]).rawPath
                rows[sources[1].id to path] = Manga.create().copy(
                    id = nextId.incrementAndGet(),
                    source = sources[1].id,
                    url = path,
                    title = "Already imported",
                    initialized = true,
                    favoriteAt = Instant.fromEpochMilliseconds(1L),
                )
            }
            val repository = mockk<MangaRepository>()
            coEvery { repository.getMangaByUrlAndSourceId(any(), any()) } coAnswers {
                rows[secondArg<Long>() to firstArg<String>()]
            }
            coEvery { repository.insertNetworkManga(any()) } coAnswers {
                firstArg<List<Manga>>().map { incoming ->
                    rows.computeIfAbsent(incoming.source to incoming.url) {
                        incoming.copy(id = nextId.incrementAndGet())
                    }
                }
            }
            coEvery { repository.update(any()) } coAnswers {
                val update = firstArg<MangaUpdate>()
                val entry = rows.entries.single { it.value.id == update.id }
                rows[entry.key] = entry.value.copy(
                    favoriteAt = if (update.isSet(
                            MangaUpdate::favoriteAt,
                        )
                    ) {
                        update.favoriteAt
                    } else {
                        entry.value.favoriteAt
                    },
                )
                true
            }
            val sourceManager = mockk<SourceManager> { every { getAll() } returns sources }
            val sourcePreferences = mockk<SourcePreferences> {
                every { enabledLanguages } returns preferences.getStringSet("replay-languages", setOf("en"))
                every { disabledSources } returns preferences.getStringSet("replay-disabled", emptySet())
            }
            val networkToLocal = NetworkToLocalManga(repository)
            every { graph.sourceManager } returns sourceManager
            every { graph.mangaRepository } returns repository
            every { graph.networkToLocalManga } returns networkToLocal
            every { graph.getMangaByUrlAndSourceId } returns GetMangaByUrlAndSourceId(repository)
            every { graph.massImport } returns
                MassImport(sourceManager, networkToLocal, repository, sourcePreferences, forwarding)
            every { graph.novelDownloadPreferences } returns
                NovelDownloadPreferences(preferences).apply {
                    parallelMassImport().set(2)
                    skipSourceIfFailedXTimes().set(0)
                }
            every { graph.getLibraryManga } returns mockk(relaxed = true)

            val oldErrors = previousErrorIndex?.let { listOf(records[it] to "earlier failure") }.orEmpty()
            assertEquals(progress, favoriteIndices.size + oldErrors.size, "checkpoint tallies must be internally valid")
            assertTrue(failedIndex < progress, "the never-completed record must be inside the suppressed overlap")
            val id = UUID.randomUUID().toString()
            // Seed a valid durable checkpoint, not worker-local counters: the earlier completion
            // was a later record, while failedIndex was still pending. No Android process-kill or
            // first-half/throttle scheduling claim is made by this replay regression.
            MassImportStore.saveUrls(context, id, records)
            MassImportStore.saveMeta(
                context,
                meta(id, progress, records.size, "Running").copy(
                    added = favoriteIndices.size,
                    errored = oldErrors.size,
                    erroredUrls = oldErrors.map { it.first },
                    errorMessages = oldErrors.toMap(),
                ),
            )
            MassImportStore.appendErrors(context, id, oldErrors)
            MassImportJob.restoreActiveJobsFromWorkManager(context)
            assertEquals(MassImportJob.BatchStatus.Paused, MassImportJob.sharedQueue.value.single().status)
            MassImportJob.resumeBatch(context, id)
            val resumed = nextRequest().workSpec.input
            assertEquals((progress - 542).coerceAtLeast(0), resumed.getInt(MassImportJob.KEY_RESUME_OFFSET, -1))
            assertTrue(resumed.getBoolean(MassImportJob.KEY_IS_RESUME, false))
            assertTrue(resumed.getBoolean(MassImportJob.KEY_TOKEN_RECORDS, false))
            assertEquals(records, File(requireNotNull(resumed.getString(MassImportJob.KEY_URLS_FILE))).readLines())

            assertEquals(ListenableWorker.Result.success(), replayWorker(resumed).doWork())
            awaitPersistence()
            val finished = MassImportJob.sharedQueue.value.single { it.id == id }
            assertEquals(MassImportJob.BatchStatus.Completed, finished.status)
            assertEquals(records.size, finished.progress)
            assertTrue(finished.progress <= finished.total, "replay failure must not increment overlap progress again")
            assertTrue(
                finished.errored in 1..finished.total,
                "existing numeric UI gates must see a bounded positive count",
            )
            assertTrue(finished.erroredUrls.containsAll(oldErrors.map { it.first }), "preserve the saved error preview")
            assertEquals(plugins.map { it.id }.toSet(), loads.toSet(), "both real sources must load canonical metadata")
            assertEquals(plugins.size, loads.size, "each source must load exactly once")
            assertEquals(1, failures.get(), "the real JsSource details fetch must have failed for the pending record")
            assertTrue(calls.contains("replay-a:$failedPath"))
            assertTrue(successes.get() > 0, "the replay-b details success branch must still run")
            for (index in favoriteIndices) {
                assertFalse(calls.contains("replay-b:${URI(records[index]).rawPath}"), "favorite must skip without RPC")
            }
            assertEquals(
                records.indices.filter { it != failedIndex }.map { URI(records[it]).rawPath }.toSet(),
                rows.values.filter { it.favorite }.map { it.url }.toSet(),
            )

            // Error retention and clean-batch eligibility must survive another metadata restore,
            // not just a transient live list left by this worker instance.
            queue().value = emptyList()
            MassImportJob.restoreActiveJobsFromWorkManager(context)
            awaitPersistence()
            assertEquals(MassImportJob.BatchStatus.Completed, MassImportJob.sharedQueue.value.single().status)
            assertEquals(finished.errored, MassImportJob.sharedQueue.value.single().errored)

            val expectedErrors = oldErrors.map { it.first } + failedUrl
            val savedErrors = MassImportStore.loadErrors(context, id).map { it.first }
            val copyErrors = MassImportJob.getErroredUrls(context, id)
            val output = ByteArrayOutputStream()
            val exportedCount = MassImportJob.exportBatchErrorsTo(context, id, output)
            val exportedErrors = output.toString(Charsets.UTF_8.name())
                .lineSequence().filter { it.isNotBlank() }.toList()
            val queuedCount = AtomicInteger(-1)
            MassImportJob.retryFailed(context, id) { queuedCount.set(it) }
            awaitPersistence()
            val retry = requests.poll()
            MassImportJob.clearCompleted(context, onlyWithoutErrors = true)
            awaitPersistence()

            assertAll(
                {
                    assertEquals(
                        expectedErrors.toSet(),
                        savedErrors.toSet(),
                        "every real failure needs a durable retry outcome",
                    )
                },
                { assertEquals(expectedErrors.toSet(), copyErrors.toSet()) },
                { assertEquals(expectedErrors.size, exportedCount) },
                {
                    assertEquals(
                        expectedErrors.toSet(),
                        exportedErrors.toSet(),
                        "export must preserve comma/path bytes",
                    )
                },
                {
                    assertEquals(
                        expectedErrors.size,
                        queuedCount.get(),
                        "Retry Failed must actually queue the failed records",
                    )
                },
                {
                    assertNotNull(retry, "Completed must not mean clean when a replayed pending record failed")
                    assertRecordRequest(requireNotNull(retry), expectedErrors)
                },
                {
                    assertTrue(
                        MassImportJob.sharedQueue.value.any { it.id == id },
                        "Clear without errors must not discard replay failure evidence",
                    )
                },
            )
        }
    }

    private fun mockWorkerPresentation() {
        every { context.externalCacheDir } returns cacheDir
        mockkStatic(
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
        )
        presentationMocked = true
        val builder = mockk<NotificationCompat.Builder>(relaxed = true)
        every { builder.build() } returns mockk<Notification>()
        every { context.notificationBuilder(any(), any()) } returns builder
        every { context.stringResource(any<StringResource>()) } returns "Mass import replay"
        every { context.stringResource(any<StringResource>(), *anyVararg()) } returns "Mass import replay"
        every { context.notify(any(), any<Notification>()) } just Runs
        every { context.cancelNotification(any()) } just Runs
    }

    private fun replayWorker(input: Data): MassImportJob {
        val foreground = mockk<ForegroundUpdater> {
            every { setForegroundAsync(any(), any(), any()) } returns Futures.immediateVoidFuture()
        }
        val workerId = UUID.randomUUID()
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns input
            every { id } returns workerId
            every { foregroundUpdater } returns foreground
        }
        return MassImportJob(context, parameters)
    }

    private fun replaySource(plugin: JsPlugin) = JsSource(
        installedPlugin = InstalledJsPlugin(
            plugin = plugin,
            code = "exports.default = {};",
            installedVersion = "1",
            repositoryUrl = "${plugin.baseUrl}/plugins.json",
        ),
        hermesRuntime = checkNotNull(replayRuntime),
        applicationScope = checkNotNull(sourceScope),
        domainForwarding = checkNotNull(replayForwarding),
    )

    private fun assertRecordRequest(request: OneTimeWorkRequest, expected: List<String>) = runBlocking {
        val input = request.workSpec.input
        assertTrue(input.getBoolean(MassImportJob.KEY_TOKEN_RECORDS, false))
        assertEquals(null, input.getStringArray(MassImportJob.KEY_URLS))
        val prepared = MassImportJob.prepareWorkerFile(input)
        assertEquals(expected.size, prepared.total)
        assertEquals(expected, MassImportJob.recordFileFlow(prepared.file).toList())
        val batchId = requireNotNull(input.getString(MassImportJob.KEY_BATCH_ID))
        assertEquals(expected, MassImportStore.loadUrls(context, batchId))
        assertEquals(expected.take(100), MassImportStore.loadUrlsPreview(context, batchId, 100))
    }

    private fun nextRequest(): OneTimeWorkRequest {
        val request = requests.poll(10, TimeUnit.SECONDS)
        assertNotNull(request, "mass import did not enqueue its staged input")
        return requireNotNull(request)
    }

    private fun storeFile(file: File): UniFile = storeFiles.getOrPut(file) {
        mockk {
            every { name } returns file.name
            every { openInputStream() } answers { file.inputStream() }
            every { openOutputStream() } answers { file.outputStream() }
            every { openOutputStream(true) } answers { FileOutputStream(file, true) }
            every { delete() } answers { file.delete() }
        }
    }

    private fun meta(id: String, progress: Int, total: Int, status: String) = MassImportStore.PersistedMeta(
        id = id,
        status = status,
        progress = progress,
        total = total,
        added = 0,
        skipped = 0,
        errored = 0,
    )

    private fun awaitPersistence() = runBlocking {
        withTimeout(10_000) {
            for (name in listOf("persistScope", "metaPersistScope")) {
                val scope = MassImportJob::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .get(null) as CoroutineScope
                val job = requireNotNull(scope.coroutineContext[Job])
                while (true) {
                    val children = job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
            }
        }
    }
}
