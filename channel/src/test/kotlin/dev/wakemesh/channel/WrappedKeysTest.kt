package dev.wakemesh.channel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import dev.wakemesh.protocol.WireCodec
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class WrappedKeysTest {
    private class AesWrapper : KeyWrapper {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD(associatedData)
                iv + doFinal(plaintext)
            }

        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, 12))
                updateAAD(associatedData)
                doFinal(wrapped, 12, wrapped.size - 12)
            }
    }

    private val wrapper = AesWrapper()
    private val binding = byteArrayOf(1, 2)
    private val stored = office.hpke.wrapped(wrapper, binding)

    @Test
    fun `a stored key opens the same frames`() {
        val restored = HpkeKeys.unwrap(stored, wrapper, binding)
        assertEquals(office.hpke.publicKey, restored.publicKey)
        val opened = FrameOpener(office.id, restored, WireCodec()).open(seal().frame(), composition(), NOW)
        assertInstanceOf(OpenResult.Accepted::class.java, opened)
    }

    @Test
    fun `another wrapping key, binding or damage is refused`() {
        assertThrows<GeneralSecurityException> { HpkeKeys.unwrap(stored, AesWrapper(), binding) }
        assertThrows<GeneralSecurityException> { HpkeKeys.unwrap(stored, wrapper, byteArrayOf(1, 3)) }
        for (index in stored.indices step 7) {
            val damaged = stored.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            // A changed unencrypted description of the keyset may be ignored, but never gives another key.
            val result = runCatching { HpkeKeys.unwrap(damaged, wrapper, binding) }
            result.onSuccess { assertEquals(office.hpke.publicKey, it.publicKey) }
            result.onFailure { assertInstanceOf(GeneralSecurityException::class.java, it) }
        }
        assertThrows<GeneralSecurityException> { HpkeKeys.unwrap(ByteArray(0), wrapper, binding) }
    }
}
