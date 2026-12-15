package mihon.core.archive

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class EpubReaderContentTest {

    private val chapterPath = "OEBPS/Text/chapter.xhtml"
    private val firstImage = byteArrayOf(1, 2, 3, 4)
    private val secondImage = byteArrayOf(5, 6, 7, 8)
    private val plateHtml = """
        <html id="documentTop"><head>
          <style>.plate { margin: 0; }</style>
          <link rel="stylesheet" href="../Styles/book.css"/>
        </head><body id="bodyTop">
          <svg id="plate1"><g id="group1"><image id="image1" href="../Images/one.jpg"/></g></svg>
          <svg id="plate2"><g id="group2"><image id="image2" xlink:href="../Images/two.jpg"/></g></svg>
        </body></html>
    """.trimIndent()

    private fun doc(html: String) = Jsoup.parse(html, "", Parser.xmlParser())

    private fun archive(
        chapterHtml: String,
        tocFragments: List<String> = listOf(""),
        assets: Map<String, ByteArray> = emptyMap(),
    ): ArchiveReader {
        val navItems = tocFragments.mapIndexed { index, fragment ->
            val href = "Text/chapter.xhtml" + fragment.takeIf { it.isNotEmpty() }?.let { "#$it" }.orEmpty()
            """<li><a href="$href">Chapter $index</a></li>"""
        }.joinToString("\n")
        val entries = mapOf(
            "META-INF/container.xml" to """
                <container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>
            """.trimIndent(),
            "OEBPS/content.opf" to """
                <package><manifest>
                  <item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>
                  <item id="chapter" href="Text/chapter.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="chapter"/></spine></package>
            """.trimIndent(),
            "OEBPS/nav.xhtml" to "<html><body><nav id=\"toc\"><ol>$navItems</ol></nav></body></html>",
            chapterPath to chapterHtml,
        ).mapValues { (_, text) -> text.toByteArray() } + assets
        return mockk<ArchiveReader>(relaxed = true) {
            every { getInputStream(any()) } answers { entries[firstArg<String>()]?.inputStream() }
        }
    }

    private fun plateArchive(tocFragments: List<String> = listOf("plate1", "plate2")) = archive(
        chapterHtml = plateHtml,
        tocFragments = tocFragments,
        assets = mapOf(
            "OEBPS/Images/one.jpg" to firstImage,
            "OEBPS/Images/two.jpg" to secondImage,
            "OEBPS/Styles/book.css" to ".plate img { border: 0; }".toByteArray(),
        ),
    )

    private fun sessionChapter(html: String): String {
        val out = ByteArrayOutputStream()
        EpubWriter().open(out, EpubWriter.Metadata(title = "Test Book")).use { session ->
            session.append(EpubWriter.Chapter(title = "Chapter", content = html))
            session.finish()
        }
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "OEBPS/chapter0000.xhtml") return zip.readBytes().decodeToString()
                entry = zip.nextEntry
            }
        }
        error("Missing exported chapter")
    }

    @Test
    fun `successful chapter path probe closes exactly once before opening chapter content`() {
        val chapter = "<html><body><p>Chapter content</p></body></html>"
        val archive = archive(chapter)
        val probe = CloseCountingInputStream()
        var opens = 0
        every { archive.getInputStream(chapterPath) } answers {
            if (++opens == 1) {
                probe
            } else {
                assertEquals(1, probe.closeCount, "The successful probe must close before the parse stream opens")
                chapter.byteInputStream()
            }
        }

        EpubReader(archive).use { reader ->
            assertTrue(reader.getChapterContent(chapterPath).contains("Chapter content"))
        }

        assertEquals(1, probe.closeCount)
        verify(exactly = 2) { archive.getInputStream(chapterPath) }
    }

    @Test
    fun `chapter path probe close failure propagates without opening chapter content`() {
        val archive = archive("<html><body><p>Chapter content</p></body></html>")
        val failure = IOException("probe close failed")
        val probe = CloseCountingInputStream(failure)
        every { archive.getInputStream(chapterPath) } returns probe

        val thrown = assertThrows(IOException::class.java) {
            EpubReader(archive).use { it.getChapterContent(chapterPath) }
        }

        assertSame(failure, thrown)
        assertEquals(1, probe.closeCount)
        verify(exactly = 1) { archive.getInputStream(chapterPath) }
    }

    @Test
    fun `shared SVG plate fragments select distinct reader and export content with embedded styles`() {
        EpubReader(plateArchive()).use { reader ->
            assertEquals(
                listOf("$chapterPath#plate1", "$chapterPath#plate2"),
                reader.getTableOfContents().map { it.href },
            )
            for (index in 1..2) {
                val imageName = if (index == 1) "one.jpg" else "two.jpg"
                val imagePath = "OEBPS/Images/$imageName"
                val readerDocument = doc(reader.getChapterContent("$chapterPath#plate$index"))
                val exported = reader.extractChapterForExport("$chapterPath#plate$index")
                val exportDocument = doc(exported.html)

                listOf(readerDocument, exportDocument).forEach { output ->
                    assertEquals(1, output.select("img").size)
                    assertEquals(
                        setOf("plate$index", "group$index", "image$index"),
                        output.getElementsByAttribute("id").map { it.id() }.toSet(),
                    )
                    assertTrue(output.select("svg, image").isEmpty())
                    assertEquals(2, output.select("style").size)
                    assertTrue(output.select("style").html().contains(".plate { margin: 0; }"))
                    assertTrue(output.select("style[data-epub-css]").html().contains("border: 0"))
                }
                assertEquals(
                    NOVEL_IMAGE_SCHEME + URLEncoder.encode(imagePath, "UTF-8"),
                    readerDocument.selectFirst("img")!!.attr("src"),
                )
                assertEquals(
                    NOVEL_IMAGE_SCHEME + EpubReader.computeExportImageId(imagePath),
                    exportDocument.selectFirst("img")!!.attr("src"),
                )
                // Images are intentionally collected before slicing; do not prune this map as part of E4.
                assertEquals(
                    setOf("OEBPS_Images_one.jpg", "OEBPS_Images_two.jpg"),
                    exported.images.keys,
                )
                assertArrayEquals(firstImage, exported.images.getValue("OEBPS_Images_one.jpg"))
                assertArrayEquals(secondImage, exported.images.getValue("OEBPS_Images_two.jpg"))
            }
        }
    }

    @Test
    fun `SVG group and image IDs remain usable fragment targets`() {
        EpubReader(plateArchive()).use { reader ->
            listOf("group1", "image1", "group2", "image2").forEach { fragment ->
                val imageName = if (fragment.endsWith("1")) "one.jpg" else "two.jpg"
                val outputs = listOf(
                    reader.getChapterContent("$chapterPath#$fragment"),
                    reader.extractChapterForExport("$chapterPath#$fragment").html,
                )
                outputs.forEach { html ->
                    val output = doc(html)
                    assertNotNull(output.getElementById(fragment))
                    assertEquals(1, output.select("img").size)
                    assertTrue(output.selectFirst("img")!!.attr("src").endsWith(imageName))
                    assertNull(output.getElementById("documentTop"))
                    assertNull(output.getElementById("bodyTop"))
                }
            }
        }
    }

    @Test
    fun `single SVG toc fragment still returns the whole file`() {
        EpubReader(plateArchive(listOf("plate1"))).use { reader ->
            val fullDocument = doc(reader.getChapterContent("$chapterPath#plate1"))
            val exported = doc(reader.extractChapterForExport("$chapterPath#plate1").html)

            listOf(fullDocument, exported).forEach { output ->
                assertEquals(2, output.select("img").size)
                assertNotNull(output.getElementById("plate1"))
                assertNotNull(output.getElementById("plate2"))
            }
            assertEquals("documentTop", fullDocument.selectFirst("html")!!.id())
            assertEquals("bodyTop", fullDocument.selectFirst("body")!!.id())
            assertTrue(fullDocument.select("div").isEmpty(), "Full-document output must not gain root wrappers")
        }
    }

    @Test
    fun `SVG without IDs still converts to an unwrapped image`() {
        val archive = archive(
            "<html><body><svg><g><image href=\"../Images/one.jpg\"/></g></svg></body></html>",
            assets = mapOf("OEBPS/Images/one.jpg" to firstImage),
        )
        EpubReader(archive).use { reader ->
            val outputs = listOf(
                reader.getChapterContent(chapterPath),
                reader.extractChapterForExport(chapterPath).html,
            )
            outputs.forEach { html ->
                val output = doc(html)
                assertEquals(1, output.select("img").size)
                assertTrue(output.select("svg, image, span, div, [id]").isEmpty())
            }
        }
    }

    @Test
    fun `SVG without a usable image keeps the existing SVG content`() {
        val html = "<html><body><svg id=\"vector\"><path d=\"M0 0 L1 1\"/></svg></body></html>"
        EpubReader(archive(html)).use { reader ->
            val outputs = listOf(
                reader.getChapterContent(chapterPath),
                reader.extractChapterForExport(chapterPath).html,
            )
            outputs.forEach { output ->
                assertNotNull(doc(output).selectFirst("svg#vector > path"))
                assertTrue(doc(output).select("img, span").isEmpty())
            }
        }
    }

    @Test
    fun `normal heading and section fragments retain their existing slicing`() {
        val html = """
            <html id="documentTop"><body id="bodyTop">
              <h2 id="heading">First heading</h2><p>First paragraph.</p>
              <h2 id="next">Next heading</h2>
              <section id="section"><p>Section paragraph.</p></section>
            </body></html>
        """.trimIndent()
        EpubReader(archive(html, listOf("heading", "section"))).use { reader ->
            listOf("heading", "section").forEach { fragment ->
                val outputs = listOf(
                    reader.getChapterContent("$chapterPath#$fragment"),
                    reader.extractChapterForExport("$chapterPath#$fragment").html,
                )
                outputs.forEach { output ->
                    val document = doc(output)
                    assertNotNull(document.getElementById(fragment))
                    assertNull(document.getElementById("documentTop"))
                    assertNull(document.getElementById("bodyTop"))
                    assertFalse(output.contains("Next heading"))
                    assertEquals(fragment == "heading", output.contains("First paragraph."))
                    assertEquals(fragment == "section", output.contains("Section paragraph."))
                }
            }
        }
    }

    @Test
    fun `body-only export preserves html and body anchor links through a writer session`() {
        val html = """
            <html id="documentTop"><body id="bodyTop">
              <p><a href="#bodyTop">Body</a><a href="#documentTop">Document</a></p>
            </body></html>
        """.trimIndent()
        EpubReader(archive(html)).use { reader ->
            val exported = reader.extractChapterForExport(chapterPath)
            val bodyOnly = doc(exported.html)
            assertTrue(bodyOnly.select("html, body").isEmpty())
            assertEquals(listOf("documentTop", "bodyTop"), bodyOnly.select("div").map { it.id() })
            assertEquals("bodyTop", bodyOnly.selectFirst("div#documentTop > div")!!.id())

            val xhtml = doc(sessionChapter(exported.html))
            val links = xhtml.select(".chapter-content a[href]").map { it.attr("href") }
            assertEquals(listOf("#bodyTop", "#documentTop"), links)
            links.forEach { href -> assertNotNull(xhtml.getElementById(href.removePrefix("#"))) }
        }
    }

    @Test
    fun `body-only root ID wrappers escape XML attributes in session output`() {
        val documentId = "document&\"<>"
        val bodyId = "body'&\"<>"
        val html = """
            <html id="document&amp;&quot;&lt;&gt;"><body id="body&apos;&amp;&quot;&lt;&gt;">
              <p><a href="#document&amp;&quot;&lt;&gt;">Document</a>
              <a href="#body&apos;&amp;&quot;&lt;&gt;">Body</a></p>
            </body></html>
        """.trimIndent()
        EpubReader(archive(html)).use { reader ->
            val exported = reader.extractChapterForExport(chapterPath)
            val xhtml = sessionChapter(exported.html)
            // This fixture has no image/picture rewrite; the wrappers themselves must be valid XHTML text.
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xhtml.byteInputStream())
            val output = doc(xhtml)
            assertEquals(listOf(documentId, bodyId), output.select(".chapter-content div").map { it.id() })
            assertEquals(
                listOf("#$documentId", "#$bodyId"),
                output.select(".chapter-content a").map { it.attr("href") },
            )
            assertNotNull(output.getElementById(documentId))
            assertNotNull(output.getElementById(bodyId))
            assertTrue(exported.html.contains("id=\"document&amp;&quot;&lt;&gt;\""))
        }
    }

    @Test
    fun `body-only export wraps only roots that have IDs`() {
        val cases = listOf(
            "<html id=\"documentTop\"><body><p>Content</p></body></html>" to "documentTop",
            "<html><body id=\"bodyTop\"><p>Content</p></body></html>" to "bodyTop",
        )
        cases.forEach { (html, expectedId) ->
            EpubReader(archive(html)).use { reader ->
                val output = doc(reader.extractChapterForExport(chapterPath).html)
                assertEquals(listOf(expectedId), output.select("div").map { it.id() })
                assertEquals("Content", output.selectFirst("div > p")!!.text())
            }
        }
    }

    @Test
    fun `body-only export without root IDs introduces no wrappers`() {
        EpubReader(archive("<html><body><p id=\"paragraph\">Plain</p></body></html>")).use { reader ->
            assertEquals("<p id=\"paragraph\">Plain</p>", reader.extractChapterForExport(chapterPath).html)
        }
    }

    @Test
    fun `blank body export retains full-document fallback instead of root wrappers`() {
        val html = "<html id=\"documentTop\"><head><meta name=\"kept\"/></head><body id=\"bodyTop\"> </body></html>"
        EpubReader(archive(html)).use { reader ->
            val output = doc(reader.extractChapterForExport(chapterPath).html)
            assertEquals("documentTop", output.selectFirst("html")!!.id())
            assertEquals("bodyTop", output.selectFirst("body")!!.id())
            assertNotNull(output.selectFirst("head > meta[name=kept]"))
            assertTrue(output.select("div").isEmpty())
        }
    }

    @Test
    fun `reader content rewrites inline style and style block css urls`() {
        val html = """
            <html><head><style>.bg { background-image: url('../Images/one.jpg'); }</style></head>
            <body><div style="background: url(../Images/two.jpg)"></div></body></html>
        """.trimIndent()
        EpubReader(archive(html)).use { reader ->
            val out = reader.getChapterContent(chapterPath)
            assertTrue(out.contains(novelImageUrl("OEBPS/Images/one.jpg")), out)
            assertTrue(out.contains(novelImageUrl("OEBPS/Images/two.jpg")), out)
        }
    }

    private class CloseCountingInputStream(private val closeFailure: IOException? = null) :
        ByteArrayInputStream(byteArrayOf()) {
        var closeCount = 0
            private set

        override fun close() {
            closeCount++
            super.close()
            closeFailure?.let { throw it }
        }
    }
}
