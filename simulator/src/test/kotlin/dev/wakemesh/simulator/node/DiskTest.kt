package dev.wakemesh.simulator.node

import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.v1.SyncRequest
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DiskTest {
    private val disk = Disk(State(Station.P.id, World.HOUSEHOLD))

    private fun message(id: String, sentUtcMs: Long) = QueuedMessage(
        MessageKey(MessageId(id), Station.B.id),
        Payload.SyncRequest(SyncRequest.getDefaultInstance()),
        sentUtcMs,
        expiresUtcMs = sentUtcMs + 1_000,
        corr = "test",
    )

    @Test
    fun `an effect that runs again after a crash does not renew the deadline of its message`() {
        val first = message("a", sentUtcMs = 1)
        disk.putOutbox(listOf(first))

        disk.putOutbox(listOf(message("b", sentUtcMs = 2), message("a", sentUtcMs = 2)))

        assertEquals(listOf(first, message("b", sentUtcMs = 2)), disk.image.outbox.values.toList())
    }
}
