package dev.wakemesh.channel.pairing

import com.google.protobuf.ByteString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.security.MessageDigest

class PairingTicketTest {
    private val key = ByteString.copyFromUtf8("station key")
    private val nonce = ByteString.copyFrom(ByteArray(16) { it.toByte() })
    private val ticket = PairingTicket("192.168.1.20", 47_800, KeyFingerprint.of(key), nonce, 1_800_000_000_000)

    @Test
    fun `the code is read back`() {
        for (host in listOf("192.168.1.20", "fe80::1%wlan0", "::1")) {
            val read = PairingTicket.parse(PairingTicket(host, 1, ticket.station, nonce, 7).encode())!!
            assertEquals(listOf<Any>(host, 1, ticket.station, nonce, 7L), listOf(read.host, read.port, read.station, read.nonce, read.expiresUtcMs))
        }
        // Small enough for a QR code that an ordinary camera reads.
        assertTrue(ticket.encode().length < 130, "${ticket.encode().length}")
    }

    @Test
    fun `other text is not a code`() {
        val text = ticket.encode()
        for (other in listOf("", "WM1:", "WM1:%%%", "https://example.com", text.drop(1), text.dropLast(20), "WM1:" + "A".repeat(2_000))) {
            assertNull(PairingTicket.parse(other), other)
        }
    }

    @Test
    fun `a name is not an address`() {
        for (host in listOf("example.com", "", "256.1.1.1", "1.2.3", "localhost", "1.2.3.4 ", "abc")) {
            assertFalse(isAddress(host), host)
            assertThrows<IllegalArgumentException> { PairingTicket(host, 1, ticket.station, nonce, 7) }
        }
    }

    @Test
    fun `the ticket trusts one key only`() {
        assertTrue(ticket.trust.isTrusted(key))
        assertFalse(ticket.trust.isTrusted(ByteString.copyFromUtf8("another key")))
        assertEquals("PairingTicket", ticket.toString())
    }

    @Test
    fun `the short code follows the ADR`() {
        fun sha(vararg parts: ByteArray) = MessageDigest.getInstance("SHA-256").digest(parts.reduce(ByteArray::plus))
        val phone = ByteString.copyFromUtf8("phone key")
        val hash = sha("WakeMesh/WM1/pairing-code".encodeToByteArray() + 0, sha(key.toByteArray()), sha(phone.toByteArray()), nonce.toByteArray())
        val expected = "%08d".format(BigInteger(1, hash).mod(BigInteger.valueOf(100_000_000)))
        assertEquals(PairingCheck.ShortCode(expected), PairingCheck.of(key, phone, nonce))
        assertNotEquals(PairingCheck.of(key, phone, nonce), PairingCheck.of(phone, key, nonce))
        assertEquals(8, expected.length)
    }
}
