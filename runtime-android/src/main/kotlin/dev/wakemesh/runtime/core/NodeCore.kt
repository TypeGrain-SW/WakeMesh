package dev.wakemesh.runtime.core

import dev.wakemesh.domain.engine.Limits
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.runtime.receiver.CoreEntryPoint
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.EffectExecutor
import dev.wakemesh.runtime.scheduling.EffectHost
import dev.wakemesh.runtime.security.Admission
import dev.wakemesh.runtime.security.Caller
import dev.wakemesh.runtime.security.LocalCommand
import dev.wakemesh.runtime.security.LocalCommandGate
import dev.wakemesh.runtime.security.Operation
import dev.wakemesh.runtime.security.PublicStateBuilder
import dev.wakemesh.runtime.security.RingTokens
import dev.wakemesh.runtime.security.SessionManager
import dev.wakemesh.runtime.security.StationObservations
import dev.wakemesh.runtime.security.TokenSource
import dev.wakemesh.runtime.security.toPublicResult
import dev.wakemesh.runtime.storage.FileContent
import dev.wakemesh.runtime.storage.LoadResult
import dev.wakemesh.runtime.storage.LockedProjection
import dev.wakemesh.runtime.storage.PlanProjection
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState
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

    /** Opened once: a repeated attempt after a failure must not open a second database. */
    private val main by lazy { parts.openMain() }

    /** Touched only by the queue. */
    private var node: NodeRuntime? = null

    /** Null until the storage has been opened. */
    val publicState: StateFlow<PublicSnapshot?> = mutablePublic.asStateFlow()
    internal val view: StateFlow<CoreView?> = mutableView.asStateFlow()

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

    override suspend fun submit(input: Input, source: WakeSource) = guarded("input") {
        serial {
            val runtime = runtime(source)
            if (input is Input.TimerFired) runtime.adoptTimer(input.key, parts.directBoot, parts.now().utcMs)
            reduce(runtime, input, source)
            if (input == PERIODIC) workOutbox(runtime)
        }
    }

    /** Opening the main storage merges the locked period and reconciles, see [runtime]. */
    override suspend fun onUserUnlocked() = guarded("unlock") { serial { runtime(WakeSource.SYSTEM) } }

    /**
     * Repeats refused timers and forgets old outcomes. The clock may still be wrong right after a boot,
     * and forgotten outcomes would ring again, so nothing is forgotten then.
     */
    suspend fun reconcilePeriodically() {
        val isEarly = parts.now().monotonicMs < SETTLED_CLOCK_MS
        submit(if (isEarly) Input.Reconcile(ReconcileReason.TIME_SET) else PERIODIC, WakeSource.SYSTEM)
    }

    /** Power, permissions or the visible screen have changed. A returned permission re-arms the plans. */
    suspend fun refresh() = guarded("refresh") { serial { refresh(runtime(WakeSource.SYSTEM)) } }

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
            else -> when (val prepared = AlarmEdits.prepare(edit, state, parts.zone(), parts.newId)) {
                is PreparedEdit.Refused -> prepared.result
                is PreparedEdit.Ready -> apply(runtime, admit(caller, sessionId, prepared.command, state), prepared.command)
            }
        }
    }

    private fun admit(caller: Caller, sessionId: String, command: LocalCommand, state: State): Admission =
        gate.admit(caller, sessionId, command, state, parts.settings.actionPolicy, messageId())

    private suspend fun apply(runtime: NodeRuntime, admission: Admission, command: LocalCommand): EditResult {
        if (admission !is Admission.Submit) return EditResult.SESSION_ENDED
        return try {
            val reply = reduce(runtime, admission.input, WakeSource.SYSTEM, mustPersist = true)
            AlarmEdits.result(command, reply, parts.now().utcMs)
        } catch (_: StorageException) {
            publish(runtime)
            EditResult.FAILED
        }
    }

    private suspend fun <T> serial(block: suspend () -> T): T {
        val answer = CompletableDeferred<T>()
        queue.send {
            // One failed step must not end the queue. The caller gets the failure.
            runCatching { block() }.fold(answer::complete, answer::completeExceptionally)
        }
        return answer.await()
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) = try {
        block()
    } catch (e: StorageException) {
        parts.log("Storage failure on $what: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
    }

    /** Opened node of the current storage mode. A new one is reconciled before its first input. */
    private suspend fun runtime(source: WakeSource): NodeRuntime {
        val current = node
        if (current != null && !(current.mode == StorageMode.LOCKED && parts.isUnlocked())) return current
        val opened = open()
        node = opened
        reduce(opened, Input.Reconcile(ReconcileReason.PROCESS_RESTART), source)
        return opened
    }

    private suspend fun open(): NodeRuntime {
        if (!parts.isUnlocked()) return openProjection(StorageMode.LOCKED)
        val stored = when (val result = main.store.load()) {
            is LoadResult.Loaded -> return full(main, result.stored)
            // A plan copy without a database means that the database is lost, not that the node is new.
            LoadResult.Empty -> if (parts.directBoot.readPlan() == FileContent.Missing) main.store.create(newNode()) else null
            is LoadResult.Unreadable -> null
        }
        if (stored != null) return full(main, stored)
        parts.log("The main storage is unreadable; working from the Direct Boot plan")
        return openProjection(StorageMode.DAMAGED)
    }

    private suspend fun full(main: MainStorage, stored: StoredState): NodeRuntime {
        val (state, damaged) = try {
            parts.directBoot.absorb(main.store, stored, parts.now().utcMs) to false
        } catch (_: StorageException) {
            // The journal stays for the next start. A part of the merge may already be committed.
            ((main.store.load() as? LoadResult.Loaded)?.stored ?: stored) to true
        }
        val executor = executor(main.store, parts.directBoot, main)
        return NodeRuntime(StorageMode.FULL, main.store, executor, main.outbox, state, hasPlan = true, damaged = damaged)
    }

    private suspend fun openProjection(mode: StorageMode): NodeRuntime {
        val store = parts.directBoot.lockedStore()
        val result = store.load()
        val loaded = result as? LoadResult.Loaded
        val stored = loaded?.stored ?: StoredState(emptyNode(UNKNOWN_DEVICE), 0)
        val damaged = result is LoadResult.Unreadable || loaded?.damage != null
        return NodeRuntime(mode, store, executor(store, LockedProjection, null), null, stored, loaded != null, damaged)
    }

    private fun executor(store: StateStore, projection: PlanProjection, main: MainStorage?) = EffectExecutor(
        store = store,
        projection = projection,
        scheduler = parts.scheduler,
        audio = parts.audio,
        notices = parts.notices,
        outbox = main?.outbox,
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
        val transition = engine.reduce(runtime.stored.state, input, parts.now())
        runtime.commit(transition.state, mustPersist)
        // The ring notification reads the published token, so it must be there before the sound starts.
        publish(runtime)
        runtime.projectionSaved = runtime.executor.run(transition.effects, source, Host(runtime))
        if (transition.effects.any { it is Effect.Broadcast }) workOutbox(runtime)
        publish(runtime)
        return transition.reply
    }

    private suspend fun workOutbox(runtime: NodeRuntime) {
        val outbox = runtime.outbox ?: return
        guarded("outbox") { parts.outboxWorker.onWork(outbox, runtime.stored.state, parts.now().utcMs) }
    }

    private inner class Host(private val runtime: NodeRuntime) : EffectHost {
        override val current get() = runtime.stored

        override suspend fun complete(result: Input.EffectCompleted): List<Effect> {
            val transition = engine.reduce(current.state, result, parts.now())
            runtime.commit(transition.state, mustPersist = false)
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
            canRing = if (runtime.isUnknown) null else runtime.storageOk && facts.exactAlarms,
        )
        mutablePublic.value = PublicSnapshot(
            station = publicStates.build(state, parts.settings, observations, now),
            otherStationMayRing = state.occurrences.values.any {
                it.delivery?.unconfirmed.orEmpty().isNotEmpty() && now <= it.baseUtcMs + Limits.WINDOW_MS
            },
        )
        mutableView.value = CoreView(state, facts, runtime.storageOk)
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
