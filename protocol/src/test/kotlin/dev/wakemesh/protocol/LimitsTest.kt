package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.SnapshotRecord
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The largest plan that WM/1 allows: 32 labels, 16 of them skipped, 32 capabilities. */
class LimitsTest {
    private val capabilities = (1..Wm1.MAX_CAPABILITIES).map { "%064d".format(it) }
    private val codec = WireCodec(capabilities.toSet())

    private val largestPlan: AlarmUpsert = AlarmUpsert.newBuilder()
        .setSpec(
            Scenario.spec().clearWeekdays().addAllWeekdays(1..7).setRevision(Long.MAX_VALUE).setMovedRevision(Long.MAX_VALUE)
                .addAllRequiredCapabilities(capabilities).clearTargets().addAllTargets(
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
                    .toBuilder().setSkipped(it % 2 == 1).setSkipRevision(Long.MAX_VALUE).setMovedRevision(Long.MAX_VALUE).build()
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
        assertTrue(frame.size < 9 * 1024, "${frame.size}")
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
        assertTrue(frame.size <= Wm1.MAX_ENVELOPE_BYTES, "${frame.size}")
    }
}
