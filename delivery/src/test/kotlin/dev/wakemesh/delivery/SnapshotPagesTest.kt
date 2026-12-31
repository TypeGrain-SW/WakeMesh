package dev.wakemesh.delivery

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord
import java.time.DayOfWeek
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SnapshotPagesTest {
    private fun records(count: Int, dates: Int): List<SnapshotRecord> = (1..count).map { number ->
        val spec = alarmSpec(DayOfWeek.entries.toSet()).copy(alarmId = AlarmId("30000000-0000-4000-8000-%012d".format(number)))
        val stamps = (0L until dates).map { LocalDate.of(2027, 1, 4).plusDays(it) }.map { OccurrenceStamp(it, at("${it}T07:00")) }
        SnapshotRecord.newBuilder().setAlarm(toWire(spec, stamps)).build()
    }

    private fun encoded(page: List<SnapshotRecord>): EncodeResult {
        val id = "40000000-0000-4000-8000-000000000001"
        val snapshot = Snapshot.newBuilder().setSnapshotId(id).setWriterId(PHONE.value).setWatermark(42)
            .setPage(1).setTotal(1).addAllRecords(page).build()
        return WireCodec().encode(EnvelopeHeader(GROUP, PHONE.value, BEDROOM.value, id, 1, 1, 2), Payload.Snapshot(snapshot))
    }

    @Test
    fun `every page of alarms with a long horizon fits into a frame`() {
        val records = records(count = 100, dates = 32)
        assertTrue(encoded(records.take(64)) is EncodeResult.Rejected, "64 of them do not fit")

        val pages = records.pages(maxRecords = 64)
        assertEquals(records, pages.flatten())
        pages.forEach { assertTrue(encoded(it) is EncodeResult.Encoded, "${encoded(it)}") }
    }

    @Test
    fun `small records are divided by their number`() {
        assertEquals(listOf(64, 36), records(count = 100, dates = 1).pages(maxRecords = 64).map { it.size })
    }

    @Test
    fun `an empty state is one empty page`() {
        assertEquals(listOf(emptyList<SnapshotRecord>()), emptyList<SnapshotRecord>().pages(maxRecords = 64))
    }
}
