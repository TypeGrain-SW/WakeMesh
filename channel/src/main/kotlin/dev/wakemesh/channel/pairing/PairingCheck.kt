package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import java.math.BigInteger
import java.security.MessageDigest

private val CODE_LABEL = "WakeMesh/WM1/pairing-code".encodeToByteArray() + 0
private const val CODE_DIGITS = 8

/** What the owner compares on the two screens before the confirmation. Both sides must show the same. */
sealed interface PairingCheck {
    /**
     * With the QR code. The phone already knows the key of the station, so the code only helps to notice
     * that another phone got there first.
     */
    data class ShortCode(val digits: String) : PairingCheck

    /**
     * Without the QR code. The whole fingerprints must be compared: a short code could be matched by
     * somebody between the devices.
     */
    data class Fingerprints(val station: KeyFingerprint, val phone: KeyFingerprint) : PairingCheck

    companion object {
        /** [nonce] is null without the QR code. */
        internal fun of(stationKey: ByteString, phoneKey: ByteString, nonce: ByteString?): PairingCheck {
            val station = KeyFingerprint.of(stationKey)
            val phone = KeyFingerprint.of(phoneKey)
            if (nonce == null) return Fingerprints(station, phone)
            val hash = MessageDigest.getInstance("SHA-256").run {
                update(CODE_LABEL)
                update(station.bytes.toByteArray())
                update(phone.bytes.toByteArray())
                digest(nonce.toByteArray())
            }
            val number = BigInteger(1, hash).mod(BigInteger.TEN.pow(CODE_DIGITS))
            return ShortCode(number.toString().padStart(CODE_DIGITS, '0'))
        }
    }
}
