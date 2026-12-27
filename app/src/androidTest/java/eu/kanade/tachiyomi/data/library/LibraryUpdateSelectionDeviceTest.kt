package eu.kanade.tachiyomi.data.library

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import eu.kanade.tachiyomi.source.awaitInitialized
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LibraryUpdateSelectionDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager by lazy { WorkManager.getInstance(context) }
    private val selected = LongArray(501) { it.toLong() + 1 }

    @Before
    fun isolatedLibraryOnly() {
        assumeTrue(context.packageName == "app.yuneko.nekori.dev.upstreamqa")
        runBlocking {
            check(context.appGraph.sourceManager.awaitInitialized())
            check(context.appGraph.getLibraryManga.awaitForUpdate().isEmpty())
        }
    }

    @Test
    fun lostOrTruncatedSelectionFailsBeforeGeneralUpdate() = runBlocking {
        val timestamp = context.appGraph.libraryPreferences.lastUpdatedTimestamp
        val initial = timestamp.get()
        for (damage in listOf("removed", "truncated", "missingKeys")) {
            val id = UUID.randomUUID()
            val input = Data.Builder()
            val file = checkNotNull(LibraryUpdateSelection.write(input, context.cacheDir, id, selected))
            try {
                val data = input.build()
                repeat(2) {
                    val read = LibraryUpdateSelection.read(data, context.cacheDir, id)
                    assertArrayEquals(selected, (read as LibraryUpdateSelection.Selected).ids)
                }
                when (damage) {
                    "removed" -> check(file.delete())
                    "truncated" -> file.writeText(file.readText().dropLast(1))
                }
                val request = OneTimeWorkRequestBuilder<LibraryUpdateJob>()
                    .setId(id)
                    .addTag("LibraryUpdate-selected")
                    .setInputData(if (damage == "missingKeys") Data.EMPTY else data)
                    .build()
                manager.enqueue(request).result.get(10, TimeUnit.SECONDS)
                assertEquals(damage, WorkInfo.State.FAILED, awaitState(id))
                assertEquals(initial, timestamp.get())
                if (damage == "truncated") awaitDeletion(file)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun realWorkManagerCleansSelectionOnlyAfterSuccessOrCancellation() = runBlocking {
        for (cancel in listOf(false, true)) {
            val id = UUID.randomUUID()
            val input = Data.Builder()
            val file = checkNotNull(LibraryUpdateSelection.write(input, context.cacheDir, id, selected))
            val request = OneTimeWorkRequestBuilder<LibraryUpdateJob>()
                .setId(id)
                .addTag("LibraryUpdate-selected")
                .setInputData(input.build())
                .apply { if (cancel) setInitialDelay(1, TimeUnit.HOURS) }
                .build()
            try {
                assertTrue(LibraryUpdateSelection.enqueue(manager, id, file) { manager.enqueue(request) })
                if (cancel) {
                    assertTrue(file.isFile)
                    manager.cancelWorkById(id).result.get(10, TimeUnit.SECONDS)
                }
                assertEquals(if (cancel) WorkInfo.State.CANCELLED else WorkInfo.State.SUCCEEDED, awaitState(id))
                awaitDeletion(file)
            } finally {
                manager.cancelWorkById(id).result.get(10, TimeUnit.SECONDS)
                file.delete()
            }
        }
    }

    private suspend fun awaitState(id: UUID) = withTimeout(25_000) {
        checkNotNull(manager.getWorkInfoByIdFlow(id).first { it?.state?.isFinished == true }).state
    }

    private suspend fun awaitDeletion(file: File) = withTimeout(5_000) {
        while (file.exists()) delay(25)
    }
}
