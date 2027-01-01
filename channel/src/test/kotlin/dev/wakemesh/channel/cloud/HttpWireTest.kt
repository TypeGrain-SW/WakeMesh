package dev.wakemesh.channel.cloud

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HttpWireTest {
    private fun read(answer: String, limit: Int = 10): Pair<HttpHead, String> {
        val input = answer.replace("\n", "\r\n").byteInputStream()
        val head = HttpWire.readHead(input)
        return head to HttpWire.readBody(input, head, limit).decodeToString()
    }

    @Test
    fun `a body has a length, parts, or the end of the connection`() {
        assertEquals("abc", read("HTTP/1.1 200 OK\nContent-Length: 3\n\nabcdef").second)
        assertEquals("abcdefghij", read("HTTP/1.1 200\ntransfer-encoding: Chunked\n\n3\nabc\n07;x=y\ndefghij\n0\n\n").second)
        assertEquals("abc", read("HTTP/1.1 200 OK\n\nabc").second)
        assertEquals("", read("HTTP/1.1 204 No Content\n\nabc").second)
        assertEquals("", read("HTTP/1.1 410 Gone\nContent-Length: 0\n\n").second)
    }

    @Test
    fun `names of fields ignore the case, and early hints are skipped`() {
        val (head, _) = read("HTTP/1.1 103 Early Hints\nA: 1\n\nHTTP/1.1 429 x\nRETRY-After:  7 \n\n")
        assertEquals(429, head.status)
        assertEquals(mapOf("retry-after" to "7"), head.fields)
    }

    @Test
    fun `broken answers are refused`() {
        val head = "HTTP/1.1 200 OK\n"
        listOf(
            "", "\n", "HTTP/1.1 200 OK", "HTTP/2 200\n\n", "HTTP/1.1 999 x\n\n", "HTTP/1.1 2000\n\n",
            "${head}A: ${"a".repeat(20_000)}\n\n", head + "A: 1\n".repeat(6_000) + "\n",
            "${head}Content-Length: 4\n\nabc", "${head}Content-Length: 11\n\nabcdefghijk", "${head}Content-Length: -1\n\n",
            "${head}Content-Length: 99999999999\n\n", "${head}\nabcdefghijk",
            "${head}Transfer-Encoding: gzip\n\nabc", "${head}Transfer-Encoding: chunked\n\nx\nabc\n0\n\n",
            "${head}Transfer-Encoding: chunked\n\n3\nabcd\n0\n\n", "${head}Transfer-Encoding: chunked\n\n3\nabc\n",
            "${head}Transfer-Encoding: chunked\n\n7\nabcdefg\n4\nabcd\n0\n\n", "${head}Transfer-Encoding: chunked\n\nfffffff\nabc",
        ).forEach { answer -> assertThrows(IOException::class.java, { val _ = read(answer) }, answer.take(80)) }
    }

    @Test
    fun `a request is one piece and a header cannot bring another one`() {
        val output = ByteArrayOutputStream()
        HttpWire.writeRequest(output, "POST", "/a", mapOf("Host" to "relay.test", "Content-Length" to "2"), "ab".encodeToByteArray())
        assertEquals("POST /a HTTP/1.1\r\nHost: relay.test\r\nContent-Length: 2\r\n\r\nab", output.toString(Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) { HttpWire.writeRequest(output, "GET", "/", mapOf("A" to "b\r\nC: d")) }
    }
}
