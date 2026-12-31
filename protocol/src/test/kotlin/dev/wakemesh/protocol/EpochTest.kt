package dev.wakemesh.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class EpochTest {
    private val codec = WireCodec()
    private val exchange = setOf(Kind.HELLO, Kind.MEMBERSHIP, Kind.ACK, Kind.ERROR)

    private fun check(payload: Payload, senderEpoch: Long, currentEpoch: Long): EpochCheck =
        checkEpoch(codec.accepted(codec.encoded(payload, Samples.header.copy(membershipEpoch = senderEpoch))), currentEpoch)

    @TestFactory
    fun `a different epoch passes only the exchange of compositions`() = Samples.payloads.map { payload ->
        dynamicTest(payload.kind.name) {
            val expected = if (payload.kind in exchange) EpochCheck.EXCHANGE_ONLY else EpochCheck.WRONG_EPOCH
            assertEquals(expected, check(payload, senderEpoch = 1, currentEpoch = 2))
            assertEquals(expected, check(payload, senderEpoch = 3, currentEpoch = 2))
        }
    }

    @Test
    fun `every kind passes with the current epoch`() {
        Samples.payloads.forEach { assertEquals(EpochCheck.CURRENT, check(it, senderEpoch = 2, currentEpoch = 2)) }
    }
}
