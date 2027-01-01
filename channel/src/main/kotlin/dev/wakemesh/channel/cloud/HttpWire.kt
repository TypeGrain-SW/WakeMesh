package dev.wakemesh.channel.cloud

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** @property fields names in lower case */
internal class HttpHead(val status: Int, val fields: Map<String, String>)

/**
 * HTTP/1.1 (RFC 9112) as far as the relay needs it: one request on a connection. Nothing here looks at the clock:
 * who calls it closes the socket when the time is over, and that ends every wait.
 */
internal object HttpWire {
    const val SWITCHING = 101
    private const val NO_CONTENT = 204
    private const val MAX_HEAD = 16 * 1024
    private const val MAX_LINE = 1024
    private const val HEX = 16
    private val STATUS = Regex("^HTTP/1\\.1 ([1-5][0-9]{2})(?: |$)")
    private val SIZE = Regex("[0-9]{1,9}")
    private val CHUNK_SIZE = Regex("([0-9a-fA-F]{1,7})[ \\t]*(?:;.*)?")

    fun writeRequest(output: OutputStream, method: String, path: String, headers: Map<String, String>, body: ByteArray? = null) {
        val lines = listOf("$method $path HTTP/1.1") + headers.map { (name, value) -> "$name: $value" }
        require(lines.none { line -> line.any { it < ' ' || it > '~' } }) { "bad header" }
        output.write(lines.joinToString("\r\n", postfix = "\r\n\r\n").encodeToByteArray() + (body ?: ByteArray(0)))
        output.flush()
    }

    /** Skips what the server says before its answer. Reads not one byte of what follows. */
    fun readHead(input: InputStream): HttpHead {
        while (true) {
            val lines = generateSequence { input.line(MAX_HEAD).ifEmpty { null } }
            val head = mutableListOf<String>()
            var size = 0
            for (line in lines) {
                size += line.length
                if (size > MAX_HEAD) throw IOException("a head of more than $MAX_HEAD bytes")
                head += line
            }
            val status = head.firstOrNull()?.let(STATUS::find)?.groupValues?.get(1)?.toInt() ?: throw IOException("not an HTTP answer")
            if (status >= 200 || status == SWITCHING) {
                return HttpHead(status, head.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':', "").trim() })
            }
        }
    }

    /** @throws IOException also when the body is longer than [limit] or ends too early */
    fun readBody(input: InputStream, head: HttpHead, limit: Int): ByteArray {
        if (head.status == NO_CONTENT) return ByteArray(0)
        val encoding = head.fields["transfer-encoding"]
        val length = head.fields["content-length"]
        return when {
            encoding != null -> {
                if (!encoding.equals("chunked", ignoreCase = true)) throw IOException("a body that is $encoding")
                readChunks(input, limit)
            }
            length != null -> {
                if (!SIZE.matches(length)) throw IOException("bad length of the body")
                input.exactly(length.toInt(), limit)
            }
            else -> input.readNBytes(limit + 1).also { requireSize(it.size, limit) }
        }
    }

    /** The lines after the last part mean nothing here, and the connection ends with the answer. */
    private fun readChunks(input: InputStream, limit: Int): ByteArray {
        val body = ByteArrayOutputStream()
        while (true) {
            val size = CHUNK_SIZE.matchEntire(input.line(MAX_LINE))?.groupValues?.get(1)?.toInt(HEX) ?: throw IOException("bad size of a part")
            if (size == 0) return body.toByteArray()
            body.write(input.exactly(size, limit - body.size()))
            if (input.line(MAX_LINE).isNotEmpty()) throw IOException("a part without an end")
        }
    }

    private fun InputStream.exactly(size: Int, limit: Int): ByteArray {
        requireSize(size, limit)
        return readNBytes(size).also { if (it.size < size) throw EOFException("the body ends too early") }
    }

    private fun requireSize(size: Int, limit: Int) {
        if (size > limit) throw IOException("a body that is too long")
    }

    private fun InputStream.line(limit: Int): String {
        val line = StringBuilder()
        while (!line.endsWith("\r\n")) {
            val byte = read()
            if (byte < 0) throw EOFException("the answer ends too early")
            if (line.length >= limit) throw IOException("a line of more than $limit bytes")
            line.append(byte.toChar())
        }
        return line.dropLast(2).toString()
    }
}
