package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NovelReaderProtocolTest {
    private fun decode(kind: String, fields: String = "") = NovelReaderProtocol.decode(
        "{\"protocolVersion\":1,\"documentId\":\"current\",\"kind\":\"$kind\"$fields}",
        "current",
    )

    @Test
    fun `commands require both a method and an opaque string correlation id`() {
        val method = ",\"method\":\"chapter.reveal\""
        val id = ",\"requestId\":\"00042\""
        val decoded = requireNotNull(decode("command", method + id))
        assertEquals("00042", decoded.requestId)
        assertEquals("chapter.reveal", decoded.method)

        for (kind in listOf("command", "cancel", "result")) {
            for (badId in listOf("", ",\"requestId\":42", ",\"requestId\":\"  \"")) {
                assertNull(decode(kind, method + badId), "$kind with '$badId'")
            }
        }
        for (kind in listOf("event", "command")) {
            for (badMethod in listOf("", ",\"method\":false", ",\"method\":\" \"")) {
                assertNull(decode(kind, id + badMethod), "$kind with '$badMethod'")
            }
        }
        assertEquals("cancel", decode("cancel", id)?.kind)
    }

    @Test
    fun `results preserve arbitrary JSON while commands and events require object payloads`() {
        val fields = ",\"method\":\"test\",\"requestId\":\"r\""
        for (value in listOf("false", "null", "[\"one\",\"two\"]", "\"text\"")) {
            val body = fields + ",\"payload\":$value"
            assertEquals(value, decode("result", body)?.result?.toString())
            assertNull(decode("event", body))
            assertNull(decode("command", body))
        }
        val error = decode("result", fields + ",\"error\":{\"message\":\"failed\"}")
        assertEquals("\"failed\"", error?.error?.get("message")?.toString())
        assertNull(decode("result", fields + ",\"error\":\"failed\""))
    }

    @Test
    fun `envelopes retain decimal identifiers and reject stale sessions`() {
        val wire = """{"protocolVersion":1,"documentId":"current","kind":"event","method":"progressChanged","payload":
            |{"chapterId":"9223372036854775807","progress":52}}
        """.trimMargin()
        val decoded = NovelReaderProtocol.decode(wire, "current")
        assertEquals("progressChanged", decoded?.method)
        assertEquals("9223372036854775807", decoded?.payload?.get("chapterId")?.toString()?.trim('"'))
        assertNull(NovelReaderProtocol.decode(wire, "previous"))
    }

    @Test
    fun `invalid message shapes and versions are rejected`() {
        listOf(
            "not JSON",
            "[]",
            """{"protocolVersion":2,"documentId":"current","kind":"boot"}""",
            """{"protocolVersion":"1","documentId":"current","kind":"boot"}""",
            """{"protocolVersion":1,"documentId":"current","kind":"event","payload":[]}""",
            """{"protocolVersion":1,"documentId":"current","kind":"eval","method":"arbitrary"}""",
        ).forEach { assertNull(NovelReaderProtocol.decode(it, "current"), it) }
    }

    @Test
    fun `origin comparison uses scheme host and effective port only`() {
        assertEquals("https://source.example", NovelReaderProtocol.origin("https://source.example/book?q=1"))
        assertEquals("https://source.example", NovelReaderProtocol.origin("https://SOURCE.example:443/book"))
        assertEquals("http://source.example:8080", NovelReaderProtocol.origin("http://source.example:8080/book"))
        assertNull(NovelReaderProtocol.origin("file:///book.html"))
        assertNull(NovelReaderProtocol.origin("https://user:password@source.example/"))
    }

    @Test
    fun `the exact minimum provider build is accepted`() {
        assertEquals(false, NovelReaderProtocol.supportsVersion("138.0.7204.180"))
        assertEquals(true, NovelReaderProtocol.supportsVersion("138.0.7204.181"))
        assertEquals(true, NovelReaderProtocol.supportsVersion("139.0.0.0"))
        assertEquals(false, NovelReaderProtocol.supportsVersion(null))
    }
}
