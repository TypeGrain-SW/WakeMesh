package dev.wakemesh.channel.cloud

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** One live connection as the relay sees it. */
internal class ServerSide(val request: String, val headers: Map<String, String>, private val socket: Socket) {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())

    fun raw(vararg bytes: Int) {
        bytes.forEach(output::write)
        output.flush()
    }

    fun text(text: String) {
        output.write(text.encodeToByteArray())
        output.flush()
    }

    fun accept(extra: String = "") {
        text(accepting(headers.getValue("sec-websocket-key"), extra))
    }

    fun frame(first: Int, body: ByteArray) {
        output.write(first)
        when {
            body.size < 126 -> output.write(body.size)
            body.size < 65_536 -> {
                output.write(126)
                output.writeShort(body.size)
            }
            else -> {
                output.write(127)
                output.writeLong(body.size.toLong())
            }
        }
        output.write(body)
        output.flush()
    }

    fun send(cursor: Long, text: String) = frame(BINARY, message(cursor, text.encodeToByteArray()))

    fun close(code: Int) = frame(CLOSE, byteArrayOf((code shr 8).toByte(), code.toByte()))

    /** The next frame of the client: its first byte and its body. */
    fun receive(): Pair<Int, ByteArray> {
        val first = input.readUnsignedByte()
        val size = input.readUnsignedByte()
        check(size in 0x80..0x80 + 125) { "a client masks its frames and keeps them short" }
        val mask = ByteArray(4).also(input::readFully)
        val body = ByteArray(size and 0x7f).also(input::readFully)
        return first to ByteArray(body.size) { (body[it].toInt() xor mask[it % 4].toInt()).toByte() }
    }

    companion object {
        const val BINARY = 0x82
        const val CLOSE = 0x88
        const val PING = 0x89
        const val PONG = 0x8a

        fun accepting(key: String, extra: String = ""): String {
            val digest = MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".encodeToByteArray())
            val answer = Base64.getEncoder().encodeToString(digest)
            return "HTTP/1.1 101 Switching Protocols\r\nUpgrade: WebSocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $answer\r\n$extra\r\n"
        }

        fun message(cursor: Long, body: ByteArray): ByteArray =
            ByteArrayOutputStream().also { DataOutputStream(it).writeLong(cursor) }.toByteArray() + body
    }
}

/**
 * A relay that signs everybody in, answers receipts and gives every live connection to [stream]. The JDK has no
 * server that can do it.
 */
internal class ScriptedStream(
    private val server: ServerSocket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")),
    private val stream: ServerSide.() -> Unit,
) : AutoCloseable {
    val calls = CopyOnWriteArrayList<String>()

    /** What went wrong in [stream], apart from a client that is gone. */
    val failures = CopyOnWriteArrayList<Throwable>()
    val uri: URI get() = URI("http://127.0.0.1:${server.localPort}")

    private val open = CopyOnWriteArrayList<Socket>()
    private var sessions = 0

    init {
        val _ = thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: java.io.IOException) {
                    return@thread
                }
                open += socket
                val _ = thread(isDaemon = true) { socket.use(::serve) }
            }
        }
    }

    private fun serve(socket: Socket) = try {
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) throw java.io.EOFException() }.toChar())
        val lines = head.trim().split("\r\n")
        val headers = lines.drop(1).associate { it.substringBefore(": ").lowercase() to it.substringAfter(": ") }
        val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0).decodeToString()
        val call = lines.first().removeSuffix(" HTTP/1.1")
        calls += if (call.startsWith("POST /v1/receipts")) "$call $body" else call
        when {
            call.startsWith("GET /v1/stream") -> ServerSide(call, headers, socket).stream()
            call == "POST /v1/challenges" -> reply(socket, 200, """{"challenge":"${base64(ByteArray(56))}"}""")
            call == "POST /v1/sessions" -> reply(socket, 201, """{"token":"token-${++sessions}"}""")
            else -> reply(socket, 204, "")
        }
    } catch (_: java.io.IOException) {
        // The client is gone, which is what most tests want.
    } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        failures += e
    }

    private fun reply(socket: Socket, status: Int, body: String) = socket.getOutputStream().run {
        val size = if (status == 204) "" else "Content-Length: ${body.length}\r\n"
        write("HTTP/1.1 $status x\r\n${size}Connection: close\r\n\r\n$body".encodeToByteArray())
        flush()
    }

    override fun close() {
        server.close()
        open.forEach { it.close() }
    }
}
