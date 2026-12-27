package tachiyomi.domain.storage.service

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

class StorageManagerTest {

    @BeforeEach
    fun setUp() {
        mockkStatic(Uri::class)
        mockkStatic(UniFile::class)
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(UniFile::class)
        unmockkStatic(Uri::class)
    }

    @Test
    fun `directory size includes nested files`() {
        val first = file(100)
        val second = file(50)
        val nested = directory(second)

        directory(first, nested).sizeInBytes() shouldBe 150L
    }

    @Test
    fun `managed directory lookups reuse cached directory while it exists and refresh when deleted`() {
        var firstExists = true
        val first = directory { firstExists }
        val replacement = directory()
        val parent = mockk<UniFile>()
        every { parent.exists() } returns true
        every { parent.findFile("downloads") } returnsMany listOf(first, replacement)
        val manager = manager(parent)

        manager.getDownloadsDirectory() shouldBe first
        manager.getDownloadsDirectory() shouldBe first

        firstExists = false
        manager.getDownloadsDirectory() shouldBe replacement

        verify(exactly = 2) { parent.findFile("downloads") }
        verify(exactly = 0) { parent.createDirectory(any()) }
    }

    @Test
    fun `concurrent managed directory lookups create the missing directory once`() {
        val parent = mockk<UniFile>()
        val created = directory()
        val current = AtomicReference<UniFile?>()
        val creating = CountDownLatch(1)
        val releaseCreation = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        every { parent.exists() } returns true
        every { parent.findFile("downloads") } answers { current.get() }
        every { parent.createDirectory("downloads") } answers {
            creating.countDown()
            assertTrue(releaseCreation.await(5, TimeUnit.SECONDS))
            current.set(created)
            created
        }
        val manager = manager(parent)

        try {
            val first = executor.submit<UniFile?> { manager.getDownloadsDirectory() }
            assertTrue(creating.await(5, TimeUnit.SECONDS))
            val second = executor.submit<UniFile?> {
                secondStarted.countDown()
                manager.getDownloadsDirectory()
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { second.get(200, TimeUnit.MILLISECONDS) }

            releaseCreation.countDown()
            first.get(5, TimeUnit.SECONDS) shouldBe created
            second.get(5, TimeUnit.SECONDS) shouldBe created

            verify(exactly = 2) { parent.findFile("downloads") }
            verify(exactly = 1) { parent.createDirectory("downloads") }
        } finally {
            releaseCreation.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `occupied plugin path fails without creating an alternate installation or a legacy directory`() {
        val parent = mockk<UniFile>()
        every { parent.exists() } returns true
        every { parent.findFile("plugins") } returns file(32)
        every { parent.findFile("lnreader_plugins") } returns null
        val manager = manager(parent)
        assertThrows(IllegalStateException::class.java) { manager.getPluginsDirectory() }
        manager.getLegacyPluginsDirectory() shouldBe null
        verify(exactly = 0) { parent.createDirectory(any()) }
    }

    @Test
    fun `managed directory creation failure remains null`() {
        val parent = mockk<UniFile>()
        every { parent.exists() } returns true
        every { parent.findFile("downloads") } returns null
        every { parent.createDirectory("downloads") } returns null

        manager(parent).getDownloadsDirectory() shouldBe null
    }

    private fun manager(parent: UniFile): StorageManager {
        val context = mockk<Context>()
        val uri = mockk<Uri>()
        val path = "content://storage/root"
        every { Uri.parse(path) } returns uri
        every { uri.toString() } returns path
        every { parent.uri } returns uri
        every { UniFile.fromUri(context, uri) } returns parent
        val folderProvider = mockk<FolderProvider> { every { path() } returns path }
        return StorageManager(context, StoragePreferences(folderProvider, InMemoryPreferenceStore()))
    }

    private fun file(size: Long) = mockk<UniFile> {
        every { isDirectory } returns false
        every { length() } returns size
    }

    private fun directory(vararg children: UniFile, existsProvider: () -> Boolean = { true }) = mockk<UniFile> {
        every { isDirectory } returns true
        every { exists() } answers { existsProvider() }
        every { listFiles() } returns children
    }
}
