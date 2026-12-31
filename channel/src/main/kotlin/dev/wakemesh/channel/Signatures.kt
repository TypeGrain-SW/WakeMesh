package dev.wakemesh.channel

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.SignatureVerifier
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Signs with the node's `sign` key. The private key stays in the Android Keystore, so the channel only
 * sees this port. The result is an ECDSA P-256 signature with SHA-256 in DER form. A failure is reported
 * with a GeneralSecurityException or a ProviderException.
 */
fun interface FrameSigner {
    fun sign(message: ByteArray): ByteArray
}

/** ECDSA P-256 with SHA-256. Checks frames and the owner's signature of a composition. */
object EcdsaP256Verifier : SignatureVerifier {
    private const val POINT_BYTES = 64

    /** DER of a P-256 SubjectPublicKeyInfo up to the coordinates of an uncompressed point. */
    private val SPKI_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d03010703420004"
        .chunked(2) { it.toString().toInt(16).toByte() }.toByteArray()

    /** Another curve or algorithm must not get in through a key. Does not check that the point is on the curve. */
    fun isP256Key(publicKey: ByteString): Boolean =
        publicKey.size() == SPKI_PREFIX.size + POINT_BYTES && publicKey.startsWith(ByteString.copyFrom(SPKI_PREFIX))

    override fun verify(publicKey: ByteString, message: ByteArray, signature: ByteString): Boolean {
        if (!isP256Key(publicKey)) throw InvalidKeyException("not an uncompressed P-256 key")
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicKey.toByteArray()))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(message)
            verify(signature.toByteArray())
        }
    }
}
