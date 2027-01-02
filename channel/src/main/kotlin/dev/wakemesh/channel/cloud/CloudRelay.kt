package dev.wakemesh.channel.cloud

import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.SecureFrame
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The relay does not do what was asked. A [status] of 403 is not a removal from the group: only a composition signed
 * by the owner is (ADR-008).
 *
 * @property retryAfterMs the pause that the relay asks for
 */
class CloudRefusal(val status: Int, val retryAfterMs: Long?) : IOException("the relay answered $status")

class CloudFrame(val cursor: Long, val bytes: ByteArray)

/** @property losses number of the last loss that this device has written down, see [CloudInbox] */
data class CloudPosition(val cursor: Long = 0, val losses: Long = 0)

sealed interface CloudRead {
    /** @property newLosses not null when frames were lost after the position of the request */
    class Page(val frames: List<CloudFrame>, val hasMore: Boolean, val newLosses: Long?) : CloudRead

    /** Frames were lost. The relay continues from [position]. */
    data class Lost(val position: CloudPosition) : CloudRead
}

/**
 * The cloud relay as one device sees it (ADR-008). It carries sealed frames and cannot read or forge them. All calls
 * block, and every failure is an [IOException]. Signs in when it is necessary; the session stays in memory.
 *
 * @param server only the scheme, the name and the port
 * @param route address of the group in the cloud. A secret of the members, so it must not get into a log
 */
