package dev.wakemesh.channel.pairing

import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.Hpke
import dev.wakemesh.channel.PinnedConnection
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.PairingClaim
import dev.wakemesh.protocol.v1.PairingMessage
import dev.wakemesh.protocol.v1.PairingMessage.BodyCase
import dev.wakemesh.protocol.v1.PairingOffer
import java.io.Closeable

private const val STEP_TIMEOUT_MS = 10_000L

/** Canonical lowercase UUID, as WM/1 requires. */
private val NODE_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal fun isNodeId(value: String): Boolean = NODE_ID.matches(value)

/**
 * The side of the phone. Every call blocks its thread and is made once, in this order: [offer],
 * [awaitAccepted], [finish]. A [PairingException] ends the pairing and closes the connection.
 */
class PhonePairing private constructor(
    private val link: PairingLink,
    private val self: NodeIdentity,
    val station: NodeIdentity,
    /** Name of the model for the screen, as the station tells it. */
    val model: String,
    /** Show it until the owner agrees. Both screens must show the same. */
    val check: PairingCheck,
) : Closeable {
    private var offered: Member? = null

    /** Tells the station what the owner has chosen. */
    fun offer(groupId: String, role: DeviceRole, rights: Set<MemberRight>) = ending {
        check(offered == null) { "already offered" }
        offered = station.asMember(role, rights)
        val offer = PairingOffer.newBuilder()
            .setGroupId(groupId).setOwnerId(self.deviceId).setSignKey(self.signKey)
            .setRole(role.name).addAllRights(rights.map { it.name }.sorted())
        link.send(PairingMessage.newBuilder().setOffer(offer).build())
    }

    /** Returns when the owner has confirmed on the station. */
    fun awaitAccepted() {
        val _ = ending { link.receive(BodyCase.ACCEPTED, PairingInvitation.LIFETIME_MS) }
    }

    /**
     * Call it after the owner has agreed on the phone as well. [store] saves [composition] before anything is
     * sent: if the answer of the station is lost, it may already use this epoch, so the phone must never use it
     * again for another composition.
     *
     * @throws PairingException the station may or may not have joined. It is safe to pair it again.
     */
    fun finish(composition: VerifiedMembership, store: (VerifiedMembership) -> Unit) {
        val member = composition.document.membersList.firstOrNull { it.deviceId == station.deviceId }
        require(member != null && member == offered) { "not the composition that was offered" }
        val _ = ending {
            storing { store(composition) }
            link.send(PairingMessage.newBuilder().setMembership(composition.message).build())
            link.receive(BodyCase.DONE, STEP_TIMEOUT_MS)
        }
        link.close()
    }

    /** The owner said no on the phone. Blocks like the other calls. */
    fun decline() = link.refuse(PairingFailure.DECLINED)

    override fun close() = link.close()

    private inline fun <T> ending(block: () -> T): T = ending(link, block)

    companion object {
        /**
         * @param ticket null when the owner typed the address by hand
         * @throws PairingException
         */
        fun start(connection: PinnedConnection, self: NodeIdentity, ticket: PairingTicket?): PhonePairing {
            require(self.tlsKey == connection.localKey) { "the connection belongs to another identity" }
            val link = PairingLink(connection)
            return ending(link) {
                // The TLS layer should have refused it already. This is the promise of the QR code.
                if (ticket != null && !ticket.trust.isTrusted(link.peerKey)) throw PairingException(PairingFailure.CONNECTION)
                val claim = PairingClaim.newBuilder().setVersion(PAIRING_VERSION)
                ticket?.let { claim.setNonce(it.nonce) }
                link.send(PairingMessage.newBuilder().setClaim(claim).build())
                val answer = link.receive(BodyCase.STATION, STEP_TIMEOUT_MS).station
                val station = NodeIdentity(answer.deviceId, link.peerKey, answer.signKey, answer.hpkeKey)
                val isValid = isNodeId(station.deviceId) && station.deviceId != self.deviceId &&
                    EcdsaP256Verifier.isP256Key(station.signKey) && Hpke.isUsable(station.hpkeKey)
                if (!isValid) throw PairingException(PairingFailure.INVALID)
                val check = PairingCheck.of(station.tlsKey, self.tlsKey, ticket?.nonce)
                PhonePairing(link, self, station, printable(answer.model), check)
            }
        }

        private fun printable(model: String): String =
            model.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(64).trim()

        private inline fun <T> ending(link: PairingLink, block: () -> T): T = try {
            block()
        } catch (e: PairingException) {
            link.refuse(e.failure)
            throw e
        }
    }
}
