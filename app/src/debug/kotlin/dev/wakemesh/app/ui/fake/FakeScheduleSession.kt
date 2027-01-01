package dev.wakemesh.app.ui.fake

import dev.wakemesh.app.ui.pairing.LinkedDevice
import dev.wakemesh.app.ui.pairing.StationRole
import dev.wakemesh.app.ui.schedule.AlarmDraft
import dev.wakemesh.app.ui.schedule.AlarmItem
import dev.wakemesh.app.ui.schedule.ArmedState
import dev.wakemesh.app.ui.schedule.PrivateScheduleSession
import dev.wakemesh.app.ui.schedule.RiskState
import dev.wakemesh.app.ui.schedule.ScheduleSnapshot
import dev.wakemesh.app.ui.schedule.StationStatus
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.PeerContact
import dev.wakemesh.runtime.core.PlanDelivery
import dev.wakemesh.runtime.core.ReadinessIssue
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Debug only. Records drafts in memory. A saved alarm has unknown status until a station answers. */
class FakeScheduleSession(initial: ScheduleSnapshot = sampleSnapshot()) : PrivateScheduleSession {
    override val schedule = MutableStateFlow<ScheduleSnapshot?>(initial)

    override suspend fun save(draft: AlarmDraft): EditResult {
        val current = schedule.value ?: return EditResult.FAILED
        val saved = draft.copy(
            alarmId = draft.alarmId ?: UUID.randomUUID().toString(),
            baseRevision = (draft.baseRevision ?: 0) + 1,
        )
        val others = current.alarms.filter { it.draft.alarmId != saved.alarmId }
        schedule.value = current.copy(alarms = others + AlarmItem(saved, emptyList()))
        return EditResult.SAVED
    }

    override suspend fun delete(alarmId: String, baseRevision: Long): EditResult = update { alarms ->
        alarms.filter { it.draft.alarmId != alarmId }
    }

    override suspend fun setSkipped(alarmId: String, date: LocalDate, skipped: Boolean): EditResult = update { alarms ->
        alarms.map {
            val dates = if (skipped) it.skippedDates + date else it.skippedDates - date
            if (it.draft.alarmId == alarmId) it.copy(skippedDates = dates) else it
        }
    }

    override suspend fun setAway(returnDate: LocalDate?): EditResult {
        schedule.value = schedule.value?.let { it.copy(awayUntilUtcMs = returnDate?.atStartOfDay(it.zone)?.toInstant()?.toEpochMilli()) }
        return EditResult.SAVED
    }

    override suspend fun dismissRemoval(): EditResult {
        schedule.value = schedule.value?.copy(wasRemoved = false)
        return EditResult.SAVED
    }

    override fun touch() = Unit

    private fun update(change: (List<AlarmItem>) -> List<AlarmItem>): EditResult {
        val current = schedule.value ?: return EditResult.FAILED
        schedule.value = current.copy(alarms = change(current.alarms))
        return EditResult.SAVED
    }
}

private fun sampleStation(id: String, role: StationRole, contact: PeerContact) =
    LinkedDevice(id, role, isSelf = false, isOwner = false, canControlRing = true, isLeaving = false, contact)

fun sampleSnapshot(lastContactUtcMs: Long = 1_798_700_000_000) = ScheduleSnapshot(
    zone = ZoneId.of("Asia/Jerusalem"),
    selfId = "phone",
    devices = listOf(
        LinkedDevice("phone", role = null, isSelf = true, isOwner = true, canControlRing = true, isLeaving = false),
        sampleStation("station-b", StationRole.BEDROOM, PeerContact(isConnected = false, lastContactUtcMs, PlanDelivery.CONFIRMED)),
        sampleStation("station-o", StationRole.OFFICE, PeerContact(isConnected = false, lastUtcMs = null, PlanDelivery.WAITING)),
    ),
    alarms = listOf(
        AlarmItem(
            draft = AlarmDraft(
                alarmId = "alarm-1",
                baseRevision = 3,
                isoDays = setOf(7, 1, 2, 3, 4),
                targets = mapOf("station-b" to 0, "station-o" to 300),
                label = "Work",
            ),
            status = listOf(
                StationStatus("station-b", ArmedState.ARMED, RiskState.NONE),
                StationStatus("station-o", ArmedState.UNKNOWN, RiskState.MAY_NOT_RING),
            ),
            nextDate = LocalDate.parse("2027-01-01"),
            nextUtcMs = 1_798_779_600_000,
            skippedDates = listOf(LocalDate.parse("2027-01-03")),
        ),
    ),
    issues = setOf(ReadinessIssue.NOTIFICATIONS_OFF),
)
