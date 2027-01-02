package dev.wakemesh.runtime.core

import dev.wakemesh.channel.pairing.CompositionException
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.diary.DiaryEvents
import dev.wakemesh.runtime.receiver.CoreEntryPoint
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.EffectExecutor
import dev.wakemesh.runtime.scheduling.EffectHost
import dev.wakemesh.runtime.scheduling.MessageSink
import dev.wakemesh.runtime.scheduling.RingWatchdog
import dev.wakemesh.runtime.scheduling.SnapshotRequester
import dev.wakemesh.runtime.security.Admission
import dev.wakemesh.runtime.security.Caller
import dev.wakemesh.runtime.security.DenyReason
import dev.wakemesh.runtime.security.LocalCommand
import dev.wakemesh.runtime.security.LocalCommandGate
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.security.Operation
import dev.wakemesh.runtime.security.PublicStateBuilder
import dev.wakemesh.runtime.security.RingTokens
import dev.wakemesh.runtime.security.SessionManager
import dev.wakemesh.runtime.security.StationObservations
import dev.wakemesh.runtime.security.TokenSource
import dev.wakemesh.runtime.security.toPublicResult
import dev.wakemesh.runtime.storage.FileContent
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.KeyChange
import dev.wakemesh.runtime.storage.LoadResult
import dev.wakemesh.runtime.storage.LockedProjection
import dev.wakemesh.runtime.storage.PlanProjection
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState
import dev.wakemesh.runtime.storage.toHousehold
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The single handler of the node (RFC section 7). Every input goes through one queue: reduce, commit,
 * run the effects. A caller that stops waiting does not interrupt the step it has started.
 *
 * @param scope lives as long as the core process.
 */
