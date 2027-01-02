package dev.wakemesh.runtime.cloud

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.cloud.CloudEnd
import dev.wakemesh.channel.cloud.CloudPosition
import dev.wakemesh.channel.cloud.CloudRefusal
import dev.wakemesh.runtime.storage.CloudRecord
import dev.wakemesh.runtime.storage.CloudStore
import dev.wakemesh.runtime.storage.StorageException
import java.io.DataInputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

const val ENROLL_KEY = "enroll"

/** Survives the process. */
class MemoryCloudStore : CloudStore {
    var record: CloudRecord? = null
    var isBroken = false

    private fun check() {
        if (isBroken) throw StorageException("disk is full")
    }

    override suspend fun load() = check().let { record }

    override suspend fun save(record: CloudRecord) {
        check()
        this.record = record
    }
}

/** The rules of the worker (ADR-008) that matter to a device, in memory. Signatures are real. */
class FakeRelay {
    class Mail(val cursor: Long, val frame: ByteArray, val key: String)

    class Box {
        var last = 0L
        var losses = 0L
        val mails = mutableListOf<Mail>()
        val keys = mutableSetOf<String>()
    }

    class Group(val epoch: Long, val ownerId: String, val members: Map<String, ByteString>, val boxes: Map<String, Box>)

    val groups = HashMap<String, Group>()

    /** Devices without a way to the relay. */
    val unreachable = mutableSetOf<String>()
    var created = 0
    var replaced = 0
    var deleted = 0
    var sent = 0

    /** Keys of all requests to send, also of the repeated ones. */
    val attempts = mutableListOf<String>()

    /** The next answer of this kind is lost on its way back. */
    var losesAnswer = false
    private val changes = MutableStateFlow(0)

    private var breaks = 0
    private var latest = ""

    /** The group that was started last. */
    val group get() = groups.getValue(latest)

    fun box(deviceId: String) = group.boxes.getValue(deviceId)

    /** As when the mailbox was full or the time was over. */
    fun lose(deviceId: String) {
        val box = box(deviceId)
        box.mails.clear()
        box.losses++
        changes.value++
    }

    fun put(deviceId: String, frame: ByteArray) {
        val box = box(deviceId)
        box.mails += Mail(++box.last, frame, UUID.randomUUID().toString())
        changes.value++
    }

    /** Every open connection ends with an error, as after a silence. */
    fun breakConnections() {
        breaks++
        changes.value++
    }

    fun wake() {
        changes.value++
    }

    fun link(route: String, deviceId: String, signer: FrameSigner) = object : CloudLink {
        private fun reach() {
            if (deviceId in unreachable) throw IOException("no way")
        }

        private fun group(): Group {
            reach()
            val group = groups[route] ?: throw CloudRefusal(404, null)
            val key = group.members[deviceId] ?: throw CloudRefusal(403, null)
            if (!EcdsaP256Verifier.verify(key, PROOF, ByteString.copyFrom(signer.sign(PROOF)))) throw CloudRefusal(403, null)
            return group
        }

        private fun answer() {
            if (losesAnswer) {
                losesAnswer = false
                throw IOException("the answer was lost")
            }
        }

        override suspend fun createGroup(enrollKey: String, roster: ByteArray) {
            reach()
            if (enrollKey != ENROLL_KEY) throw CloudRefusal(403, null)
            if (route in groups) throw CloudRefusal(409, null)
            groups[route] = read(roster) { it.members.getValue(it.ownerId) }
            latest = route
            created++
            wake()
            answer()
        }

        override suspend fun replaceRoster(roster: ByteArray) {
            val old = group()
            val next = read(roster) { old.members.getValue(old.ownerId) }
            if (next.epoch <= old.epoch) throw CloudRefusal(409, null)
            groups[route] = Group(next.epoch, next.ownerId, next.members, next.members.mapValues { (id, _) -> old.boxes[id] ?: Box() })
            replaced++
            wake()
            answer()
        }

        override suspend fun deleteGroup() {
            if (deviceId != group().ownerId) throw CloudRefusal(403, null)
            groups.remove(route)
            deleted++
            wake()
            answer()
        }

        override suspend fun send(frame: ByteArray, key: String, ttlSeconds: Long) {
            check(ttlSeconds in 1..86_400)
            val to = recipientOf(frame)
            attempts += key
            val box = group().boxes[to] ?: throw CloudRefusal(403, null)
            if (box.keys.add(key)) {
                put(to, frame)
                sent++
            }
            answer()
        }

        override suspend fun pull(sink: CloudSink): Boolean {
            val box = group().boxes.getValue(deviceId)
            if (sink.position().losses < box.losses) sink.save(emptyList(), CloudPosition(sink.position().cursor, box.losses), isLost = true)
            val news = box.mails.filter { it.cursor > sink.position().cursor }
            if (news.isNotEmpty()) sink.save(news.map { it.frame }, CloudPosition(news.last().cursor, box.losses), isLost = false)
            box.mails.removeAll { it.cursor <= sink.position().cursor }
            return false
        }

        override suspend fun listen(sink: CloudSink): CloudEnd {
            val known = breaks
            while (true) {
                if (breaks != known) throw IOException("silence")
                val seen = changes.value
                val box = group().boxes.getValue(deviceId)
                if (sink.position().losses < box.losses) return CloudEnd.LOST
                val _ = pull(sink)
                changes.first { it != seen }
            }
        }
    }

    private fun read(body: ByteArray, signKey: (Group) -> ByteString): Group {
        val input = DataInputStream(body.inputStream())
        fun id() = UUID(input.readLong(), input.readLong()).toString()
        fun bytes() = ByteString.copyFrom(ByteArray(input.readShort().toInt()).also(input::readFully))
        repeat(2) { id() }
        val epoch = input.readLong()
        val owner = id()
        val members = (1..input.readByte()).associate { id() to bytes() }
        val document = body.copyOf(body.size - input.available())
        val group = Group(epoch, owner, members, members.mapValues { Box() })
        val signed = "WakeMesh/cloud/roster/1".encodeToByteArray() + byteArrayOf(0) + document
        if (!EcdsaP256Verifier.verify(signKey(group), signed, bytes())) throw CloudRefusal(403, null)
        return group
    }

    private companion object {
        val PROOF = "proof".encodeToByteArray()
    }
}

/** The third ID of the header, see ADR-004. */
private fun recipientOf(frame: ByteArray): String = DataInputStream(frame.inputStream(2 + 2 * 16, 16)).run { UUID(readLong(), readLong()).toString() }
