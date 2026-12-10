package eu.kanade.tachiyomi.ui.reader.quote

import android.text.TextUtils
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

class QuoteManagerStorageTest {

    @TempDir
    lateinit var root: File

    private lateinit var previous: InjektScope
    private val manager = QuoteManager(mockk())
    private val quote = Quote("q1", "Chapter", "Remember this", 123L, 0)

    @BeforeEach
    fun setUp() {
        previous = Injekt
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }
        Injekt = InjektScope(DefaultRegistrar()).also {
            it.addSingleton<StorageManager>(mockk { every { getQuotesDirectory() } returns UniFile.fromFile(root) })
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previous
        unmockkStatic(TextUtils::class)
    }

    @Test
    fun `read after interrupted replacement promotes complete scratch and rejects truncated scratch`() {
        val dir = root.resolve("Source").apply { mkdir() }
        val scratch = dir.resolve("Book.json.tmp")
        scratch.writeText(
            """{"quotes":[{"id":"q1","chapterName":"Chapter","content":"Remember this","timestamp":123,"paragraphIndex":0}]}""",
        )
        val canonical = dir.resolve("Book.json")

        assertEquals(listOf(quote), manager.getQuotes("Source", "Book"))
        assertTrue(canonical.isFile)
        assertFalse(scratch.exists())

        assertTrue(canonical.delete())
        scratch.writeText("""{"quotes":[""")
        assertTrue(manager.getQuotes("Source", "Book").isEmpty())
        assertFalse(canonical.exists())
        assertFalse(scratch.exists())
    }

    @Test
    fun `cross source move preserves both collections on collision and keeps quote order on success`() {
        val second = quote.copy(id = "q2", content = "Later")
        val original = listOf(second, quote)
        assertTrue(manager.saveQuotes("Old", "Book", original))
        assertTrue(manager.saveQuotes("New", "Book", listOf(quote)))

        assertFalse(manager.moveNovel("Old", "Book", "New", "Book"))
        assertEquals(original, manager.getQuotes("Old", "Book"))
        assertEquals(listOf(quote), manager.getQuotes("New", "Book"))

        assertTrue(manager.moveNovel("Old", "Book", "New", "Renamed"))
        assertEquals(original, manager.getQuotes("New", "Renamed"))
        assertFalse(root.resolve("Old/Book.json").exists())
    }
}
