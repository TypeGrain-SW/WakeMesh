package dev.wakemesh.channel.cloud

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.FrameSigner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID

/** Bytes to sign for one purpose (ADR-008). A signature made for another purpose never fits. */
internal fun cloudContext(purpose: String, vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply {
    write("WakeMesh/cloud/$purpose/1".encodeToByteArray())
    write(0)
    parts.forEach(::write)
}.toByteArray()

internal fun uuidBytes(id: String): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).writeUuid(id) }.toByteArray()

private fun DataOutputStream.writeUuid(id: String) {
    val uuid = UUID.fromString(id)
    writeLong(uuid.mostSignificantBits)
    writeLong(uuid.leastSignificantBits)
}

private val CANONICAL_UUID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** Other spellings are refused: these IDs go into headers, paths and JSON as they are. The text may be a secret route. */
internal fun requireUuid(id: String): String = id.also { require(CANONICAL_UUID.matches(it)) { "not a canonical UUID" } }

/**
 * Who may use the group in the cloud. Without roles, rights, names, TLS and HPKE keys: the relay does not need them.
 *
 * @property route address of the group in the cloud. A random ID that only the members know
 * @property signKeys `sign` keys by device ID, with the owner
 */
class CloudRoster(
    val route: String,
    val groupId: String,
    val epoch: Long,
    val ownerId: String,
    val signKeys: Map<String, ByteString>,
) {
    init {
        (signKeys.keys + route + groupId + ownerId).forEach(::requireUuid)
        require(epoch > 0) { "epoch $epoch" }
        require(signKeys.size <= MAX_MEMBERS) { "${signKeys.size} members" }
        require(ownerId in signKeys) { "the owner is not a member" }
        require(signKeys.values.all(EcdsaP256Verifier::isP256Key)) { "not a P-256 key" }
    }

    /** The body for the relay. After a change of the owner's key the previous key signs, as in ADR-007. */
    fun sign(owner: FrameSigner): ByteArray {
        val document = document()
        val signature = owner.sign(cloudContext("roster", document))
        return ByteArrayOutputStream().also {
            DataOutputStream(it).run {
                write(document)
                writeShort(signature.size)
                write(signature)
            }
        }.toByteArray()
    }

    private fun document(): ByteArray = ByteArrayOutputStream().also {
        DataOutputStream(it).run {
            writeUuid(route)
            writeUuid(groupId)
            writeLong(epoch)
            writeUuid(ownerId)
            writeByte(signKeys.size)
            signKeys.toSortedMap().forEach { (device, key) ->
                writeUuid(device)
                writeShort(key.size())
                write(key.toByteArray())
            }
        }
    }.toByteArray()

    private companion object {
        const val MAX_MEMBERS = 16
    }
}
