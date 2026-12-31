package dev.wakemesh.runtime.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SessionManagerTest {
    private val clock = FakeClock()
    private val ended = mutableListOf<SessionEnded>()
    private val sessions = SessionManager(OWN_UID, clock, SequentialTokens(), ended::add)
    private val ui = sessions.connect(OWN_UID)!!

    private fun begin(role: Role = Role.USER, caller: Caller = ui) =
        assertInstanceOf(AuthStart.Started::class.java, sessions.beginAuth(caller, role)).requestId

    private fun login(role: Role = Role.USER, caller: Caller = ui): AccessSession {
        val finish = sessions.finishAuth(caller, begin(role, caller), AuthMethod.DEVICE_CREDENTIAL)
        return assertInstanceOf(AuthFinish.Granted::class.java, finish).session
    }

    private fun refusal(finish: AuthFinish) = assertInstanceOf(AuthFinish.Refused::class.java, finish).reason

    @Test
    fun `a new client is public and a foreign uid is not accepted`() {
        assertEquals(AccessState.Public, sessions.state(ui))
        assertNull(sessions.connect(OWN_UID + 1))
        assertEquals(AuthStart.UnknownClient, sessions.beginAuth(ui.copy(uid = OWN_UID + 1), Role.USER))
    }

    @Test
    fun `waiting for the system dialog gives no access`() {
        val request = begin(Role.ADMIN)

        assertInstanceOf(AccessState.AuthPending::class.java, sessions.state(ui))
        assertNull(sessions.session(ui, request))
    }

    @ParameterizedTest
    @EnumSource(AuthMethod::class)
    fun `only a real identity check opens a session`(method: AuthMethod) {
        val finish = sessions.finishAuth(ui, begin(Role.ADMIN), method)

        if (method == AuthMethod.DEVICE_CREDENTIAL || method == AuthMethod.BIOMETRIC_STRONG) {
            assertInstanceOf(AuthFinish.Granted::class.java, finish)
        } else {
            assertEquals(AuthRefusal.IDENTITY_NOT_PROVEN, refusal(finish))
            assertEquals(AccessState.Public, sessions.state(ui))
        }
    }

    @Test
    fun `a callback after the request deadline is ignored`() {
        val request = begin()
        clock.now += SessionManager.AUTH_TIMEOUT_MS

        assertEquals(AuthRefusal.EXPIRED, refusal(sessions.finishAuth(ui, request, AuthMethod.DEVICE_CREDENTIAL)))
        assertEquals(AccessState.Public, sessions.state(ui))
    }

    @Test
    fun `a late callback of a cancelled request opens nothing`() {
        val request = begin()
        sessions.cancelAuth(ui, request)

        assertEquals(AuthRefusal.STALE_REQUEST, refusal(sessions.finishAuth(ui, request, AuthMethod.BIOMETRIC_STRONG)))
        assertEquals(AccessState.Public, sessions.state(ui))
    }

    @Test
    fun `a request works once`() {
        val request = begin()
        sessions.finishAuth(ui, request, AuthMethod.DEVICE_CREDENTIAL)
        sessions.lock(ui)

        assertEquals(AuthRefusal.STALE_REQUEST, refusal(sessions.finishAuth(ui, request, AuthMethod.DEVICE_CREDENTIAL)))
        assertEquals(AccessState.Public, sessions.state(ui))
    }

    @Test
    fun `an old request neither completes nor cancels a newer one`() {
        val old = begin(Role.ADMIN)
        val current = begin(Role.USER)

        assertEquals(AuthRefusal.STALE_REQUEST, refusal(sessions.finishAuth(ui, old, AuthMethod.DEVICE_CREDENTIAL)))
        sessions.cancelAuth(ui, old)
        val finish = sessions.finishAuth(ui, current, AuthMethod.DEVICE_CREDENTIAL)
        assertEquals(Role.USER, assertInstanceOf(AuthFinish.Granted::class.java, finish).session.role)
    }

    @Test
    fun `another client can use neither the request nor the session`() {
        val other = sessions.connect(OWN_UID)!!
        val request = begin()

        assertEquals(
            AuthRefusal.STALE_REQUEST,
            refusal(sessions.finishAuth(other, request, AuthMethod.DEVICE_CREDENTIAL)),
        )
        val session = login()
        assertNull(sessions.session(other, session.id))
        assertNull(sessions.session(ui.copy(uid = OWN_UID + 1), session.id))
        assertFalse(sessions.touch(other, session.id))
        assertEquals(session, sessions.session(ui, session.id))
    }

    @Test
    fun `a session ends exactly after 30 seconds without input`() {
        val session = login()
        clock.now += SessionManager.IDLE_TIMEOUT_MS - 1
        assertEquals(session, sessions.session(ui, session.id))

        clock.now += 1

        assertNull(sessions.session(ui, session.id))
        assertFalse(sessions.touch(ui, session.id))
        assertEquals(listOf(SessionEnded(ui, EndReason.IDLE)), ended)
    }

    @Test
    fun `input prolongs a session and reading does not`() {
        val session = login()
        clock.now += 20_000
        assertTrue(sessions.touch(ui, session.id))
        clock.now += 20_000
        assertEquals(session.id, sessions.session(ui, session.id)?.id)
        clock.now += 10_000

        assertNull(sessions.session(ui, session.id))
    }

    @Test
    fun `the timer learns the next deadline and closes idle sessions`() {
        assertNull(sessions.expireIdle())
        login()
        assertEquals(clock.now + SessionManager.IDLE_TIMEOUT_MS, sessions.expireIdle())

        clock.now += SessionManager.IDLE_TIMEOUT_MS

        assertNull(sessions.expireIdle())
        assertEquals(EndReason.IDLE, ended.single().reason)
    }

    @Test
    fun `screen off locks every client and drops a pending request`() {
        val other = sessions.connect(OWN_UID)!!
        val session = login()
        val request = begin(caller = other)

        sessions.onScreenOff()

        assertNull(sessions.session(ui, session.id))
        assertEquals(
            AuthRefusal.STALE_REQUEST,
            refusal(sessions.finishAuth(other, request, AuthMethod.DEVICE_CREDENTIAL)),
        )
        assertEquals(listOf(SessionEnded(ui, EndReason.SCREEN_OFF)), ended)
    }

    @Test
    fun `hiding the private ui ends a session but not the system dialog`() {
        val request = begin()
        sessions.onPrivateUiHidden(ui)
        val finish = sessions.finishAuth(ui, request, AuthMethod.DEVICE_CREDENTIAL)
        val session = assertInstanceOf(AuthFinish.Granted::class.java, finish).session

        sessions.onPrivateUiHidden(ui)

        assertNull(sessions.session(ui, session.id))
        assertEquals(EndReason.UI_HIDDEN, ended.single().reason)
    }

    @Test
    fun `explicit lock ends a session`() {
        val session = login()

        sessions.lock(ui)

        assertNull(sessions.session(ui, session.id))
        assertEquals(EndReason.LOCKED, ended.single().reason)
    }

    @Test
    fun `client death ends access for good`() {
        val session = login()

        sessions.disconnect(ui)

        assertNull(sessions.session(ui, session.id))
        assertEquals(AuthStart.UnknownClient, sessions.beginAuth(ui, Role.USER))
        assertEquals(EndReason.CLIENT_GONE, ended.single().reason)
    }

    @Test
    fun `a restarted core knows no session`() {
        val session = login(Role.ADMIN)
        val restarted = SessionManager(OWN_UID, clock, SequentialTokens())

        assertNull(restarted.session(ui, session.id))
        assertEquals(AccessState.Public, restarted.state(ui))
    }

    @Test
    fun `a cancelled elevation leaves no session`() {
        val session = login(Role.USER)
        val request = begin(Role.ADMIN)
        sessions.cancelAuth(ui, request)

        assertNull(sessions.session(ui, session.id))
        assertEquals(AccessState.Public, sessions.state(ui))
        assertEquals(EndReason.REAUTHENTICATION, ended.single().reason)
    }

    @Test
    fun `an old session id does not work after a new login`() {
        val old = login()
        sessions.lock(ui)
        val current = login()

        assertNotEquals(old.id, current.id)
        assertNull(sessions.session(ui, old.id))
    }

    @Test
    fun `activity does not keep the confirmation fresh`() {
        val session = login(Role.ADMIN)
        repeat(15) {
            clock.now += 20_000
            assertTrue(sessions.touch(ui, session.id))
        }

        assertFalse(sessions.isFresh(sessions.session(ui, session.id)!!))
    }

    @Test
    fun `public role cannot be requested`() {
        assertThrows(IllegalArgumentException::class.java) { sessions.beginAuth(ui, Role.PUBLIC) }
    }

    @Test
    fun `secure tokens are long and distinct`() {
        val tokens = SecureTokenSource()
        val sample = List(1_000) { tokens.next() }

        assertEquals(1_000, sample.toSet().size)
        assertTrue(sample.all { it.length == 22 })
    }
}
