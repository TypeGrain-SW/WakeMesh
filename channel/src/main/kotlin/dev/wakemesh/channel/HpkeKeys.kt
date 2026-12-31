package dev.wakemesh.channel

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HpkePrivateKey
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.util.Bytes
import com.google.protobuf.ByteString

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

    fun keysetOf(entry: KeysetHandle.Builder.Entry): KeysetHandle =
        KeysetHandle.newBuilder().addEntry(entry.withRandomId().makePrimary()).build()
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

    override fun toString(): String = "HpkeKeys(size=${keyset.size()})"

    companion object {
        fun generate(): HpkeKeys =
            HpkeKeys(Hpke.keysetOf(KeysetHandle.generateEntryFromParameters(Hpke.PARAMETERS)))
    }
}
