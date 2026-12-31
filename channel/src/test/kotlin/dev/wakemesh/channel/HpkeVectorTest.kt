package dev.wakemesh.channel

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HpkePrivateKey
import com.google.crypto.tink.hybrid.HpkePublicKey
import com.google.crypto.tink.util.Bytes
import com.google.crypto.tink.util.SecretBytes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun hex(value: String): ByteArray = value.chunked(2) { it.toString().toInt(16).toByte() }.toByteArray()

internal fun hpkeKeys(publicKey: ByteArray, privateKey: ByteArray): HpkeKeys {
    val public = HpkePublicKey.create(Hpke.PARAMETERS, Bytes.copyFrom(publicKey), null)
    val private = HpkePrivateKey.create(public, SecretBytes.copyFrom(privateKey, InsecureSecretKeyAccess.get()))
    return HpkeKeys(Hpke.keysetOf(KeysetHandle.importKey(private)))
}

/**
 * Official vector of RFC 9180 (cfrg/draft-irtf-cfrg-hpke, test-vectors.json) with mode 0, kem 32, kdf 1,
 * aead 2. Its messages have associated data and Tink always uses none, so the body is sealed here with
 * the key and the nonce of the vector. The key agreement and the key schedule are checked as published.
 */
class HpkeVectorTest {
    private val keys = hpkeKeys(
        publicKey = hex("430f4b9859665145a6b1ba274024487bd66f03a2dd577d7753c68d7d7d00c00c"),
        privateKey = hex("497b4502664cfea5d5af0b39934dac72242a74f8480451e1aee7d6a53320333d"),
    )
    private val info = hex("4f6465206f6e2061204772656369616e2055726e")
    private val enc = hex("6c93e09869df3402d7bf231bf540fadd35cd56be14f97178f0954db94b7fc256")
    private val key = hex("f50b0609186798729ed0564b36ef2ef8044f1f9d05636874d1f46c819c7a669f")
    private val nonce = hex("151d9929e2449747889bc923")
    private val plaintext = hex("4265617574792069732074727574682c20747275746820626561757479")

    private fun aesGcm(aad: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(aad)
        doFinal(plaintext)
    }

    @Test
    fun `the key and the nonce give the published ciphertext`() {
        val published = "e5d84cd531cfb583096e7cfa9641bd3079cf3a91cda813c52deb5f512be9931980a41de125a925cdad859d5b7a"
        assertArrayEquals(hex(published), aesGcm("Count-0".encodeToByteArray()))
    }

    @Test
    fun `our suite derives the same key and nonce`() {
        assertArrayEquals(plaintext, keys.open(enc + aesGcm(ByteArray(0)), info))
    }
}
