package dev.wakemesh.channel

import com.google.crypto.tink.Aead
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HpkePrivateKey
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.util.Bytes
import com.google.protobuf.ByteString
import java.security.GeneralSecurityException

/** The only accepted suite. `NO_PREFIX` keeps the output equal to `enc | ct` of RFC 9180. */
internal object Hpke {
    val PARAMETERS: HpkeParameters = HpkeParameters.builder()
        .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
        .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
        .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
        .setVariant(HpkeParameters.Variant.NO_PREFIX)
        .build()

    init {
        HybridConfig.register()
    }

    fun seal(publicKey: ByteString, plaintext: ByteArray, info: ByteArray): ByteArray {
        val key = HpkePublicKey.create(PARAMETERS, Bytes.copyFrom(publicKey.toByteArray()), null)
        return keysetOf(KeysetHandle.importKey(key))
            .getPrimitive(RegistryConfiguration.get(), HybridEncrypt::class.java)
            .encrypt(plaintext, info)
    }

    /** False for a wrong size and for points that give a shared secret known to everybody. */
    fun isUsable(publicKey: ByteString): Boolean = try {
        seal(publicKey, ByteArray(0), ByteArray(0)).isNotEmpty()
    } catch (_: GeneralSecurityException) {
        false
    }

    fun keysetOf(entry: KeysetHandle.Builder.Entry): KeysetHandle =
        KeysetHandle.newBuilder().addEntry(entry.withRandomId().makePrimary()).build()
}

/** Encrypts the private `hpke` key for storage. The wrapping key must never leave the device. */
interface KeyWrapper {
    fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray

    /** @throws java.security.GeneralSecurityException when the bytes or [associatedData] do not fit. */
    fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray
}

/**
 * The node's `hpke` key pair. After a rotation the keyset also holds the previous key, and a frame is
 * opened with the one that fits.
 */
class HpkeKeys(internal val keyset: KeysetHandle) {
    init {
        for (index in 0 until keyset.size()) {
            require(keyset.getAt(index).key.parameters == Hpke.PARAMETERS) { "key $index has another suite" }
        }
    }

    private val decrypt = keyset.getPrimitive(RegistryConfiguration.get(), HybridDecrypt::class.java)

    /** Goes into `Member.hpke_key`. */
    val publicKey: ByteString =
        ByteString.copyFrom((keyset.primary.key as HpkePrivateKey).publicKey.publicKeyBytes.toByteArray())

    internal fun open(sealed: ByteArray, info: ByteArray): ByteArray = decrypt.decrypt(sealed, info)

    /** The only way to store the private key. [associatedData] binds it to the other keys of the node. */
    fun wrapped(wrapper: KeyWrapper, associatedData: ByteArray): ByteArray =
        TinkProtoKeysetFormat.serializeEncryptedKeyset(keyset, wrapper.toAead(), associatedData, RegistryConfiguration.get())

    override fun toString(): String = "HpkeKeys(size=${keyset.size()})"

    companion object {
        fun generate(): HpkeKeys =
            HpkeKeys(Hpke.keysetOf(KeysetHandle.generateEntryFromParameters(Hpke.PARAMETERS)))

        /** @throws java.security.GeneralSecurityException when the bytes were not made by [wrapped] with the same data. */
        fun unwrap(wrapped: ByteArray, wrapper: KeyWrapper, associatedData: ByteArray): HpkeKeys {
            // Registers the key type before it is parsed.
            val expected = Hpke.PARAMETERS
            val keyset = TinkProtoKeysetFormat.parseEncryptedKeyset(wrapped, wrapper.toAead(), associatedData, RegistryConfiguration.get())
            if (keyset.primary.key.parameters != expected) throw GeneralSecurityException("stored key has another suite")
            return HpkeKeys(keyset)
        }

        private fun KeyWrapper.toAead() = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray =
                wrap(plaintext, associatedData ?: ByteArray(0))

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray =
                unwrap(ciphertext, associatedData ?: ByteArray(0))
        }
    }
}
