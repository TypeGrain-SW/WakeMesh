package dev.wakemesh.runtime.security

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicStationState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PublicStateBuilderTest {
    private val builder = PublicStateBuilder(RingTokens(SecureTokenSource()))
    private val observed = StationObservations(batteryPercent = 80, externalPower = true, canRing = true)

    private fun Station.public(
        settings: PublicSettings = PublicSettings(),
        observations: StationObservations = observed,
    ): PublicStationState = builder.build(state, settings, observations, now)

    private fun waitingStation() = Station(BEDROOM).apply { receivePlan() }

    @Test
    fun `the next alarm is hidden until the owner allows it`() {
        val station = waitingStation()

        assertNull(station.public().nextAlarmUtcMs)
        assertEquals(
            utc("2026-12-31T07:00"),
            station.public(PublicSettings(showNextAlarm = true)).nextAlarmUtcMs,
        )
    }

    @Test
    fun `no private value reaches the dto in any mode`() {
        val ringing = ringingStation()
        val snoozed = ringingStation().apply { snooze(BEDROOM) }
        val secrets = listOf(LABEL, ALARM.value, "2026-12-31", "morning", "10123")

        listOf(waitingStation(), ringing, snoozed).map { it.public().toString() }.forEach { text ->
            secrets.forEach { assertFalse(it in text, "$it in $text") }
        }
    }

    @Test
    fun `ringing exposes an opaque token that is stable within the round`() {
        val station = ringingStation()
        val first = station.public()

        assertEquals(PublicMode.RINGING, first.mode)
        assertEquals(first.ringing?.token, station.public().ringing?.token)
        val restarted = PublicStateBuilder(RingTokens(SecureTokenSource()))
        val other = restarted.build(station.state, PublicSettings(), observed, station.now)
        assertNotEquals(first.ringing?.token, other.ringing?.token)
        assertEquals(600, first.ringing?.snoozeSec)
    }

    @Test
    fun `allowed actions follow the policy and the snooze limit`() {
        val station = ringingStation()
        fun actions(policy: AlarmActionPolicy) = station.public(PublicSettings(policy)).ringing?.allowedActions

        assertEquals(setOf(PublicAction.STOP, PublicAction.SNOOZE), actions(AlarmActionPolicy.NORMAL))
        assertEquals(setOf(PublicAction.SNOOZE), actions(AlarmActionPolicy.PROTECTED))
        assertEquals(emptySet<PublicAction>(), actions(AlarmActionPolicy.STRICT))

        repeat(3) {
            station.snooze(BEDROOM)
            station.advanceTo(station.now + 600_000)
        }
        assertEquals(setOf(PublicAction.STOP), actions(AlarmActionPolicy.NORMAL))
    }

    @Test
    fun `a snooze pressed here is shown`() {
        val station = ringingStation().apply { snooze(BEDROOM) }

        val public = station.public()

        assertEquals(PublicMode.SNOOZED, public.mode)
        assertEquals(utc("2026-12-31T07:10"), public.snoozedUntilUtcMs)
    }

    @Test
    fun `a backup moved by another device does not reveal its time`() {
        val office = Station(OFFICE).apply {
            receivePlan()
            advanceTo(utc("2026-12-31T07:01"))
            snooze(BEDROOM)
        }
        assertEquals(Phase.SNOOZED, office.state.occurrences.getValue(TODAY).phase)

        assertEquals(PublicMode.AMBIENT, office.public().mode)
        val allowed = office.public(PublicSettings(showNextAlarm = true))
        assertEquals(utc("2026-12-31T07:16"), allowed.snoozedUntilUtcMs)
    }

    @Test
    fun `readiness is ready only with confirmed facts`() {
        val station = waitingStation()

        assertEquals(PublicReadiness.READY, station.public().readiness)
        assertEquals(PublicReadiness.UNKNOWN, station.public(observations = observed.copy(canRing = null)).readiness)
        assertEquals(PublicReadiness.NOT_READY, station.public(observations = observed.copy(canRing = false)).readiness)
        assertEquals(PublicReadiness.NOTHING_PLANNED, Station(BEDROOM).public().readiness)
        val unknown = Station(BEDROOM).public(observations = observed.copy(canRing = null))
        assertEquals(PublicReadiness.UNKNOWN, unknown.readiness)

        val occurrence = station.state.occurrences.getValue(TODAY)
        fun with(phase: Phase, armState: ArmState): PublicReadiness {
            val plan = occurrence.targets.getValue(BEDROOM).copy(armState = armState)
            val changed = occurrence.copy(phase = phase, targets = occurrence.targets + (BEDROOM to plan))
            val state = station.state.copy(occurrences = station.state.occurrences + (TODAY to changed))
            return builder.build(state, PublicSettings(), observed, station.now).readiness
        }
        assertEquals(PublicReadiness.NOT_READY, with(Phase.DEGRADED, ArmState.FAILED))
        assertEquals(PublicReadiness.UNKNOWN, with(Phase.PENDING_ARM, ArmState.PENDING))
    }

    @Test
    fun `a broken battery value is unknown`() {
        val public = waitingStation().public(observations = observed.copy(batteryPercent = 255))

        assertNull(public.batteryPercent)
    }

    private fun Station.snooze(sender: DeviceId) {
        val occurrence = state.occurrences.getValue(TODAY)
        val round = occurrence.round + 1
        val reply = if (sender == id) {
            val origin = Origin.Local(Authority.PUBLIC, messageId())
            apply(Input.LocalSnooze(origin, TODAY)).reply
        } else {
            apply(Input.RemoteSnooze(remote(sender, "snooze-$round"), TODAY, 42, round, now + 600_000)).reply
        }
        assertEquals(ResultCode.APPLIED, reply.code)
    }
}
