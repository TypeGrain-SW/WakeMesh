package dev.wakemesh.runtime.security

import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LocalCommandGateTest {
    private val clock = FakeClock()
    private val sessions = SessionManager(OWN_UID, clock, SequentialTokens())
    private val ringTokens = RingTokens(SequentialTokens())
    private val gate = LocalCommandGate(sessions, ringTokens)
    private val ui = sessions.connect(OWN_UID)!!

    private fun login(role: Role): String {
        val request = (sessions.beginAuth(ui, role) as AuthStart.Started).requestId
        return (sessions.finishAuth(ui, request, AuthMethod.DEVICE_CREDENTIAL) as AuthFinish.Granted).session.id
    }

    private fun Station.admit(
        command: LocalCommand,
        session: String? = null,
        policy: AlarmActionPolicy = AlarmActionPolicy.NORMAL,
        caller: Caller = ui,
    ) = gate.admit(caller, session, command, state, policy, messageId())

    private fun Station.token() = ringTokens.tokenFor(currentRinging(state)!!)

    private fun Station.submit(admission: Admission): Reply =
        apply(assertInstanceOf(Admission.Submit::class.java, admission).input).reply

    private fun denied(reason: DenyReason) = Admission.Denied(reason)

    private fun writes() = listOf(
        LocalCommand.StopOccurrence(TODAY),
        LocalCommand.SnoozeOccurrence(TODAY),
        LocalCommand.UpsertAlarm(spec(43)),
        LocalCommand.DeleteAlarm(ALARM, 43),
        LocalCommand.SkipOccurrence(TOMORROW, 43, skip = true),
        LocalCommand.SetManualPresence(1, PresenceReport(PresenceStatus.AWAY_CONFIRMED, 0, Long.MAX_VALUE)),
    )

    @Test
    fun `no write or private operation passes without a session, even while ringing`() {
        for (id in listOf(PHONE, BEDROOM)) {
            val station = ringingStation(id)
            val before = station.state
            val calls = station.reduced
            val commands = writes() + Operation.entries.map(LocalCommand::Perform)

            commands.forEach { assertEquals(denied(DenyReason.AUTH_REQUIRED), station.admit(it), "$id $it") }
            commands.forEach { assertEquals(denied(DenyReason.AUTH_REQUIRED), station.admit(it, "forged"), "$id $it") }

            assertEquals(calls, station.reduced)
            assertEquals(before, station.state)
            assertEquals(AccessState.Public, sessions.state(ui))
        }
    }

    @Test
    fun `a pending confirmation is still public`() {
        val station = ringingStation()
        val request = (sessions.beginAuth(ui, Role.ADMIN) as AuthStart.Started).requestId

        writes().forEach { assertEquals(denied(DenyReason.AUTH_REQUIRED), station.admit(it, request)) }
    }

    @Test
    fun `an expired session and a foreign uid are refused`() {
        val station = ringingStation()
        val session = login(Role.ADMIN)
        val command = LocalCommand.StopOccurrence(TODAY)
        val foreign = ui.copy(uid = OWN_UID + 1)

        assertEquals(denied(DenyReason.AUTH_REQUIRED), station.admit(command, session, caller = foreign))
        clock.now += SessionManager.IDLE_TIMEOUT_MS
        assertEquals(denied(DenyReason.AUTH_REQUIRED), station.admit(command, session))
    }

    @Test
    fun `ringing never raises a role`() {
        val station = ringingStation()
        val session = login(Role.USER)

        assertEquals(denied(DenyReason.ADMIN_REQUIRED), station.admit(LocalCommand.UpsertAlarm(spec(43)), session))
        station.submit(station.admit(LocalCommand.CurrentRing(PublicAction.STOP, station.token())))
        assertEquals(Role.USER, sessions.session(ui, session)?.role)
        assertEquals(
            denied(DenyReason.ADMIN_REQUIRED),
            station.admit(LocalCommand.Perform(Operation.EXIT_KIOSK), session),
        )
    }

    @Test
    fun `user edits the shared schedule only on the owner device`() {
        val edits = writes().drop(2)
        val session = login(Role.USER)

        edits.forEach { assertInstanceOf(Admission.Submit::class.java, ringingStation(PHONE).admit(it, session)) }
        edits.forEach { assertEquals(denied(DenyReason.ADMIN_REQUIRED), ringingStation(BEDROOM).admit(it, session)) }
    }

    @Test
    fun `admin of a station still cannot replace the plan of the owner`() {
        val station = ringingStation(BEDROOM)
        val before = station.state.alarms
        val session = login(Role.ADMIN)

        val reply = station.submit(station.admit(LocalCommand.UpsertAlarm(spec(43)), session))

        assertEquals(Reason.FORBIDDEN, reply.reason)
        assertEquals(before, station.state.alarms)
    }

    @ParameterizedTest
    @EnumSource(Operation::class)
    fun `operations need their role`(operation: Operation) {
        val station = ringingStation()
        val asUser = station.admit(LocalCommand.Perform(operation), login(Role.USER))
        val userAllowed = operation == Operation.VIEW_PRIVATE_STATE || operation == Operation.EDIT_LOCAL_PREFERENCES

        assertEquals(if (userAllowed) Admission.Allowed else denied(DenyReason.ADMIN_REQUIRED), asUser)
        assertEquals(Admission.Allowed, station.admit(LocalCommand.Perform(operation), login(Role.ADMIN)))
    }

    @Test
    fun `membership, protection and service actions need a fresh confirmation`() {
        val station = ringingStation()
        val session = login(Role.ADMIN)
        repeat(15) {
            clock.now += 20_000
            sessions.touch(ui, session)
        }

        val stale = Operation.entries
            .filter { station.admit(LocalCommand.Perform(it), session) == denied(DenyReason.FRESH_AUTH_REQUIRED) }

        assertEquals(
            listOf(Operation.MANAGE_MEMBERS, Operation.CHANGE_PROTECTION, Operation.SERVICE_MENU, Operation.EXIT_KIOSK),
            stale,
        )
    }

    @ParameterizedTest
    @EnumSource(AlarmActionPolicy::class)
    fun `the policy decides which ring actions are public`(policy: AlarmActionPolicy) {
        for (action in PublicAction.entries) {
            val station = ringingStation()
            val command = LocalCommand.CurrentRing(action, station.token())
            val open = when (policy) {
                AlarmActionPolicy.NORMAL -> true
                AlarmActionPolicy.PROTECTED -> action == PublicAction.SNOOZE
                AlarmActionPolicy.STRICT -> false
            }

            val public = station.admit(command, policy = policy)
            if (!open) assertEquals(denied(DenyReason.AUTH_REQUIRED), public)
            val admitted = if (open) public else station.admit(command, login(Role.USER), policy)

            assertEquals(ResultCode.APPLIED, station.submit(admitted).code)
            val expected = if (action == PublicAction.STOP) Phase.DISMISSED else Phase.SNOOZED
            assertEquals(expected, station.state.occurrences.getValue(TODAY).phase)
        }
    }

    @Test
    fun `a ring action always reaches the engine with public authority`() {
        val station = ringingStation()
        val command = LocalCommand.CurrentRing(PublicAction.STOP, station.token())

        val input = (station.admit(command, login(Role.ADMIN)) as Admission.Submit).input

        assertEquals(Authority.PUBLIC, (input as Input.LocalStop).origin.authority)
        assertEquals(TODAY, input.occurrenceId)
    }

    @Test
    fun `stop cannot be aimed at a date`() {
        val station = ringingStation()
        station.token()

        listOf(TODAY.toString(), TOMORROW.toString(), "", "token-999").forEach {
            val command = LocalCommand.CurrentRing(PublicAction.STOP, it)
            assertEquals(denied(DenyReason.STALE_RING), station.admit(command))
        }
        val reply = station.submit(station.admit(LocalCommand.StopOccurrence(TOMORROW), login(Role.ADMIN)))
        assertEquals(ResultCode.REJECTED, reply.code)
        assertTrue(station.state.occurrences.getValue(TOMORROW).isWaiting)
    }

    @Test
    fun `a ring token does not survive stop`() {
        val station = ringingStation()
        val command = LocalCommand.CurrentRing(PublicAction.STOP, station.token())
        station.submit(station.admit(command))

        assertEquals(denied(DenyReason.STALE_RING), station.admit(command))
        assertNull(currentRinging(station.state))
    }

    @Test
    fun `a ring token does not survive a new round`() {
        val station = ringingStation()
        val first = station.token()
        station.submit(station.admit(LocalCommand.CurrentRing(PublicAction.SNOOZE, first)))
        assertEquals(denied(DenyReason.STALE_RING), station.admit(LocalCommand.CurrentRing(PublicAction.STOP, first)))

        station.advanceTo(utc("2026-12-31T07:10"))

        assertEquals(denied(DenyReason.STALE_RING), station.admit(LocalCommand.CurrentRing(PublicAction.STOP, first)))
        val second = station.token()
        assertEquals(
            ResultCode.APPLIED,
            station.submit(station.admit(LocalCommand.CurrentRing(PublicAction.STOP, second))).code,
        )
    }

    @Test
    fun `a revoked peer changes nothing and cannot replay its old packet`() {
        val station = ringingStation(BEDROOM)
        val origin = station.remote(OFFICE, "stop-1", epoch = 1)
        val stop = Input.RemoteStop(origin, TODAY, planRevision = 42, round = 0)
        station.apply(Input.UpdateHousehold(station.state.household.copy(membershipEpoch = 2, members = setOf(PHONE, BEDROOM))))
        val occurrences = station.state.occurrences

        assertEquals(Reason.FORBIDDEN, station.apply(stop).reply.reason)
        assertEquals(Reason.FORBIDDEN, station.apply(stop.copy(origin = origin.copy(membershipEpoch = 2))).reply.reason)
        val oldEpoch = Input.RemoteStop(station.remote(PHONE, "stop-2", epoch = 1), TODAY, 42, 0)
        assertEquals(Reason.WRONG_EPOCH, station.apply(oldEpoch).reply.reason)
        val stranger = Input.RemoteStop(station.remote(DeviceId("X"), "stop-3", epoch = 2), TODAY, 42, 0)
        assertEquals(Reason.FORBIDDEN, station.apply(stranger).reply.reason)
        assertEquals(occurrences, station.state.occurrences)
    }

    @Test
    fun `public results separate refusal, staleness and partial delivery`() {
        assertEquals(PublicActionResult.STALE, DenyReason.STALE_RING.toPublicResult())
        assertEquals(PublicActionResult.AUTH_REQUIRED, DenyReason.AUTH_REQUIRED.toPublicResult())
        val applied = Reply(ResultCode.APPLIED)
        assertEquals(PublicActionResult.APPLIED, applied.toPublicResult(allConfirmed = true))
        assertEquals(PublicActionResult.APPLIED_PARTIAL_DELIVERY, applied.toPublicResult(allConfirmed = false))
        val repeated = Reply(ResultCode.DUPLICATE, Reason.FORBIDDEN, original = ResultCode.REJECTED)
        assertEquals(PublicActionResult.FAILED, repeated.toPublicResult(allConfirmed = true))
    }
}
