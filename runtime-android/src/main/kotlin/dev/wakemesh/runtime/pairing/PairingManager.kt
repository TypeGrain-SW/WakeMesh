package dev.wakemesh.runtime.pairing

import dev.wakemesh.channel.PinnedTls
import dev.wakemesh.channel.pairing.CompositionException
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.InvitationEnd
import dev.wakemesh.channel.pairing.KeyFingerprint
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.channel.pairing.PairingException
import dev.wakemesh.channel.pairing.PairingFailure
import dev.wakemesh.channel.pairing.PairingInvitation
import dev.wakemesh.channel.pairing.PairingListener
import dev.wakemesh.channel.pairing.PairingListenerEvents
import dev.wakemesh.channel.pairing.PairingTicket
import dev.wakemesh.channel.pairing.PhonePairing
import dev.wakemesh.channel.pairing.StationPairing
import dev.wakemesh.channel.pairing.StationSession
import dev.wakemesh.channel.pairing.anyPeerWhilePairing
import dev.wakemesh.channel.pairing.isAddress
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.protocol.MemberRight
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.StorageException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private const val CONNECT_TIMEOUT_MS = 5_000

/**
 * One pairing of this node at a time, on either side. No call blocks. The caller has already checked that
 * a person with the right to change the group stands at this device.
 *
 * @param io for calls that block a thread
 */
