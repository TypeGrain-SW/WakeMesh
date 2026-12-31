package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import dev.wakemesh.channel.PeerTrust
import dev.wakemesh.protocol.v1.PairingTicket as WireTicket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal const val PAIRING_VERSION = 1
internal const val NONCE_BYTES = 16
private const val SHA256_BYTES = 32
private const val PREFIX = "WM1:"

/** Longer text is not our code and is not worth decoding. */
private const val MAX_TEXT_CHARS = 512

/** SHA-256 of a `tls` key. People compare it as a whole when there is no QR code. */
@JvmInline
value class KeyFingerprint private constructor(val bytes: ByteString) {
    /** Eight groups of eight digits for the screen. */
    val groups: List<String> get() = hex.chunked(8)

    val hex: String get() = bytes.joinToString("") { "%02x".format(it) }

    companion object {
        fun of(tlsKey: ByteString): KeyFingerprint =
            KeyFingerprint(ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(tlsKey.toByteArray())))

        internal fun ofBytes(bytes: ByteString): KeyFingerprint? =
            KeyFingerprint(bytes).takeIf { bytes.size() == SHA256_BYTES }
    }
}

/** What the QR code of a station says. The nonce is a secret until the invitation ends. */
class PairingTicket(
    val host: String,
    val port: Int,
    val station: KeyFingerprint,
    val nonce: ByteString,
    val expiresUtcMs: Long,
) {
    init {
        require(isAddress(host) && port in 1..65_535 && nonce.size() == NONCE_BYTES) { "bad ticket" }
    }

    /** Refuses every other station before the phone sends anything. */
    val trust: PeerTrust get() = PeerTrust { KeyFingerprint.of(it) == station }

    fun encode(): String {
        val bytes = WireTicket.newBuilder()
            .setVersion(PAIRING_VERSION).setHost(host).setPort(port)
            .setStationKeySha256(station.bytes).setNonce(nonce).setExpiresUtcMs(expiresUtcMs)
            .build().toByteArray()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    override fun toString(): String = "PairingTicket"

    companion object {
        fun newNonce(random: SecureRandom = SecureRandom()): ByteString =
            ByteString.copyFrom(ByteArray(NONCE_BYTES).also(random::nextBytes))

        /** Any text that a camera may see. Null when it is not a code of this version. */
        fun parse(text: String): PairingTicket? {
            if (!text.startsWith(PREFIX) || text.length > MAX_TEXT_CHARS) return null
            val wire = try {
                WireTicket.parseFrom(Base64.getUrlDecoder().decode(text.substring(PREFIX.length)))
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: InvalidProtocolBufferException) {
                return null
            }
            val station = KeyFingerprint.ofBytes(wire.stationKeySha256)
            val isValid = wire.version == PAIRING_VERSION && isAddress(wire.host) && wire.port in 1..65_535 &&
                wire.nonce.size() == NONCE_BYTES
            if (station == null || !isValid) return null
            return PairingTicket(wire.host, wire.port, station, wire.nonce, wire.expiresUtcMs)
        }
    }
}

private val IPV4 = Regex("(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}")
private val IPV6 = Regex("(?=.*:.*:)[0-9a-fA-F:.]{2,45}(%[0-9A-Za-z._-]{1,16})?")

/** Only a literal address. A name from a foreign code must not cause a DNS request. */
fun isAddress(host: String): Boolean = IPV4.matches(host) || IPV6.matches(host)
