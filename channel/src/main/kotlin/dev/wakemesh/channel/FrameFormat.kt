package dev.wakemesh.channel

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** Protected WM/1 frame, see ADR-004: `header | len(signature)(2) | signature | enc_ct`. */
object SecureFrame {
    /** Largest frame. A transport must refuse a longer one before it allocates memory for it. */
    const val MAX_BYTES = 64 * 1024

    internal const val VERSION: Byte = 1

    /** HPKE X25519, HKDF-SHA256, AES-256-GCM and ECDSA P-256 with SHA-256. */
    internal const val SUITE: Byte = 1
    internal const val HEADER_BYTES = 2 + 3 * 16 + 8

    /** DER form of a P-256 signature. */
    internal const val MAX_SIGNATURE_BYTES = 72

    /** `enc` and the tag of AES-GCM. */
    internal const val HPKE_OVERHEAD_BYTES = 32 + 16

    /** Who the frame says it is from. Nothing is proven by that. Null when these are not the bytes of a frame. */
    fun senderOf(bytes: ByteArray): String? = (parseFrame(bytes) as? ParseResult.Parsed)?.frame?.header?.senderId
}

private val CONTEXT_LABEL = "WakeMesh/WM1/e2e".encodeToByteArray() + 0

internal data class FrameHeader(val groupId: String, val senderId: String, val recipientId: String, val epoch: Long) {
    /** All fields have a fixed length, so two different headers never give the same bytes. */
    fun toBytes(): ByteArray = ByteBuffer.allocate(SecureFrame.HEADER_BYTES)
        .put(SecureFrame.VERSION)
        .put(SecureFrame.SUITE)
        .putUuid(groupId)
        .putUuid(senderId)
        .putUuid(recipientId)
        .putLong(epoch)
        .array()

    /** `info` of HPKE and the beginning of the signed bytes. */
    fun context(): ByteArray = CONTEXT_LABEL + toBytes()
}

internal class ParsedFrame(val header: FrameHeader, val signature: ByteArray, val sealed: ByteArray)

internal sealed interface ParseResult {
    class Parsed(val frame: ParsedFrame) : ParseResult

    data class Failed(val refusal: FrameRefusal) : ParseResult
}

internal fun writeFrame(header: FrameHeader, signature: ByteArray, sealed: ByteArray): ByteArray {
    require(signature.size in 1..SecureFrame.MAX_SIGNATURE_BYTES) { "signature has ${signature.size} bytes" }
    return ByteArrayOutputStream(SecureFrame.HEADER_BYTES + 2 + signature.size + sealed.size).apply {
        write(header.toBytes())
        write(signature.size ushr 8)
        write(signature.size)
        write(signature)
        write(sealed)
    }.toByteArray()
}

internal fun parseFrame(bytes: ByteArray): ParseResult {
    if (bytes.size > SecureFrame.MAX_BYTES) return ParseResult.Failed(FrameRefusal.TOO_LARGE)
    if (bytes.size < SecureFrame.HEADER_BYTES + 2) return ParseResult.Failed(FrameRefusal.MALFORMED)
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.get() != SecureFrame.VERSION || buffer.get() != SecureFrame.SUITE) {
        return ParseResult.Failed(FrameRefusal.UNSUPPORTED_VERSION)
    }
    val header = FrameHeader(buffer.getUuid(), buffer.getUuid(), buffer.getUuid(), buffer.getLong())
    val signatureSize = buffer.getShort().toInt() and 0xFFFF
    val sealedSize = buffer.remaining() - signatureSize
    if (signatureSize !in 1..SecureFrame.MAX_SIGNATURE_BYTES || sealedSize <= SecureFrame.HPKE_OVERHEAD_BYTES) {
        return ParseResult.Failed(FrameRefusal.MALFORMED)
    }
    val signature = ByteArray(signatureSize).also { buffer.get(it) }
    val sealed = ByteArray(sealedSize).also { buffer.get(it) }
    return ParseResult.Parsed(ParsedFrame(header, signature, sealed))
}

private fun ByteBuffer.putUuid(value: String): ByteBuffer =
    UUID.fromString(value).let { putLong(it.mostSignificantBits).putLong(it.leastSignificantBits) }

private fun ByteBuffer.getUuid(): String = UUID(getLong(), getLong()).toString()
