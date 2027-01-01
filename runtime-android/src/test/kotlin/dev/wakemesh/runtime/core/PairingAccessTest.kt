package dev.wakemesh.runtime.core

import com.google.protobuf.ByteString
import dev.wakemesh.channel.pairing.KeyFingerprint
import dev.wakemesh.channel.pairing.PairingCheck
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.runtime.core.ipc.memberRights
import dev.wakemesh.runtime.core.ipc.stationRole
import dev.wakemesh.runtime.core.ipc.toParcel
import dev.wakemesh.runtime.pairing.PairingProblem
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.pairing.isPairingCode
import dev.wakemesh.runtime.pairing.localAddressOf
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.security.SessionManager
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class PairingAccessTest {
    @TempDir
    lateinit var directory: File

    private val invite = PairingCommand.Invite(withCode = true)

    private fun onDevice(test: suspend TestScope.(CoreDevice) -> Unit) =
        runTest { test(CoreDevice(this, directory).also { it.core.refresh() }) }

    private fun PrivateUi.invitation() = assertInstanceOf(PairingState.Inviting::class.java, pairing.last())

    /** The listener closes its port on another thread. */
    private fun isOpen(invitation: PairingState.Inviting): Boolean {
        repeat(100) {
            try {
                Socket().use { it.connect(InetSocketAddress(invitation.host, invitation.port), 200) }
            } catch (_: IOException) {
                return false
            }
            Thread.sleep(20)
        }
        return true
    }

    /** The person goes on using the screen. */
    private fun TestScope.useFor(ui: PrivateUi, durationMs: Long) {
        var leftMs = durationMs
        while (leftMs > 0) {
            val stepMs = minOf(leftMs, SessionManager.IDLE_TIMEOUT_MS / 2)
            advanceTimeBy(stepMs)
            ui.client.touch(OWN_UID, ui.sessionId)
            leftMs -= stepMs
        }
    }

    @Test
    fun `an ordinary session cannot pair`() = onDevice {
        val ui = PrivateUi(it)
        assertFalse(ui.pair(invite))
        assertTrue(ui.pairing.isEmpty())
        assertThrows<ForeignCallerException> { ui.client.pair(OWN_UID + 1, ui.sessionId, invite) }
    }

    @Test
    fun `only a live session that manages reads the diary`() = onDevice {
        assertNull(PrivateUi(it).readDiary())
        val ui = PrivateUi(it, manages = true)
        assertEquals(it.diary.joinToString("\n"), ui.readDiary()?.decodeToString())
        assertThrows<ForeignCallerException> { ui.client.readDiary(OWN_UID + 1, ui.sessionId) }
        it.isDiaryBroken = true
        assertNull(ui.readDiary(), "the core goes on")
        it.isDiaryBroken = false
        ui.client.hidden(OWN_UID)
        assertNull(ui.readDiary())
    }

    @Test
    fun `the code of a station is recognised, other codes are not`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        assertTrue(ui.pair(invite))
        val code = checkNotNull(ui.invitation().code)
        assertTrue(isPairingCode(code))
        listOf("", "https://example.org", "WM1:", code.dropLast(4), "WM2:" + code.drop(4)).forEach { assertFalse(isPairingCode(it), it) }
        assertTrue(ui.pair(PairingCommand.Cancel))
    }

    @Test
    fun `a pairing keeps its session open but not longer than the confirmation is fresh`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        assertTrue(ui.pair(invite))
        val invitation = ui.invitation()
        advanceTimeBy(SessionManager.IDLE_TIMEOUT_MS * 3)
        assertTrue(ui.ended.isEmpty())

        advanceTimeBy(SessionManager.FRESH_AUTH_MS)
        assertEquals(listOf(EndReason.IDLE), ui.ended)
        assertFalse(isOpen(invitation))
    }

    @Test
    fun `without a pairing the session ends as usual`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        assertTrue(ui.pair(invite))
        assertTrue(ui.pair(PairingCommand.Cancel))
        assertEquals(PairingState.Idle, ui.pairing.last())
        advanceTimeBy(SessionManager.IDLE_TIMEOUT_MS + 1)
        assertEquals(listOf(EndReason.IDLE), ui.ended)
    }

    @Test
    fun `a hidden or dark screen closes the port`() = onDevice {
        listOf<(PrivateUi) -> Unit>({ ui -> ui.client.hidden(OWN_UID) }, { _ -> it.hub.onScreenOff() }, { ui -> ui.client.close() })
            .forEach { end ->
                val ui = PrivateUi(it, manages = true)
                ui.pair(invite)
                val invitation = ui.invitation()
                val seen = ui.pairing.size
                end(ui)
                assertFalse(isOpen(invitation))
                assertEquals(seen, ui.pairing.size)
                assertFalse(ui.pair(PairingCommand.Confirm))
            }
    }

    @Test
    fun `another session neither sees nor touches the pairing`() = onDevice {
        val first = PrivateUi(it, manages = true)
        val second = PrivateUi(it, manages = true)
        first.pair(invite)
        assertFalse(second.pair(PairingCommand.Cancel))
        assertFalse(second.pair(PairingCommand.Confirm))
        assertTrue(second.pairing.isEmpty())

        val seen = first.pairing.size
        assertTrue(second.pair(invite))
        assertEquals(seen, first.pairing.size)
        second.invitation()
        // The end of the first session has nothing to do with it any more.
        first.client.lock(OWN_UID)
        assertTrue(second.pair(PairingCommand.Cancel))
    }

    @Test
    fun `an old confirmation is enough to cancel`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        assertTrue(ui.pair(invite))
        val invitation = ui.invitation()
        useFor(ui, SessionManager.FRESH_AUTH_MS)
        assertFalse(ui.pair(PairingCommand.Confirm))
        assertTrue(ui.pair(PairingCommand.Cancel))
        assertFalse(isOpen(invitation))
    }

    @Test
    fun `an old confirmation is not enough`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        useFor(ui, SessionManager.FRESH_AUTH_MS)
        assertTrue(ui.ended.isEmpty())
        assertFalse(ui.pair(invite))
    }

    /** Otherwise the session would end in the middle and the other device would only see a lost connection. */
    @Test
    fun `a pairing that would outlive the confirmation does not start`() = onDevice {
        val role = DeviceRole.BEDROOM
        listOf(
            invite to 45_000L,
            PairingCommand.Invite(withCode = false) to 45_000L,
            PairingCommand.JoinByCode("code", role, emptySet()) to 165_000L,
            PairingCommand.JoinByAddress("192.0.2.1", 4_000, role, emptySet()) to 165_000L,
        ).forEach { (command, limitMs) ->
            listOf(limitMs, 299_000L).forEach { ageMs ->
                val ui = PrivateUi(it, manages = true)
                useFor(ui, ageMs)
                assertFalse(ui.pair(command), "$command after $ageMs ms")
                assertTrue(ui.pairing.isEmpty())
                ui.client.close()
            }
        }
    }

    @Test
    fun `a pairing may start until the confirmation is too old for all of it`() = onDevice {
        val ui = PrivateUi(it, manages = true)
        useFor(ui, 44_000)
        assertTrue(ui.pair(invite))
        ui.invitation()
        advanceTimeBy(SessionManager.IDLE_TIMEOUT_MS * 3)
        assertTrue(ui.ended.isEmpty())
        assertTrue(ui.pair(PairingCommand.Cancel))

        val phone = PrivateUi(it, manages = true)
        useFor(phone, 164_000)
        assertTrue(phone.pair(PairingCommand.JoinByCode("not a code", DeviceRole.BEDROOM, emptySet())))
    }

    @Test
    fun `every state crosses the process with what the screen needs`() {
        val station = KeyFingerprint.of(ByteString.copyFromUtf8("station"))
        val phone = KeyFingerprint.of(ByteString.copyFromUtf8("phone"))
        val inviting = PairingState.Inviting("code", "192.0.2.1", 4_000, station, 77).toParcel()
        assertEquals(listOf("INVITING", "code", "192.0.2.1", 4_000, 77L), inviting.run { listOf(stage, code, host, port, deadlineMs) })
        assertArrayEquals(station.groups.toTypedArray(), inviting.stationKey)

        val comparing = PairingState.Comparing(
            PairingCheck.Fingerprints(station, phone), DeviceRole.OFFICE, setOf(MemberRight.CONTROL_ACTIVE), "Tab", replacesMember = true, leavesGroup = true,
        )
        val long = comparing.toParcel()
        assertArrayEquals(phone.groups.toTypedArray(), long.phoneKey)
        assertArrayEquals(station.groups.toTypedArray(), long.stationKey)
        assertArrayEquals(arrayOf("CONTROL_ACTIVE"), long.rights)
        assertEquals(listOf("COMPARING", null, "OFFICE", "Tab", true, true, false), long.run { listOf(stage, digits, role, model, replacesMember, leavesGroup, isConfirmed) })
        val short = comparing.copy(check = PairingCheck.ShortCode("01234567"), isConfirmed = true).toParcel()
        assertEquals(listOf("01234567", true, 0), listOf(short.digits, short.isConfirmed, short.phoneKey.size))

        assertEquals("NO_NETWORK", PairingState.Failed(PairingProblem.NO_NETWORK).toParcel().problem)
        assertEquals(listOf("IDLE", "PREPARING", "DONE"), listOf(PairingState.Idle, PairingState.Preparing, PairingState.Done).map { it.toParcel().stage })
    }

    @Test
    fun `unknown roles and rights are refused`() {
        assertEquals(DeviceRole.BEDROOM, stationRole("BEDROOM"))
        listOf("PHONE", "KITCHEN", null).forEach { assertNull(stationRole(it)) }
        assertEquals(emptySet<MemberRight>(), memberRights(emptyArray()))
        assertNull(memberRights(arrayOf("CONTROL_ACTIVE", "EVERYTHING")))
        assertNull(memberRights(null))
    }

    @Test
    fun `the address for the other device is one it can reach`() {
        fun pick(vararg names: String) = localAddressOf(names.map(InetAddress::getByName))?.hostAddress
        assertEquals("192.0.2.7", pick("fe80::1", "2001:db8::1", "169.254.1.1", "192.0.2.7"))
        assertEquals("2001:db8:0:0:0:0:0:1", pick("127.0.0.1", "fe80::1", "2001:db8::1"))
        assertNull(pick("127.0.0.1", "fe80::1", "169.254.1.1"))
        assertNull(pick())
    }
}