class CloudRelay(
    server: URI,
    private val route: String,
    private val deviceId: String,
    private val signer: FrameSigner,
    timeoutMs: Int = TIMEOUT_MS,
    private val pingMs: Long = PING_MS,
) {
    private val http = RelayHttp(server, timeoutMs)
    private val signInLock = Any()

    @Volatile
    private var token: String? = null

    init {
        requireUuid(route)
        requireUuid(deviceId)
    }

    /** Also succeeds when this very group exists already. */
    fun createGroup(enrollKey: String, signedRoster: ByteArray) {
        val answer = request("POST", "/v1/groups", signedRoster, mapOf("WakeMesh-Enroll-Key" to enrollKey))
        answer.require(CREATED, OK)
    }

    /** Deletes everything about the group. Only for the owner. A group that is gone already is refused with 404. */
    fun deleteGroup() = authorized("DELETE", "/v1/groups").require(NO_CONTENT)

    /** Only for the owner. */
    fun replaceRoster(signedRoster: ByteArray) = authorized("PUT", "/v1/roster", signedRoster).require(NO_CONTENT)

    /** Ends the access of [device] at once. Only for the owner. */
    fun remove(device: String) = authorized("DELETE", "/v1/devices/${requireUuid(device)}").require(NO_CONTENT)

    /**
     * Returns when the relay has the frame. Whether the recipient has it, only its signed answer says.
     *
     * @param key names these bytes: a repetition with the same key is taken once. A frame that was sealed again needs
     * a new key
     * @param ttlSeconds not longer than the message itself is valid, and at most a day
     */
    fun send(frame: ByteArray, key: String, ttlSeconds: Long) {
        require(frame.size in 1..SecureFrame.MAX_BYTES) { "frame of ${frame.size} bytes" }
        require(ttlSeconds in 1..MAX_TTL_SECONDS) { "ttl of $ttlSeconds s" }
        val headers = mapOf("Idempotency-Key" to requireUuid(key), "WakeMesh-Ttl" to ttlSeconds.toString())
        authorized("POST", "/v1/mailbox", frame, headers).require(ACCEPTED)
    }

    /** The next frames for this device. They stay in the relay until [confirm]. */
    fun read(position: CloudPosition): CloudRead {
        val path = "/v1/mailbox?after=${position.cursor}&resynced=${position.losses}"
        val answer = authorized("GET", path, maxAnswer = MAX_PAGE_BYTES)
        if (answer.status == GONE) {
            return CloudRead.Lost(CloudPosition(answer.number("resumeAfter"), answer.number("losses")))
        }
        answer.require(OK)
        val newLosses = answer.header("WakeMesh-Losses")?.let { text ->
            relayNumber(text)?.takeIf { it > 0 } ?: throw IOException("bad number of losses")
        }
        return CloudRead.Page(readPage(answer.body, position.cursor), answer.header("WakeMesh-More") == "1", newLosses)
    }

    /**
     * Everything up to [cursor] is stored here, and the relay may forget it.
     *
     * @return false when the relay has never given out this cursor. The next [read] then tells where to continue
     */
    fun confirm(cursor: Long): Boolean {
        val answer = authorized("POST", "/v1/receipts", """{"cursor":$cursor}""".encodeToByteArray())
        if (answer.status == CONFLICT) return false
        answer.require(NO_CONTENT)
        return true
    }

    /**
     * Opens a live connection that continues after [position]. It replaces an earlier one of this device.
     *
     * @throws CloudRefusal with the status 410 when frames were lost: [read] tells where to continue
     */
    internal fun stream(position: CloudPosition): CloudStream {
        val path = "/v1/stream?after=${position.cursor}&resynced=${position.losses}"
        fun attempt(token: String) =
            CloudStream(http.connect(path, authorization(token), CloudStream.MAX_MESSAGE, pingMs), position.cursor)
        val used = token ?: signIn(ended = null)
        return try {
            try {
                attempt(used)
            } catch (e: UpgradeRefused) {
                if (e.status != UNAUTHORIZED) throw e
                attempt(signIn(ended = used))
            }
        } catch (e: UpgradeRefused) {
            throw CloudRefusal(e.status, pauseOf(e.retryAfter))
        }
    }

    private fun readPage(body: ByteArray, after: Long): List<CloudFrame> {
        val buffer = ByteBuffer.wrap(body)
        var last = after
        return buildList {
            while (buffer.hasRemaining()) {
                if (buffer.remaining() < ENTRY_HEADER_BYTES) throw IOException("the page ends too early")
                val cursor = buffer.getLong()
                val size = buffer.getInt()
                // An old cursor would make the inbox go back, and the same frames would come for ever.
                if (cursor <= last || cursor > MAX_RELAY_NUMBER) throw IOException("the page is not in order")
                if (size !in 1..minOf(SecureFrame.MAX_BYTES, buffer.remaining())) throw IOException("frame of $size bytes")
                last = cursor
                add(CloudFrame(cursor, ByteArray(size).also { buffer.get(it) }))
            }
        }
    }

    /** The session may end at any time, so one more attempt follows with a new one. */
    private fun authorized(
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        maxAnswer: Int = MAX_ANSWER_BYTES,
    ): RelayAnswer {
        fun attempt(token: String) = request(method, path, body, headers + authorization(token), maxAnswer)
        val used = token ?: signIn(ended = null)
        val answer = attempt(used)
        return if (answer.status == UNAUTHORIZED) attempt(signIn(ended = used)) else answer
    }

    /** Another thread may have replaced the session that has [ended]. */
    private fun signIn(ended: String?): String = synchronized(signInLock) {
        token?.takeIf { it != ended }?.let { return it }
        val asked = request("POST", "/v1/challenges", """{"device":"$deviceId"}""".encodeToByteArray())
        asked.require(OK)
        val challenge = asked.word("challenge")
        val proof = """{"device":"$deviceId","challenge":"$challenge","signature":"${prove(challenge)}"}"""
        val answer = request("POST", "/v1/sessions", proof.encodeToByteArray())
        answer.require(CREATED)
        answer.word("token").also { token = it }
    }

    private fun prove(challenge: String): String {
        val bytes = try {
            Base64.getUrlDecoder().decode(challenge)
        } catch (e: IllegalArgumentException) {
            throw IOException("bad challenge", e)
        }
        // With a free length another server could move the border to its own name, and the proof would fit elsewhere.
        if (bytes.size != CHALLENGE_BYTES) throw IOException("challenge of ${bytes.size} bytes")
        val signed = cloudContext("session", uuidBytes(route), uuidBytes(deviceId), bytes, http.host.encodeToByteArray())
        val signature = try {
            signer.sign(signed)
        } catch (e: GeneralSecurityException) {
            throw IOException("cannot sign", e)
        } catch (e: ProviderException) {
            throw IOException("cannot sign", e)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signature)
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray?,
        headers: Map<String, String> = emptyMap(),
        maxAnswer: Int = MAX_ANSWER_BYTES,
    ): RelayAnswer = http.request(method, path, headers + ("WakeMesh-Route" to route), body, maxAnswer)

    private fun authorization(token: String) = mapOf("WakeMesh-Route" to route, "Authorization" to "Bearer $token")

    private fun RelayAnswer.require(vararg expected: Int) {
        if (status in expected) return
        throw CloudRefusal(status, pauseOf(header("Retry-After")))
    }

    private fun pauseOf(retryAfter: String?): Long? =
        retryAfter?.toLongOrNull()?.takeIf { it in 0..MAX_TTL_SECONDS }?.let(TimeUnit.SECONDS::toMillis)

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val ACCEPTED = 202
        const val NO_CONTENT = 204
        const val UNAUTHORIZED = 401
        const val CONFLICT = 409
        const val GONE = 410

        const val TIMEOUT_MS = 30_000

        /** A lost connection is noticed within two of them. More often would cost battery for nothing. */
        const val PING_MS = 60_000L
        const val MAX_TTL_SECONDS = 86_400L
        const val CHALLENGE_BYTES = 56
        const val ENTRY_HEADER_BYTES = Long.SIZE_BYTES + Int.SIZE_BYTES

        /** `PAGE_FRAMES` of the relay. */
        const val PAGE_FRAMES = 32
        const val MAX_PAGE_BYTES = PAGE_FRAMES * (ENTRY_HEADER_BYTES + SecureFrame.MAX_BYTES)
        const val MAX_ANSWER_BYTES = 4 * 1024
    }
}
