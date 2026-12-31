package dev.wakemesh.runtime.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PairingInvitationTest {
    private val nonce = "secret-nonce"
    private val open = PairingInvitation.open(nonce, nowMs = 1_000)
    private val deadline = 1_000 + PairingInvitation.LIFETIME_MS

    private fun claimed() = open.claim(nonce, "phone", 2_000).also { assertNull(it.refusal) }.invitation

    private fun closed(end: InvitationEnd, peer: String? = null) = InvitationStage.Closed(end, peer)

    @Test
    fun `pairing completes only after both sides confirm`() {
        val here = claimed().confirmHere("phone", 3_000).invitation
        assertEquals(InvitationStage.Claimed("phone", confirmedHere = true), here.stage)

        assertEquals(closed(InvitationEnd.COMPLETED, "phone"), here.confirmByPeer("phone", 4_000).invitation.stage)
        val peerFirst = claimed().confirmByPeer("phone", 3_000).invitation.confirmHere("phone", 4_000)
        assertEquals(closed(InvitationEnd.COMPLETED, "phone"), peerFirst.invitation.stage)
    }

    @Test
    fun `one side confirming twice is not enough`() {
        val twice = claimed().confirmHere("phone", 3_000).invitation.confirmHere("phone", 4_000)

        assertEquals(InvitationStage.Claimed("phone", confirmedHere = true), twice.invitation.stage)
    }

    @Test
    fun `an invitation expires at 120 seconds`() {
        assertNull(open.claim(nonce, "phone", deadline - 1).refusal)

        val late = open.claim(nonce, "phone", deadline)

        assertEquals(InvitationRefusal.CLOSED, late.refusal)
        assertEquals(closed(InvitationEnd.EXPIRED), late.invitation.stage)
    }

    @Test
    fun `an unconfirmed claim expires too`() {
        val claimed = claimed()

        val late = claimed.confirmHere("phone", 2_000 + PairingInvitation.LIFETIME_MS)

        assertEquals(InvitationRefusal.CLOSED, late.refusal)
        assertEquals(closed(InvitationEnd.EXPIRED), late.invitation.stage)
    }

    @Test
    fun `the nonce works once`() {
        val claimed = claimed()

        assertEquals(InvitationRefusal.ALREADY_USED, claimed.claim(nonce, "other", 3_000).refusal)
        assertEquals(InvitationRefusal.ALREADY_USED, claimed.claim(nonce, "phone", 3_000).refusal)
        val done = claimed.confirmHere("phone", 3_000).invitation.confirmByPeer("phone", 3_000).invitation
        assertEquals(InvitationRefusal.CLOSED, done.claim(nonce, "phone", 4_000).refusal)
    }

    @Test
    fun `a wrong nonce does not burn the invitation`() {
        val step = open.claim("guess", "stranger", 2_000)

        assertEquals(InvitationRefusal.WRONG_NONCE, step.refusal)
        assertNull(step.invitation.claim(nonce, "phone", 2_000).refusal)
    }

    @Test
    fun `confirmation is bound to the key that claimed`() {
        assertEquals(InvitationRefusal.WRONG_PEER, claimed().confirmHere("other", 3_000).refusal)
        assertEquals(InvitationRefusal.WRONG_PEER, claimed().confirmByPeer("other", 3_000).refusal)
        assertEquals(InvitationRefusal.NOT_CLAIMED, open.confirmHere("phone", 3_000).refusal)
    }

    @Test
    fun `cancel is final and does not undo a completed pairing`() {
        val cancelled = claimed().cancel(3_000)
        assertEquals(closed(InvitationEnd.CANCELLED), cancelled.stage)
        assertEquals(InvitationRefusal.CLOSED, cancelled.confirmByPeer("phone", 3_000).refusal)

        val done = claimed().confirmHere("phone", 3_000).invitation.confirmByPeer("phone", 3_000).invitation
        assertEquals(done, done.cancel(4_000))
    }

    @Test
    fun `the nonce is not printed and must not be blank`() {
        assertFalse(nonce in open.toString())
        assertThrows(IllegalArgumentException::class.java) { PairingInvitation.open(" ", 0) }
    }
}