class NodeCore(
    private val parts: CoreParts,
    private val scope: CoroutineScope,
    private val sessions: SessionManager,
    tokens: TokenSource,
) : CoreEntryPoint {
    private val engine = WakeEngine()
    private val ringTokens = RingTokens(tokens)
    private val gate = LocalCommandGate(sessions, ringTokens)
    private val publicStates = PublicStateBuilder(ringTokens)
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val mutablePublic = MutableStateFlow<PublicSnapshot?>(null)
    private val mutableView = MutableStateFlow<CoreView?>(null)
    private val mutableGroup = MutableStateFlow<NodeGroup?>(null)

    /** Opened once: a repeated attempt after a failure must not open a second database. */
    private val main by lazy { parts.openMain() }

    private val watchdog = RingWatchdog(parts.scheduler, parts.audio) { parts.now().utcMs }

    /** Touched only by the queue. */
    private var node: NodeRuntime? = null

    /** Null until the storage has been opened. */
    val publicState: StateFlow<PublicSnapshot?> = mutablePublic.asStateFlow()
    internal val view: StateFlow<CoreView?> = mutableView.asStateFlow()

    /** What the transport has to follow. Null while the main storage is not open: without it no message can be used. */
    val group: StateFlow<NodeGroup?> = mutableGroup.asStateFlow()

    init {
        scope.launch { for (work in queue) work() }
    }

    /**
     * Opens the node when nothing else has done it. The pause lets the event that has started the
     * process come first: an exact alarm may start the sound service, a plain process start may not.
     */
    fun start(): Job = scope.launch {
        delay(START_PAUSE_MS)
        guarded("start") { serial { runtime(WakeSource.SYSTEM) } }
        while (true) {
            delay(PERIOD_MS)
            reconcilePeriodically()
        }
    }

    override suspend fun submit(input: Input, source: WakeSource) = submit(input, source, retries = false)

    private suspend fun submit(input: Input, source: WakeSource, retries: Boolean) = guarded("input") {
        serial {
            val runtime = runtime(source, retries)
            if (input is Input.TimerFired) runtime.adoptTimer(input.key, parts.directBoot, parts.now().utcMs)
            val isCheck = source == WakeSource.EXACT_ALARM && input is Input.Reconcile
            // A CHECK during a sounding ring has nothing to repair. A reconciliation would announce the ring again.
            if (!isCheck || !watchdog.allSound(runtime.stored.state)) reduce(runtime, input, source)
            if (isCheck) watchdog.follow(runtime.stored.state, renews = true)
            if (input == PERIODIC) {
                runtime.delivery?.sweep()
                forgetSpareSignKey(runtime)
                publishPeers(runtime)
                noteHour(runtime)
            }
        }
    }

    /** Without this line nobody could tell a quiet night from a process that was not there. */
    private fun noteHour(runtime: NodeRuntime) {
        val facts = parts.facts()
        val canRing = runtime.canRing(facts)
        val self = runtime.stored.state.self.value
        parts.diary.add(parts.now()) {
            listOf("alive ready=$canRing battery=${facts.batteryPercent} power=${facts.externalPower} self=${DiaryEvents.alias(self)}")
        }
    }

    /** Opening the main storage merges the locked period and reconciles, see [runtime]. */
    override suspend fun onUserUnlocked() = guarded("unlock") { serial { runtime(WakeSource.SYSTEM) } }

    /**
     * Repeats refused timers and forgets old outcomes. The clock may still be wrong right after a boot,
     * and forgotten outcomes would ring again, so nothing is forgotten then. A main storage that could
     * not be read gets one more attempt.
     */
    suspend fun reconcilePeriodically() {
        val isEarly = parts.now().monotonicMs < SETTLED_CLOCK_MS
        submit(if (isEarly) Input.Reconcile(ReconcileReason.TIME_SET) else PERIODIC, WakeSource.SYSTEM, retries = true)
    }

    /** A screen was opened or permissions have changed. Re-arms the plans and tries an unreadable storage again. */
    suspend fun refresh() = guarded("refresh") { serial { refresh(runtime(WakeSource.SYSTEM, retries = true)) } }

    /**
     * For events that the process itself receives at its start. They must not open the node: that is left
     * to the event that has started the process, because only its source may start the sound service.
     */
    suspend fun refreshIfOpen() = guarded("refresh") {
        serial { if (node != null) refresh(runtime(WakeSource.SYSTEM)) }
    }

    private suspend fun refresh(runtime: NodeRuntime) {
        val refused = runtime.stored.state.occurrences.values.any { it.phase == Phase.DEGRADED }
        if (refused && parts.facts().exactAlarms) {
            reduce(runtime, Input.Reconcile(ReconcileReason.PERMISSION_CHANGED), WakeSource.SYSTEM)
        } else {
            publish(runtime)
            keepLink(runtime)
            runtime.delivery?.tellReadiness()
        }
    }

    /** The locked storage knows nothing about the peers, so it changes nothing. A damaged one cannot use a connection. */
    private fun keepLink(runtime: NodeRuntime) {
        if (runtime.mode == StorageMode.LOCKED) return
        val hasPeers = runtime.mode == StorageMode.FULL && runtime.stored.state.household.members.size > 1
        parts.linkKeeper.keep(hasPeers, hasCloud = hasPeers && parts.mailboxes.isAvailable && runtime.cloudRoute().isNotEmpty())
    }

    /** The transport has a new connection to [peer]. What was sent before may be lost. */
    suspend fun onLinkUp(peer: DeviceId) = withPeers("link") { onLinkUp(peer) }

    suspend fun onLinkDown(peer: DeviceId) = withPeers("link") { onLinkDown(peer) }

    /** [frame] came over the connection to [peer]. Without an answer the peer sends it again. */
    suspend fun onFrame(peer: DeviceId, frame: ByteArray) = withPeers("frame") { onFrame(peer, frame) }

    /**
     * [frame] came out of the mailbox of this node.
     *
     * @return false when it was not saved and has to come again
     */
    suspend fun onMail(frame: ByteArray): Boolean = try {
        serial {
            val runtime = runtime(WakeSource.SYSTEM)
            try {
                runtime.delivery?.onMail(frame) != null
            } finally {
                publishPeers(runtime)
            }
        }
    } catch (e: StorageException) {
        parts.log("Storage failure on mail: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
        false
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // The same frame would fail again, and nothing behind it would ever arrive.
        parts.log("Cannot handle mail: ${e.javaClass.simpleName}")
        compareAfterFailure()
        true
    }

    /** What the failed frame has said comes with a comparison. */
    private suspend fun compareAfterFailure() = try {
        onMailboxLoss()
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        parts.log("No comparison after a failure: ${e.javaClass.simpleName}")
    }

    suspend fun onMailboxLoss() = withPeers("mailbox") { onMailboxLoss() }

    private suspend fun withPeers(what: String, step: suspend NodeDelivery.() -> Unit) = guarded(what) {
        serial {
            val runtime = runtime(WakeSource.SYSTEM)
            try {
                runtime.delivery?.step()
            } finally {
                publishPeers(runtime)
            }
        }
    }

    /** The only command of a locked screen and of the ring notification. */
    suspend fun act(caller: Caller, token: String, action: PublicAction): PublicActionResult = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        val state = runtime.stored.state
        val command = LocalCommand.CurrentRing(action, token)
        when (val admission = gate.admit(caller, null, command, state, parts.settings.actionPolicy, messageId())) {
            is Admission.Denied -> admission.reason.toPublicResult()
            Admission.Allowed -> PublicActionResult.FAILED
            is Admission.Submit -> {
                val reply = reduce(runtime, admission.input, WakeSource.SYSTEM)
                reply.toPublicResult(isConfirmedByAll(runtime.stored.state, admission.input))
            }
        }
    }

    /** Admission and engine step are one queue item, so the rights cannot expire in between. */
    suspend fun edit(caller: Caller, sessionId: String, edit: AlarmEdit): EditResult = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        val state = runtime.stored.state
        val access = admit(caller, sessionId, LocalCommand.Perform(Operation.VIEW_PRIVATE_STATE), state)
        when {
            access is Admission.Denied -> EditResult.SESSION_ENDED
            runtime.mode != StorageMode.FULL -> EditResult.FAILED
            else -> when (val prepared = AlarmEdits.prepare(edit, state, parts.zone(), parts.now().utcMs, parts.newId)) {
                is PreparedEdit.Refused -> prepared.result
                is PreparedEdit.Ready -> apply(runtime, admit(caller, sessionId, prepared.command, state), prepared.command)
            }
        }
    }

    /** The person has read that the phone has removed this station. */
    suspend fun dismissRemoval(caller: Caller, sessionId: String): EditResult = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        val state = runtime.stored.state
        when {
            admit(caller, sessionId, LocalCommand.Perform(Operation.VIEW_PRIVATE_STATE), state) != Admission.Allowed ->
                EditResult.SESSION_ENDED
            runtime.mode != StorageMode.FULL -> EditResult.FAILED
            else -> try {
                runtime.commit(state, mustPersist = true, wasRemoved = false)
                EditResult.SAVED
            } catch (e: StorageException) {
                parts.log("The notice about the removal stays: ${e.javaClass.simpleName}")
                EditResult.FAILED
            } finally {
                publish(runtime)
            }
        }
    }

    /** For work of the core outside the engine. */
    suspend fun permits(caller: Caller, sessionId: String, operation: Operation): Boolean = serial {
        val state = runtime(WakeSource.SYSTEM).stored.state
        admit(caller, sessionId, LocalCommand.Perform(operation), state) == Admission.Allowed
    }

    /** @throws StorageException when the main storage is not open */
    suspend fun nodeGroup(): NodeGroup = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        if (runtime.mode != StorageMode.FULL) throw StorageException("The main storage is not open")
        runtime.nodeGroup()
    }

    private fun NodeRuntime.nodeGroup() = stored.run { NodeGroup(state.self.value, state.household.membershipEpoch, group, farewells) }

    /**
     * Puts a composition in force that was checked with [trust]: the state and the signed document are saved
     * in one step. The caller has already asked the owner. Nothing happens when this very composition is in force:
     * during a repeated pairing it may also come over the permanent connection, and first.
     *
     * @throws StorageException when nothing was saved
     * @throws IllegalArgumentException when this node is not a member, the composition is not newer or [trust] is wrong
     */
    suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust): Unit = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        if (runtime.mode != StorageMode.FULL) throw StorageException("The main storage is not open")
        val current = runtime.stored.group?.verified()
        if (current?.message?.document != membership.message.document) putInForce(runtime, membership, trust)
    }

    /**
     * Takes a station out of the group of this phone. Its alarms move, see [Input.UpdateHousehold], and the station
     * learns it now or at its next connection. The caller has already asked the owner.
     *
     * @throws StorageException when nothing was saved
     * @throws IllegalArgumentException when this node is not the owner or [deviceId] is not one of its stations
     * @throws GeneralSecurityException when the key store does not sign
     */
    internal suspend fun removeMember(deviceId: String): Unit = serial { removeMember(runtime(WakeSource.SYSTEM), deviceId) }

    suspend fun removeMember(caller: Caller, sessionId: String, deviceId: String): GroupResult =
        manage(caller, sessionId, "removal") { removeMember(it, deviceId) }

    /**
     * Stops waiting for a removed station. If it still works, it goes on ringing by its old plan: this phone no longer
     * tells it anything. The person has confirmed that.
     */
    suspend fun forgetRemoved(caller: Caller, sessionId: String, deviceId: String): GroupResult =
        manage(caller, sessionId, "forgetting") {
            require(deviceId in it.stored.farewells) { "not a removed station" }
            forgetFarewell(it, deviceId)
        }

    /** See the other [replaceSignKey]. */
    suspend fun replaceSignKey(caller: Caller, sessionId: String): GroupResult =
        manage(caller, sessionId, "key replacement") { replaceSignKey(it) }

    /** See the other [useCloud]. */
    suspend fun useCloud(caller: Caller, sessionId: String, isOn: Boolean): GroupResult =
        manage(caller, sessionId, "cloud") { useCloud(it, isOn) }

    /** Admission and [step] are one queue item, as in [edit]. */
    private suspend fun manage(caller: Caller, sessionId: String, what: String, step: suspend (NodeRuntime) -> Unit) = serial {
        val runtime = runtime(WakeSource.SYSTEM)
        val access = admit(caller, sessionId, LocalCommand.Perform(Operation.MANAGE_MEMBERS), runtime.stored.state)
        if (access == Admission.Allowed) tryTo(runtime, what, step) else GroupResult.REFUSED
    }

    private suspend fun tryTo(runtime: NodeRuntime, what: String, step: suspend (NodeRuntime) -> Unit): GroupResult = try {
        step(runtime)
        GroupResult.DONE
    } catch (e: StorageException) {
        publish(runtime)
        notDone(what, e)
    } catch (e: GeneralSecurityException) {
        notDone(what, e)
    } catch (e: CompositionException) {
        notDone(what, e)
    } catch (e: ProviderException) {
        // The key store of Android also throws this unchecked one.
        notDone(what, e)
    } catch (e: IllegalArgumentException) {
        notDone(what, e)
    }

    private fun notDone(what: String, e: Exception): GroupResult {
        parts.log("Failed $what: ${e.javaClass.simpleName}")
        return GroupResult.FAILED
    }

    private suspend fun removeMember(runtime: NodeRuntime, deviceId: String) {
        val current = ownGroup(runtime)
        val next = ownerWith(signingKeys(runtime, current), runtime).remove(current, deviceId)
        putInForce(runtime, next, current.nextTrust)
    }

    /**
     * Replaces the signing key of this phone (ADR-007). The stations learn the new one now or at their next connection,
     * and the old key stays until all of them have confirmed it. The caller has already asked the owner.
     *
     * @throws StorageException when nothing was saved
     * @throws IllegalArgumentException when this node is not the owner or a station has not confirmed the previous
     * replacement
     * @throws GeneralSecurityException when the key store makes no key or does not sign
     */
    internal suspend fun replaceSignKey(): Unit = serial { replaceSignKey(runtime(WakeSource.SYSTEM)) }

    private suspend fun replaceSignKey(runtime: NodeRuntime) {
        val current = ownGroup(runtime)
        // The place of the old key is needed for the next one.
        require(runtime.stored.keyChanges.isEmpty()) { "a station has not confirmed the last key" }
        val keys = signingKeys(runtime, current)
        require(isKnownToRelay(current, keys)) { "the relay has not confirmed the last key" }
        val added = parts.signKeys().addSignKey(keys.signKey)
        val next = ownerWith(keys, runtime).replaceSignKey(current, added.signKey)
        putInForce(runtime, next, current.nextTrust, keyChangesTo(next, current, runtime.stored))
        forgetSpareSignKey(runtime)
    }

    /**
     * Lets the devices of this phone meet at the relay too, or ends that. Everybody learns it with the next composition.
     * The caller has already asked the owner.
     *
     * @throws StorageException when nothing was saved
     * @throws IllegalArgumentException when this node is not the owner, this build knows no relay or nothing would change
     * @throws GeneralSecurityException when the key store does not sign
     */
    internal suspend fun useCloud(isOn: Boolean): Unit = serial { useCloud(runtime(WakeSource.SYSTEM), isOn) }

    private suspend fun useCloud(runtime: NodeRuntime, isOn: Boolean) {
        require(parts.mailboxes.isAvailable || !isOn) { "no relay" }
        val current = ownGroup(runtime)
        require(current.document.cloudRoute.isNotEmpty() != isOn) { "no change" }
        // A new route every time: the relay may have forgotten the last one, and the former members know it.
        val next = ownerWith(signingKeys(runtime, current), runtime).useCloud(current, if (isOn) parts.newId() else null)
        putInForce(runtime, next, current.nextTrust)
    }

    private suspend fun forgetFarewell(runtime: NodeRuntime, deviceId: String) {
        val stored = runtime.stored
        runtime.commit(
            stored.state, mustPersist = true, farewells = stored.farewells - deviceId, keyChanges = stored.keyChanges - deviceId,
        )
        forgetSpareSignKey(runtime)
        publish(runtime)
    }

    /** The relay believes a new key of the owner only when the key that it knows has signed it. */
    private fun isKnownToRelay(composition: VerifiedMembership, keys: NodeKeys): Boolean {
        val route = composition.document.cloudRoute
        return route.isEmpty() || parts.mailboxes.knowsSignKey(route, keys.signKey)
    }

    private fun NodeRuntime.cloudUse(): CloudUse = when {
        // Also in a build without a relay: the stations may use it, and the owner must be able to turn it off.
        cloudRoute().isNotEmpty() -> CloudUse.ON
        parts.mailboxes.isAvailable -> CloudUse.OFF
        else -> CloudUse.UNAVAILABLE
    }

    private fun NodeRuntime.cloudRoute(): String = stored.group?.verified()?.document?.cloudRoute.orEmpty()

    private fun ownGroup(runtime: NodeRuntime): VerifiedMembership {
        if (runtime.mode != StorageMode.FULL) throw StorageException("The main storage is not open")
        val current = requireNotNull(runtime.stored.group?.verified()) { "no group" }
        require(current.document.ownerId == runtime.stored.state.self.value) { "not the owner" }
        return current
    }

    private fun signingKeys(runtime: NodeRuntime, composition: VerifiedMembership): NodeKeys =
        parts.nodeKeys().signingIn(composition, runtime.stored.state.self.value) ?: throw StorageException("The signing key is lost")

    private fun ownerWith(keys: NodeKeys, runtime: NodeRuntime) =
        GroupOwner(NodeIdentity(runtime.stored.state.self.value, keys.tlsPublicKey, keys.signKey, keys.hpke.publicKey), keys.signer)

    /** Everybody who knows the previous key: the stations, and the removed ones that have not confirmed the removal. */
    private fun keyChangesTo(next: VerifiedMembership, current: VerifiedMembership, stored: StoredState): Map<String, KeyChange> {
        val record = GroupRecord.of(next, current.nextTrust)
        val last = checkNotNull(stored.group)
        val stations = current.document.membersList.map { it.deviceId } - stored.state.self.value
        return stations.associateWith { KeyChange(last, record) } + stored.farewells.mapValues { (_, known) -> KeyChange(known, record) }
    }

    /**
     * The previous key goes when nobody needs it, and so does a new one that never came into use. Only while the last
     * write has succeeded: after a failed one it is not certain which composition is on the disk.
     */
    private fun forgetSpareSignKey(runtime: NodeRuntime) {
        val stored = runtime.stored
        if (!runtime.storageOk || runtime.mode != StorageMode.FULL || stored.keyChanges.isNotEmpty()) return
        if (stored.group?.trust?.ownerId != stored.state.self.value) return
        try {
            val composition = stored.group.verified() ?: return
            val keys = signingKeys(runtime, composition)
            if (keys.hasSpareSignKey && isKnownToRelay(composition, keys)) parts.signKeys().keepSignKey(keys.signKey)
        } catch (e: StorageException) {
            spareKeyStays(e)
        } catch (e: GeneralSecurityException) {
            spareKeyStays(e)
        } catch (e: ProviderException) {
            spareKeyStays(e)
        }
    }

    private fun spareKeyStays(e: Exception) = parts.log("An old signing key was not deleted: ${e.javaClass.simpleName}")

    /** The owner has taken this station out: only its own alarms stay (ADR-004). */
    private suspend fun leaveGroup(runtime: NodeRuntime) {
        val before = runtime.stored.state
        val transition = engine.reduce(before, Input.LeaveGroup, parts.now())
        require(transition.reply.code == ResultCode.APPLIED) { "the owner cannot leave" }
        // With the composition goes the trust in the former owner: an old one that comes again finds no group.
        runtime.commit(transition.state, mustPersist = true, group = null, emptyMap(), emptyMap(), wasRemoved = true)
        parts.log("Removed from the group")
        parts.diary.add(parts.now()) { listOf("left-group") + DiaryEvents.between(before, transition.state) }
        carryOut(runtime, transition.effects, WakeSource.SYSTEM)
        runtime.delivery?.onGroupChanged()
        publishPeers(runtime)
    }

    private suspend fun putInForce(
        runtime: NodeRuntime,
        membership: VerifiedMembership,
        trust: MembershipTrust,
        keyChanges: Map<String, KeyChange> = runtime.stored.keyChangesAfter(membership),
    ) {
        val state = runtime.stored.state
        val household = membership.toHousehold()
        require(state.self in household.members) { "this node is not a member" }
        val group = GroupRecord.of(membership, trust)
        require(group.verified() != null) { "the composition was checked with another trust" }
        val transition = engine.reduce(state, Input.UpdateHousehold(household), parts.now())
        require(transition.reply.code == ResultCode.APPLIED) { "the composition is not newer" }
        runtime.commit(transition.state, mustPersist = true, group, runtime.stored.farewellsAfter(membership), keyChanges, wasRemoved = false)
        parts.diary.add(parts.now()) {
            listOf("group epoch=${household.membershipEpoch} members=${household.members.size}") + DiaryEvents.between(state, transition.state)
        }
        carryOut(runtime, transition.effects, WakeSource.SYSTEM)
        runtime.delivery?.onGroupChanged()
        publishPeers(runtime)
    }

    /** Only the owner says farewell. A device that is a member again needs none. */
    private fun StoredState.farewellsAfter(next: VerifiedMembership): Map<String, GroupRecord> {
        val members = next.document.membersList.map { it.deviceId }.toSet()
        val last = group?.takeIf { next.document.ownerId == state.self.value && it.trust.groupId == next.document.groupId }
        val left = last?.verified()?.document?.membersList.orEmpty().map { it.deviceId } - members
        val added = if (last == null) emptyMap() else left.associateWith { last }
        return (farewells + added).filter { (id, record) -> id !in members && record.trust.groupId == next.document.groupId }
    }

    /** A station that was paired again with other keys got the present composition then, and its old keys are gone. */
    private fun StoredState.keyChangesAfter(next: VerifiedMembership): Map<String, KeyChange> = keyChanges.filter { (id, change) ->
        val member = next.keysOf(id)
        change.next.trust.groupId == next.document.groupId && (member == null || member == change.next.verified()?.keysOf(id))
    }

    private fun admit(caller: Caller, sessionId: String, command: LocalCommand, state: State): Admission =
        gate.admit(caller, sessionId, command, state, parts.settings.actionPolicy, messageId())

    private suspend fun apply(runtime: NodeRuntime, admission: Admission, command: LocalCommand): EditResult {
        if (admission == Admission.Denied(DenyReason.ADMIN_REQUIRED)) return EditResult.ADMIN_REQUIRED
        if (admission !is Admission.Submit) return EditResult.SESSION_ENDED
        return try {
            val reply = reduce(runtime, admission.input, WakeSource.SYSTEM, mustPersist = true)
            AlarmEdits.result(command, reply)
        } catch (_: StorageException) {
            publish(runtime)
            EditResult.FAILED
        }
    }

    private suspend fun <T> serial(block: suspend () -> T): T {
        val answer = CompletableDeferred<T>()
        queue.send {
            // One failed step must not end the queue. The caller gets the failure.
            val _ = runCatching { block() }.fold(answer::complete, answer::completeExceptionally)
        }
        return answer.await()
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) = try {
        block()
    } catch (e: StorageException) {
        parts.log("Storage failure on $what: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
    }

    /**
     * Opened node of the current storage mode. A new one is reconciled before its first input.
     *
     * @param retries looks again at a main storage that could not be read before.
     */
    private suspend fun runtime(source: WakeSource, retries: Boolean = false): NodeRuntime {
        val current = node ?: return enter(open(null), source)
        val next = when (current.mode) {
            StorageMode.FULL -> null
            StorageMode.LOCKED -> if (parts.isUnlocked()) open(current) else null
            StorageMode.DAMAGED -> if (retries) openFull(current) else null
        }
        return if (next == null) current else enter(next, source)
    }

    private suspend fun enter(next: NodeRuntime, source: WakeSource): NodeRuntime {
        val wasRinging = node?.ringing().orEmpty()
        node = next
        val mode = next.mode
        val self = next.stored.state.self.value
        parts.diary.add(parts.now()) { listOf("open mode=$mode source=$source self=${DiaryEvents.alias(self)}") }
        if (next.mode != StorageMode.LOCKED) parts.storageNotice.onStorage(isDamaged = next.mode == StorageMode.DAMAGED)
        reduce(next, Input.Reconcile(ReconcileReason.PROCESS_RESTART), source)
        // The main storage may know an outcome that the plan copy did not: nobody else would end that sound.
        (wasRinging - next.ringing()).forEach {
            parts.audio.stop(it)
            val state = next.stored.state
            parts.diary.add(parts.now()) { listOf(DiaryEvents.silent(state, it)) }
        }
        next.delivery?.openMailboxes()
        return next
    }

    private fun NodeRuntime.ringing(): Set<OccurrenceId> =
        stored.state.occurrences.values.filter { it.phase == Phase.RINGING }.map { it.id }.toSet()

    private suspend fun open(previous: NodeRuntime?): NodeRuntime {
        if (!parts.isUnlocked()) return openProjection(StorageMode.LOCKED)
        openFull(previous)?.let { return it }
        parts.log("The main storage is unreadable; working from the Direct Boot plan")
        return previous?.apply { becomeDamaged() } ?: openProjection(StorageMode.DAMAGED)
    }

    /** Null when the main storage is unreadable or lost. */
    private suspend fun openFull(previous: NodeRuntime?): NodeRuntime? {
        val stored = when (val result = main.store.load()) {
            is LoadResult.Loaded -> result.stored
            // A plan copy without a database means that the database is lost, not that the node is new.
            LoadResult.Empty -> if (parts.directBoot.readPlan() == FileContent.Missing) main.store.create(newNode()) else null
            is LoadResult.Unreadable -> null
        } ?: return null
        // Nothing is written here: the reconciliation that follows saves the merge, now or when the disk allows it.
        val merged = parts.directBoot.merge(stored.state, parts.now().utcMs, previous?.unsaved().orEmpty())
        val host = RuntimeHost()
        val delivery = NodeDelivery(
            WaitingMessages(main.outbox, storedMessages(), parts.log), PeerReadiness(main.notReady, storedNotReady(), parts.log), host, parts,
        )
        return NodeRuntime(
            mode = StorageMode.FULL,
            store = main.store,
            executor = executor(main.store, parts.directBoot, delivery),
            delivery = delivery,
            persisted = stored,
            current = merged,
            hasPlan = true,
            damaged = false,
            forgetJournal = { parts.directBoot.forgetJournal(it, parts.now().utcMs) },
        ).also { host.runtime = it }
    }

    /** Without them the peers still compare their states at the next connection, so the alarms go on. */
    private suspend fun storedMessages(): List<QueuedMessage> = try {
        main.outbox.load()
    } catch (_: StorageException) {
        parts.log("The queue of messages is unreadable")
        emptyList()
    }

    /** Null if it is unreadable: the periodic check reads it again. */
    private suspend fun storedNotReady(): Set<String>? = try {
        main.notReady.load()
    } catch (_: StorageException) {
        parts.log("The readiness of the devices is unreadable")
        null
    }

    private suspend fun openProjection(mode: StorageMode): NodeRuntime {
        val store = parts.directBoot.lockedStore()
        val result = store.load()
        val loaded = result as? LoadResult.Loaded
        val stored = loaded?.stored ?: StoredState(emptyNode(UNKNOWN_DEVICE), 0)
        return NodeRuntime(
            mode = mode,
            store = store,
            executor = executor(store, LockedProjection, null),
            delivery = null,
            persisted = stored,
            current = stored.state,
            hasPlan = loaded != null,
            damaged = result is LoadResult.Unreadable || loaded?.damage != null,
        )
    }

    private fun executor(store: StateStore, projection: PlanProjection, delivery: NodeDelivery?) = EffectExecutor(
        store = store,
        projection = projection,
        scheduler = parts.scheduler,
        audio = parts.audio,
        notices = parts.notices,
        watchdog = watchdog,
        messages = delivery?.let { MessageSink(it::enqueue) },
        snapshots = delivery?.let { SnapshotRequester { effect -> it.requestSnapshot(effect.peer) } },
        utcNow = { parts.now().utcMs },
    )

    /** Autonomous household of one node; pairing replaces it later. */
    private fun newNode(): State = emptyNode(DeviceId(parts.newId()))

    private fun emptyNode(id: DeviceId) = State(id, Household(ownerId = id, membershipEpoch = 1, members = setOf(id)))

    private fun messageId() = MessageId(parts.newId())

    /** @throws StorageException only when [mustPersist] is set and nothing was saved. */
    private suspend fun reduce(
        runtime: NodeRuntime,
        input: Input,
        source: WakeSource,
        mustPersist: Boolean = false,
    ): Reply {
        val before = runtime.stored.state
        val now = parts.now()
        val transition = engine.reduce(before, input, now)
        runtime.commit(transition.state, mustPersist)
        parts.diary.add(now) { DiaryEvents.between(before, transition.state, input) }
        carryOut(runtime, transition.effects, source)
        return transition.reply
    }

    /** What follows a commit. */
    private suspend fun carryOut(runtime: NodeRuntime, effects: List<Effect>, source: WakeSource) {
        // The ring notification reads the published token, so it must be there before the sound starts.
        publish(runtime)
        watchdog.follow(runtime.stored.state)
        runtime.projectionSaved = runtime.executor.run(effects, source, Host(runtime))
        publish(runtime)
        keepLink(runtime)
        runtime.delivery?.tellReadiness()
    }

    /** What the delivery of one opened storage may do with the core. */
    private inner class RuntimeHost : DeliveryHost {
        lateinit var runtime: NodeRuntime
        override val state get() = runtime.stored.state
        override val group get() = runtime.stored.group
        override val farewells get() = runtime.stored.farewells
        override val keyChanges get() = runtime.stored.keyChanges
        override val isSaved get() = runtime.isSaved
        override val isReady get() = runtime.canRing(mutableView.value?.facts ?: parts.facts()) &&
            state.occurrences.values.none { it.isWaiting && it.targets[state.self]?.armState == ArmState.FAILED }

        /**
         * A Stop of another device silences this one even when the disk refuses it (R4). But then the other
         * device gets no answer, sends the Stop again, and the next attempt may save it.
         */
        override suspend fun apply(inputs: List<Input>): List<Reply> {
            val now = parts.now()
            val before = state
            var next = before
            val effects = mutableListOf<Effect>()
            val replies = inputs.map { input ->
                val transition = engine.reduce(next, input, now)
                next = transition.state
                effects += transition.effects
                transition.reply
            }
            runtime.commit(next, mustPersist = false)
            val after = next
            parts.diary.add(now) { DiaryEvents.between(before, after) }
            carryOut(runtime, silenceFirst(effects), WakeSource.SYSTEM)
            if (!runtime.isSaved) throw StorageException("Not saved, so not confirmed")
            return replies
        }

        override suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust) = putInForce(runtime, membership, trust)

        override suspend fun leaveGroup() = leaveGroup(runtime)

        override suspend fun forgetFarewell(peer: DeviceId) = forgetFarewell(runtime, peer.value)

        override suspend fun forgetKeyChange(peer: DeviceId) {
            runtime.commit(state, mustPersist = true, keyChanges = keyChanges - peer.value)
            forgetSpareSignKey(runtime)
            publish(runtime)
        }

        /** The timers and messages of other inputs must not delay a Stop. A sound that starts here stops after it. */
        private fun silenceFirst(effects: List<Effect>): List<Effect> {
            val started = effects.filterIsInstance<Effect.StartAudio>().map { it.occurrenceId }.toSet()
            val (silence, others) = effects.partition { it is Effect.StopAudio && it.occurrenceId !in started }
            return silence + others
        }

        override fun later(delayMs: Long, work: suspend () -> Unit) {
            scope.launch {
                delay(delayMs)
                guarded("delivery") {
                    serial {
                        if (node === runtime) {
                            work()
                            publishPeers(runtime)
                        }
                    }
                }
            }
        }
    }

    private inner class Host(private val runtime: NodeRuntime) : EffectHost {
        override val current get() = runtime.stored

        override suspend fun complete(result: Input.EffectCompleted): List<Effect> {
            val before = current.state
            val now = parts.now()
            val transition = engine.reduce(before, result, now)
            runtime.commit(transition.state, mustPersist = false)
            parts.diary.add(now) { DiaryEvents.between(before, transition.state, result) }
            return transition.effects
        }
    }

    private fun publish(runtime: NodeRuntime) {
        val facts = parts.facts()
        val state = runtime.stored.state
        val now = parts.now().utcMs
        val observations = StationObservations(
            batteryPercent = facts.batteryPercent,
            externalPower = facts.externalPower,
            canRing = if (runtime.isUnknown) null else runtime.canRing(facts),
        )
        mutablePublic.value = PublicSnapshot(
            station = publicStates.build(state, parts.settings, observations, now),
            otherStationMayRing = state.occurrences.values.any {
                it.delivery?.unconfirmed.orEmpty().isNotEmpty() && now <= it.baseUtcMs + Limits.WINDOW_MS
            },
        )
        val group = if (runtime.mode == StorageMode.FULL) runtime.nodeGroup() else null
        mutableView.value = CoreView(
            state, facts, runtime.storageOk, group, runtime.peers(), runtime.notReady(), runtime.unclear(), runtime.stored.keyChanges.keys,
            runtime.stored.wasRemoved, runtime.cloudUse(),
        )
        mutableGroup.value = group
    }

    private fun NodeRuntime.canRing(facts: PlatformFacts) = storageOk && facts.exactAlarms && facts.audible

    private fun NodeRuntime.peers(): Map<String, PeerContact> = delivery?.contacts().orEmpty()

    private fun NodeRuntime.notReady(): Set<String> = delivery?.notReady().orEmpty()

    private fun NodeRuntime.unclear(): Set<String> = delivery?.unclear().orEmpty()

    /** An answer or a connection changes only this, so the facts of the platform are not read again. */
    private fun publishPeers(runtime: NodeRuntime) {
        mutableView.value = mutableView.value?.copy(peers = runtime.peers(), notReady = runtime.notReady(), unclear = runtime.unclear())
    }

    private fun isConfirmedByAll(state: State, input: Input): Boolean {
        val id: OccurrenceId? = when (input) {
            is Input.LocalStop -> input.occurrenceId
            is Input.LocalSnooze -> input.occurrenceId
            else -> null
        }
        return state.occurrences[id]?.delivery?.unconfirmed.isNullOrEmpty()
    }

    companion object {
        private val PERIODIC = Input.Reconcile(ReconcileReason.PERIODIC)
        private val UNKNOWN_DEVICE = DeviceId("unknown")
        private const val START_PAUSE_MS = 1_500L

        /** While the process lives. It does not wake the CPU; the system job covers a dead process. */
        const val PERIOD_MS = 60 * 60_000L
        private const val SETTLED_CLOCK_MS = 15 * 60_000L
    }
}