class PairingManager(
    private val host: PairingHost,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableState = MutableStateFlow<PairingState>(PairingState.Idle)
    private var attempt: Attempt? = null

    val state: StateFlow<PairingState> = mutableState.asStateFlow()

    /** This device becomes a station of the phone that comes first with the code. */
    fun invite(withCode: Boolean) = begin(StationAttempt(withCode))

    /** This phone adds the station that shows [code]. */
    fun join(code: String, role: DeviceRole, rights: Set<MemberRight>) {
        val ticket = PairingTicket.parse(code)
        val target = ticket?.let { Target(it.host, it.port, it) }
        begin(PhoneAttempt(target, role, rights))
    }

    /** The same without a camera. Then the screens show the whole fingerprints. */
    fun join(address: String, port: Int, role: DeviceRole, rights: Set<MemberRight>) {
        val target = Target(address, port, null).takeIf { isAddress(address) && port in 1..65_535 }
        begin(PhoneAttempt(target, role, rights))
    }

    /** The owner has compared the screens and agrees. Only for [PairingState.Comparing]. */
    @Synchronized
    fun confirm() {
        val comparing = mutableState.value as? PairingState.Comparing ?: return
        if (comparing.isConfirmed) return
        mutableState.value = comparing.copy(isConfirmed = true)
        attempt?.confirm()
    }

    /** The owner has compared the screens and says no. The other device hears it at once. */
    @Synchronized
    fun decline() {
        val comparing = mutableState.value as? PairingState.Comparing ?: return
        val declined = attempt
        attempt = null
        mutableState.value = PairingState.Idle
        // After the confirmation the connection is busy with the exchange, so only hanging up is safe.
        if (comparing.isConfirmed) declined?.stop() else declined?.decline()
    }

    /** Also closes the result of the last attempt. A composition that is already being saved stays in force. */
    @Synchronized
    fun cancel() {
        attempt?.stop()
        attempt = null
        mutableState.value = PairingState.Idle
    }

    @Synchronized
    private fun begin(next: Attempt) {
        attempt?.stop()
        attempt = next
        mutableState.value = PairingState.Preparing
        next.start()
    }

    private class Target(val address: String, val port: Int, val ticket: PairingTicket?)

    private class Problem(val problem: PairingProblem) : Exception(problem.name)

    private abstract inner class Attempt {
        private var job: Job? = null

        fun start() {
            job = work { run() }
        }

        protected abstract suspend fun run()

        abstract fun confirm()

        /** Tells the other device and stops. Must not block. */
        abstract fun decline()

        /** Must not block: a screen calls it. */
        open fun stop() {
            job?.cancel()
        }

        protected fun work(block: suspend () -> Unit): Job = scope.launch(io) {
            try {
                block()
            } catch (e: Problem) {
                finish(PairingState.Failed(e.problem))
            } catch (e: PairingException) {
                finish(PairingState.Failed(e.failure.toProblem()))
            } catch (_: CompositionException) {
                finish(PairingState.Failed(PairingProblem.INCOMPATIBLE))
            } catch (_: IOException) {
                finish(PairingState.Failed(PairingProblem.CONNECTION))
            } catch (_: StorageException) {
                finish(PairingState.Failed(PairingProblem.STORAGE))
            } catch (_: GeneralSecurityException) {
                finish(PairingState.Failed(PairingProblem.STORAGE))
            } catch (_: ProviderException) {
                finish(PairingState.Failed(PairingProblem.STORAGE))
            }
        }

        /** An attempt that was replaced or cancelled changes nothing any more. */
        protected fun show(state: PairingState): Boolean = synchronized(this@PairingManager) {
            val isCurrent = attempt === this
            if (isCurrent) mutableState.value = state
            isCurrent
        }

        /** The first end counts: closing the rest causes more failures. */
        protected fun finish(state: PairingState) {
            synchronized(this@PairingManager) {
                if (show(state)) attempt = null
            }
            stop()
        }

        /** The last moment for [cancel]: a composition that nobody waits for must not be saved. */
        protected fun save(composition: VerifiedMembership) {
            val isWanted = synchronized(this@PairingManager) { attempt === this }
            check(isWanted) { "the pairing was cancelled" }
            runBlocking { host.changeGroup(composition, composition.nextTrust) }
        }

        /** A member goes on with the keys that the others know. */
        protected fun keysOf(node: NodeGroup): NodeKeys {
            val record = node.group ?: return host.keys(mayReplace = true)
            // A station has only one signing key, and a new pairing is the way out when its record is damaged.
            if (record.trust.ownerId != node.deviceId) return host.keys(mayReplace = false)
            val composition = record.verified() ?: throw Problem(PairingProblem.STORAGE)
            return host.keys(mayReplace = false).signingIn(composition, node.deviceId) ?: throw Problem(PairingProblem.STORAGE)
        }

        protected fun NodeKeys.identity(node: NodeGroup) = NodeIdentity(node.deviceId, tlsPublicKey, signKey, hpke.publicKey)
    }

    private inner class StationAttempt(private val withCode: Boolean) : Attempt(), PairingListenerEvents {
        @Volatile
        private var pairing: StationPairing? = null

        @Volatile
        private var listener: PairingListener? = null

        @Volatile
        private var session: StationSession? = null

        @Volatile
        private var isStopped = false

        /** The result then comes from the confirmation and not from the listener. */
        @Volatile
        private var isConfirming = false

        /** Owner of the group that this station would leave. */
        @Volatile
        private var formerOwner: String? = null

        override suspend fun run() {
            val node = host.nodeGroup()
            if (node.group?.trust?.ownerId == node.deviceId) throw Problem(PairingProblem.OWNS_GROUP)
            if (!host.mayUseNetwork) throw Problem(PairingProblem.NO_PERMISSION)
            val address = host.localAddress() ?: throw Problem(PairingProblem.NO_NETWORK)
            val keys = keysOf(node)
            val pairing = StationPairing(keys.identity(node), host.model, withCode, host::monotonicMs)
            this.pairing = pairing
            formerOwner = node.group?.trust?.ownerId
            val deadlineMs = host.monotonicMs() + PairingInvitation.LIFETIME_MS
            val opened = PairingListener(address, keys.tls, pairing, this)
            listener = opened
            if (isStopped) return opened.close()
            val name = checkNotNull(address.hostAddress)
            // A phone cannot be faster: nobody has seen the port yet, and a session would only be shown later.
            val code = if (withCode) pairing.ticket(name, opened.port, host.utcMs()).encode() else null
            synchronized(this@PairingManager) {
                if (session == null) {
                    show(PairingState.Inviting(code, name, opened.port, KeyFingerprint.of(keys.tlsPublicKey), deadlineMs))
                }
            }
        }

        override fun onSession(session: StationSession) = synchronized(this@PairingManager) {
            this.session = session
            val offer = session.offer
            val leaves = formerOwner != null && formerOwner != offer.ownerId
            val _ = show(
                PairingState.Comparing(session.check, offer.role, offer.rights, model = null, replacesMember = false, leavesGroup = leaves),
            )
        }

        override fun onEnd(end: InvitationEnd, failure: PairingFailure?) {
            if (isConfirming) return
            val problem = failure?.toProblem()
                ?: if (end == InvitationEnd.EXPIRED) PairingProblem.EXPIRED else PairingProblem.CONNECTION
            finish(PairingState.Failed(problem))
        }

        override fun confirm() {
            val current = checkNotNull(session)
            isConfirming = true
            val _ = work {
                val _ = current.confirm(::save)
                finish(PairingState.Done)
            }
        }

        override fun decline() {
            val current = checkNotNull(session)
            val _ = scope.launch(io) {
                current.decline()
                stop()
            }
        }

        override fun stop() {
            isStopped = true
            super.stop()
            // At once, so that nothing is saved after the owner has left. The listener may need a moment to close.
            pairing?.cancel()
            listener?.let { scope.launch(io) { it.close() } }
        }
    }

    private inner class PhoneAttempt(
        private val target: Target?,
        private val role: DeviceRole,
        private val rights: Set<MemberRight>,
    ) : Attempt() {
        private val socket = Socket()
        @Volatile
        private var pairing: PhonePairing? = null
        private val isAgreed = CompletableDeferred<Unit>()

        override suspend fun run() {
            if (target == null) throw Problem(PairingProblem.BAD_CODE)
            val node = host.nodeGroup()
            val current = node.ownGroup()
            val keys = keysOf(node)
            val self = keys.identity(node)
            if (!host.mayUseNetwork) throw Problem(PairingProblem.NO_PERMISSION)
            val address = InetAddress.getByName(target.address)
            host.bindToLocalNetwork(socket, address)
            socket.connect(InetSocketAddress(address, target.port), CONNECT_TIMEOUT_MS)
            val connection = PinnedTls(keys.tls, target.ticket?.trust ?: anyPeerWhilePairing).connect(socket)
            PhonePairing.start(connection, self, target.ticket).use { pairing ->
                this.pairing = pairing
                val station = pairing.station.asMember(role, rights)
                val groupId = current?.document?.groupId ?: host.newId()
                pairing.offer(groupId, role, rights)
                val replaces = current?.document?.membersList.orEmpty().any { it.deviceId == station.deviceId }
                show(PairingState.Comparing(pairing.check, role, rights, pairing.model, replaces))
                coroutineScope {
                    // Waits from the beginning, so a station that gives up is noticed at once.
                    val accepted = async { pairing.awaitAccepted() }
                    // The station stops waiting then as well, and an old comparison must not stay on the screen.
                    withTimeoutOrNull(PairingInvitation.LIFETIME_MS) { isAgreed.await() }
                        ?: throw Problem(PairingProblem.EXPIRED)
                    accepted.await()
                }
                val owner = GroupOwner(self, keys.signer)
                val composition = if (current == null) {
                    owner.found(groupId, node.epoch + 1, station)
                } else {
                    owner.add(current, station, mayReplace = replaces)
                }
                pairing.finish(composition) {
                    host.rememberAddress(groupId, station.deviceId, address)
                    save(it)
                }
            }
            finish(PairingState.Done)
        }

        /** Null for a phone that is alone. */
        private fun NodeGroup.ownGroup(): VerifiedMembership? {
            val record = group ?: return null
            if (record.trust.ownerId != deviceId) throw Problem(PairingProblem.NOT_OWNER)
            return record.verified() ?: throw Problem(PairingProblem.STORAGE)
        }

        override fun confirm() {
            isAgreed.complete(Unit)
        }

        override fun decline() {
            val current = checkNotNull(pairing)
            val _ = scope.launch(io) {
                current.decline()
                stop()
            }
        }

        override fun stop() {
            super.stop()
            try {
                // The plain socket: it ends every blocking call and does not wait for the peer.
                socket.close()
            } catch (_: IOException) {
                // Nothing more can be done with it.
            }
        }
    }
}
