package dev.wakemesh.simulator.mapping

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.DecodeResult
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.scenario.Step
import dev.wakemesh.simulator.scenario.alarmSpec
import dev.wakemesh.simulator.scenario.at
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDate

class MessageMappingTest {
    private val codec = WireCodec()
    private val message = MessageId("70000000-0000-4000-8000-000000000001")
    private val sent = at("2026-12-30T22:00:00")
    private val origin = Origin.Remote(Station.P.id, message, 1, sent)
    private val id = OccurrenceId(World.alarmId(1), LocalDate.parse("2026-12-31"))
    private val base = at("2026-12-31T07:00:00")

    /** Domain, WM/1 bytes and back. */
    private fun transfer(outbound: Outbound): Pair<ByteArray, Payload> {
        val header = EnvelopeHeader(World.GROUP_ID, Station.P.id.value, Station.B.id.value, message.value, 1, sent, sent + 60_000)
        val encoded = codec.encode(header, outbound.toPayload(Station.P.id)) as EncodeResult.Encoded
        return encoded.bytes to (codec.decode(encoded.bytes) as DecodeResult.Decoded).payload
    }

    @Test
    fun `a plan loses only its private label`() {
        val spec = alarmSpec(Step.SetAlarm(42, "07:00")).copy(movedRevision = 41)
        val stamps = listOf(
            OccurrenceStamp(id.date, base, skipped = true),
            OccurrenceStamp(id.date.plusDays(3), base + 3 * 86_400_000L, skipped = false, skipRevision = 43, movedRevision = 0),
        )

        val (bytes, payload) = transfer(Outbound.Upsert(spec, stamps))

        assertNotNull(spec.privateLabel)
        assertEquals(Input.UpsertAlarm(origin, spec.copy(privateLabel = null), stamps), payload.toInput(origin))
        assertFalse(spec.privateLabel.orEmpty() in String(bytes, Charsets.ISO_8859_1))
    }

    @Test
    fun `other messages keep every field`() {
        val report = PresenceReport(PresenceStatus.AWAY_CONFIRMED, sent, sent + 1_000)
        val expected = mapOf(
            Outbound.Delete(id.alarmId, 43) to Input.DeleteAlarm(origin, id.alarmId, 43),
            Outbound.Skip(id, 44, true) to Input.SkipOccurrence(origin, id, 44, true),
            Outbound.Stop(id, 42, 1) to Input.RemoteStop(origin, id, 42, 1),
            Outbound.Snooze(id, 42, 1, base) to Input.RemoteSnooze(origin, id, 42, 1, base),
            Outbound.Armed(id, 42, 1, base) to Input.PeerArmed(origin, id, 42, 1, base),
            Outbound.Presence(5, PresenceSource.MANUAL, report) to Input.PresenceUpdate(origin, 5, PresenceSource.MANUAL, report),
        )
        for ((outbound, input) in expected) assertEquals(input, transfer(outbound).second.toInput(origin))
    }

    @Test
    fun `a sound report has no engine input`() = assertNull(transfer(Outbound.Triggered(id, 42, 0)).second.toInput(origin))

    @Test
    fun `an acknowledgement of a duplicate carries the first result`() {
        val expected = mapOf(
            Reply(ResultCode.APPLIED) to ResultCode.APPLIED,
            Reply(ResultCode.DUPLICATE, original = ResultCode.APPLIED) to ResultCode.APPLIED,
            Reply(ResultCode.DUPLICATE, Reason.FORBIDDEN, ResultCode.REJECTED) to ResultCode.REJECTED,
            Reply(ResultCode.DUPLICATE, Reason.OUTDATED, ResultCode.STALE) to ResultCode.STALE,
            Reply(ResultCode.STALE, Reason.OUTDATED) to ResultCode.STALE,
            Reply(ResultCode.FAILED, Reason.UNKNOWN_PLAN) to ResultCode.FAILED,
            Reply(ResultCode.REJECTED, Reason.SKIP_LIMIT) to ResultCode.REJECTED,
        )
        for ((reply, original) in expected) assertEquals(original, reply.toAck(message).originalResult(), reply.toString())
    }
}
