package eu.kanade.tachiyomi.data.massimport

import android.content.Context
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real staging/store/record readers, with only SAF and WorkManager's Android services substituted. */
class MassImportFlowTest {

    @TempDir
    lateinit var root: File

    private lateinit var previousInjekt: InjektScope
    private lateinit var previousQueue: List<MassImportJob.Batch>
    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var directory: UniFile
    private lateinit var cacheDir: File
    private lateinit var storeDir: File
    private val requests = LinkedBlockingQueue<OneTimeWorkRequest>()
    private val storeFiles = ConcurrentHashMap<File, UniFile>()

    @Suppress("UNCHECKED_CAST")
    private fun queue(): MutableStateFlow<List<MassImportJob.Batch>> =
        MassImportJob::class.java.getDeclaredField("_sharedQueue").apply { isAccessible = true }
            .get(null) as MutableStateFlow<List<MassImportJob.Batch>>

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        previousQueue = queue().value
        queue().value = emptyList()
        cacheDir = File(root, "cache").apply { mkdirs() }
        storeDir = File(root, "store").apply { mkdirs() }
        context = mockk {
            every { applicationContext } returns this@mockk
            every { cacheDir } returns this@MassImportFlowTest.cacheDir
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
        Injekt = InjektScope(DefaultRegistrar()).also { it.addSingleton(storage) }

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
            queue().value = previousQueue
            unmockkObject(WorkManager.Companion)
            Injekt = previousInjekt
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

        checks = 0
        assertThrows(CancellationException::class.java) {
            MassImportJob.splitFileByHost(cacheDir, raw) {
                if (++checks == 3) throw CancellationException("stopped")
            }
        }
        assertEquals(text, raw.readText())
        assertEquals(emptyList<File>(), cacheDir.listFiles().orEmpty().toList())
    }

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
