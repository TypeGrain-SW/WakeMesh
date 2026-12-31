package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.SnapshotRecord
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** ADR-004: 65 536 bytes of a protected frame minus 2 KiB for its header, signature and HPKE. */
const val PROTECTED_ENVELOPE_LIMIT = 63_488

/** The largest plan that the domain may send: 32 labels, 16 of them skipped. */
class LimitsTest {
    private val codec = WireCodec()

    private val largestPlan: AlarmUpsert = AlarmUpsert.newBuilder()
        .setSpec(
            Scenario.spec().clearWeekdays().addAllWeekdays(1..7).setRevision(Long.MAX_VALUE).setMovedRevision(Long.MAX_VALUE).clearTargets().addAllTargets(
                // Three bytes per character is the most that UTF-8 needs for one UTF-16 unit.
                (1..Wm1.MAX_TARGETS).map {
                    Scenario.target(Scenario.messageId(it), Wm1.MAX_OFFSET_SEC, "HOME_ONLY").toBuilder()
                        .setSoundProfile("\u20ac".repeat(64)).build()
                },
            ),
        )
        .addAllOccurrences(
            (0 until Wm1.MAX_OCCURRENCES).map {
                Scenario.occurrence(LocalDate.parse("2026-12-31").plusDays(it.toLong()).toString(), Scenario.T0700 + it * 86_400_000L)
                    .toBuilder().setSkipped(it % 2 == 1).setSkipRevision(Long.MAX_VALUE).build()
            },
        )
        .build()

    @Test
    fun `the largest plan fits into one envelope`() {
        val payload = Payload.AlarmUpsert(largestPlan)
        val frame = codec.encoded(payload)
        val decoded = codec.accepted(frame).payload as Payload.AlarmUpsert
        assertEquals(payload, decoded)
        assertEquals(32 to 16, decoded.message.occurrencesCount to decoded.message.occurrencesList.count { it.skipped })
        assertTrue(frame.size < 8 * 1024, "${frame.size}")
    }

    @Test
    fun `seven largest plans fit into one snapshot page`() {
        val page = Samples.snapshot().clearRecords()
        repeat(7) {
            val id = "30000000-0000-4000-8000-%012d".format(it)
            val plan = largestPlan.toBuilder().setSpec(largestPlan.spec.toBuilder().setAlarmId(id)).clearOccurrences().addAllOccurrences(
                largestPlan.occurrencesList.map { label ->
                    label.toBuilder().setOccurrenceId(label.occurrenceId.replaceBefore('/', id)).build()
                },
            )
            page.addRecords(SnapshotRecord.newBuilder().setAlarm(plan))
        }
        val frame = codec.encoded(Payload.Snapshot(page.build()))
        assertTrue(frame.size <= PROTECTED_ENVELOPE_LIMIT, "${frame.size}")
    }
}
