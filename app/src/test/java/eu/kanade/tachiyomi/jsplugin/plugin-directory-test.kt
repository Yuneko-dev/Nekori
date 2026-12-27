@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.nio.charset.CharacterCodingException

class PluginDirectoryTest {
    private val parentUri = mockk<Uri> { every { scheme } returns "content" }
    private val childrenUri = mockk<Uri>()
    private val childUri = mockk<Uri> { every { scheme } returns "content" }
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context>()
    private val parent = mockk<UniFile> { every { uri } returns parentUri }

    @BeforeEach
    fun setup() {
        mockkStatic(DocumentsContract::class)
        every { context.contentResolver } returns resolver
        every { DocumentsContract.getDocumentId(parentUri) } returns "opaque-parent"
        every { DocumentsContract.buildDocumentUriUsingTree(parentUri, any()) } returns childUri
        every { DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, "opaque-parent") } returns childrenUri
    }

    @AfterEach
    fun teardown() {
        unmockkStatic(DocumentsContract::class)
    }

    private fun listing(
        rows: List<List<String>> = listOf(listOf("opaque-child", "plugin.js", "application/octet-stream")),
        loading: Boolean = false,
        error: Boolean = false,
    ): Cursor {
        val extras = mockk<Bundle> {
            every { getBoolean(DocumentsContract.EXTRA_LOADING, false) } returns loading
            every { containsKey(DocumentsContract.EXTRA_ERROR) } returns error
        }
        var position = -1
        val cursor = mockk<Cursor> {
            every { this@mockk.extras } returns extras
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
            every { moveToNext() } answers { ++position < rows.size }
            every { getString(any()) } answers { rows[position][firstArg()] }
            every { close() } returns Unit
        }
        every { resolver.query(childrenUri, any(), null, null, null) } returns cursor
        return cursor
    }

    @Test
    fun `opaque document id is retained and repeated reads never query metadata or relist`() {
        val cursor = listing()
        every { resolver.openInputStream(childUri) } answers { "chapter text".byteInputStream() }

        val directory = PluginDirectory(context, parent)
        assertEquals(setOf("plugin.js"), directory.names)
        repeat(2) { assertEquals("chapter text", directory.read("plugin.js")) }
        assertNull(directory.read("missing.js"))

        verify(exactly = 1) { resolver.query(any(), any(), any(), any(), any()) }
        verify(exactly = 2) { resolver.openInputStream(childUri) }
        verify(exactly = 1) { DocumentsContract.buildDocumentUriUsingTree(parentUri, "opaque-child") }
        verify(exactly = 1) { cursor.close() }
    }

    @Test
    fun `duplicate names and document ids reject the entire snapshot`() {
        val duplicates = listOf(
            listOf("different-id", "plugin.js", "text/plain"),
            listOf("opaque-child", "other.js", "text/plain"),
        )
        for (second in duplicates) {
            val cursor = listing(listOf(listOf("opaque-child", "plugin.js", "text/plain"), second))
            assertThrows<IllegalStateException> { PluginDirectory(context, parent) }
            verify(exactly = 1) { cursor.close() }
        }
    }

    @Test
    fun `loading and provider error flags reject partial lists and close cursors`() {
        for ((loading, error) in listOf(true to false, false to true)) {
            val cursor = listing(loading = loading, error = error)
            assertThrows<IllegalStateException> { PluginDirectory(context, parent) }
            verify(exactly = 1) { cursor.close() }
        }
    }

    @Test
    fun `null and failed queries never become empty successful listings`() {
        every { resolver.query(childrenUri, any(), null, null, null) } returns null
        assertThrows<IllegalStateException> { PluginDirectory(context, parent) }
        every { resolver.query(childrenUri, any(), null, null, null) } throws IOException("Provider unavailable")
        assertThrows<IOException> { PluginDirectory(context, parent) }
    }

    @Test
    fun `read errors and malformed UTF8 stay distinguishable from missing files`() {
        listing()
        val directory = PluginDirectory(context, parent)
        every { resolver.openInputStream(childUri) } returns null
        assertThrows<IllegalStateException> { directory.read("plugin.js") }
        every { resolver.openInputStream(childUri) } answers { byteArrayOf(0xc3.toByte(), 0x28).inputStream() }
        assertThrows<CharacterCodingException> { directory.read("plugin.js") }
    }
}
