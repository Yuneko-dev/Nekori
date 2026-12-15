package eu.kanade.tachiyomi.ui.reader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class ReaderViewModelEditAssetUrlTest {

    @Test
    fun `decodeEditedChapterContents restores custom scheme after JSON decoding`() = runTest {
        ReaderViewModelTestFixture(testScheduler).use { fixture ->
            val imgTag = "<img src=\\\"https:\\/\\/img.nekori.reader\\/c7\\/images\\/my%20cover.png\\\">"
            val bgStyle = "background:url(\\u0026quot;https:\\/\\/img.nekori.reader\\/c7\\/bg.png\\u0026quot;)"
            val encodedHtml = "$imgTag<div style=\\\"$bgStyle\\\"></div>"
            val rawJson = """[{"id":"${NovelReaderPreview.ID}","content":"$encodedHtml"}]"""
            val decoded = fixture.model.decodeEditedChapterContents(rawJson)
            assertEquals(
                """<img src="tsundoku-novel-image://images%2Fmy%20cover.png">""" +
                    """<div style="background:url(&quot;tsundoku-novel-image://bg.png&quot;)"></div>""",
                decoded[NovelReaderPreview.ID],
            )
        }
    }

    @Test
    fun `saveEditedChapterContent reverses img nekori reader urls in decoded HTML`() = runTest {
        ReaderViewModelTestFixture(
            scheduler = testScheduler,
            restoredState = mapOf(NovelReaderPreview.EXTRA to true),
        ).use { fixture ->
            val payload = buildJsonArray {
                add(
                    buildJsonObject {
                        put("id", NovelReaderPreview.ID.toString())
                        val htmlContent =
                            """<img src="https://img.nekori.reader/c7/images/cover%201.png">""" +
                                """<a href="https://nekori.reader/assets/reader.js">keep</a>"""
                        put("content", htmlContent)
                    },
                )
            }.toString()

            val completed = CompletableDeferred<Boolean>()
            fixture.model.saveEditedChapterContent(payload) { saved ->
                completed.complete(saved)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!completed.isCompleted) {
                check(System.nanoTime() < deadline) { "saveEditedChapterContent did not complete" }
                runCurrent()
                withContext(Dispatchers.Default) { Thread.yield() }
            }
            assertTrue(completed.await())

            val previewField = ReaderViewModel::class.java.getDeclaredField("preview\$delegate").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val preview = (previewField.get(fixture.model) as Lazy<NovelReaderPreview?>).value!!
            assertEquals(
                """<img src="tsundoku-novel-image://images%2Fcover%201.png">""" +
                    """<a href="https://nekori.reader/assets/reader.js">keep</a>""",
                preview.editedText,
            )
        }
    }
}
