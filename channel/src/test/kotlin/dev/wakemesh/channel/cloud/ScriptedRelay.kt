package dev.wakemesh.channel.cloud

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

internal class Scripted(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap())

internal class Seen(val call: String, val headers: Map<String, String>, val body: ByteArray)

/** Answers that the real relay gives rarely or never. Signs everybody in unless [answer] says otherwise. */
internal class ScriptedRelay(private val answer: (Seen) -> Scripted?) : AutoCloseable {
    val seen = CopyOnWriteArrayList<Seen>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val uri: URI get() = URI("http://127.0.0.1:${server.address.port}")
    private var sessions = 0

    val calls: List<String> get() = seen.map { it.call }

    init {
        server.createContext("/") { exchange -> exchange.use(::handle) }
        server.start()
    }

    private fun handle(exchange: HttpExchange) {
        val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.single() }
        val request = Seen("${exchange.requestMethod} ${exchange.requestURI}", headers, exchange.requestBody.readBytes())
        seen += request
        val reply = answer(request) ?: signIn(request.call)
        reply.headers.forEach(exchange.responseHeaders::add)
        exchange.sendResponseHeaders(reply.status, if (reply.body.isEmpty()) -1 else reply.body.size.toLong())
        if (reply.body.isNotEmpty()) exchange.responseBody.write(reply.body)
    }

    private fun signIn(call: String): Scripted = when (call) {
        "POST /v1/challenges" -> json(200, """{"challenge":"${base64(ByteArray(56) { 7 })}","expiresInMs":120000}""")
        "POST /v1/sessions" -> json(201, """{"token":"token-${++sessions}","expiresInMs":3600000}""")
        else -> Scripted(404)
    }

    override fun close() = server.stop(0)
}

internal fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun json(status: Int, text: String) = Scripted(status, text.encodeToByteArray())

internal fun page(vararg frames: Pair<Long, String>, headers: Map<String, String> = emptyMap()): Scripted {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).run {
        frames.forEach { (cursor, text) ->
            writeLong(cursor)
            writeInt(text.length)
            writeBytes(text)
        }
    }
    return Scripted(200, bytes.toByteArray(), headers)
}

/** What a device has on its disk. */
internal class MemoryStore(private var position: CloudPosition = CloudPosition()) : CloudInboxStore {
    val frames = mutableListOf<ByteArray>()
    var isLost = false
    var failure: Exception? = null

    val texts: List<String> get() = frames.map { it.decodeToString() }

    override fun position() = position

    override fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean) {
        failure?.let { throw it }
        this.frames += frames
        this.position = position
        this.isLost = this.isLost || isLost
    }
}
