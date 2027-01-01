package dev.wakemesh.channel.ble

import dev.wakemesh.channel.SecureFrame
import java.nio.ByteBuffer

/**
 * A part of a protected frame that fits in one GATT write or indication (RFC section 9), big-endian:
 * `transferId(4) index(2) count(2) totalLength(4) | bytes`.
 */
internal class Fragment(val transferId: Int, val index: Int, val count: Int, val totalLength: Int, val bytes: ByteArray) {
    fun toBytes(): ByteArray = ByteBuffer.allocate(HEADER_BYTES + bytes.size)
        .putInt(transferId)
        .putShort(index.toShort())
        .putShort(count.toShort())
        .putInt(totalLength)
        .put(bytes)
        .array()

    companion object {
        const val HEADER_BYTES = 4 + 2 + 2 + 4

        /** With the smallest MTU of 23 a write carries 20 bytes, and the largest frame still has few enough parts. */
        const val MIN_SIZE = 20

        /** Null when no frame can have such a part. */
        fun parse(data: ByteArray): Fragment? {
            if (data.size <= HEADER_BYTES) return null
            val buffer = ByteBuffer.wrap(data)
            val fragment = Fragment(
                transferId = buffer.getInt(),
                index = buffer.getShort().toUShort().toInt(),
                count = buffer.getShort().toUShort().toInt(),
                totalLength = buffer.getInt(),
                bytes = data.copyOfRange(HEADER_BYTES, data.size),
            )
            return fragment.takeIf { it.index < it.count && it.totalLength in it.count..SecureFrame.MAX_BYTES }
        }
    }
}
