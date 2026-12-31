package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.runtime.audio.AlarmAudio
import dev.wakemesh.runtime.audio.AudioStart
import dev.wakemesh.runtime.audio.SoundRequest
import dev.wakemesh.runtime.receiver.SystemEvents
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.FakeClock
import dev.wakemesh.runtime.storage.LoadResult
import dev.wakemesh.runtime.storage.LockedProjection
import dev.wakemesh.runtime.storage.MemoryStore
import dev.wakemesh.runtime.storage.Outbox
import dev.wakemesh.runtime.storage.OutboxEntry
import dev.wakemesh.runtime.storage.PlanProjection
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState
import dev.wakemesh.runtime.storage.emptyState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.MessageId
import java.io.File
import kotlinx.coroutines.Dispatchers

/** AlarmManager of one device: survives the process, not a reboot. */
class FakeAlarms : AlarmClockPort {
    val timers = LinkedHashMap<String, Long>()
    var allowed = true
    var failure: RuntimeException? = null

    override fun canScheduleExactAlarms() = allowed

    override fun set(uri: String, triggerUtcMs: Long) {
        failure?.let { throw it }
        timers[uri] = triggerUtcMs
    }

    override fun cancel(uri: String) {
        timers.remove(uri)
    }

    fun ringTimers(): Map<TriggerKey, Long> = timers.mapKeys { TriggerUri.parse(it.key)!! }
}

class FakeAudio : AlarmAudio {
    val playing = LinkedHashSet<OccurrenceId>()
    val starts = mutableListOf<OccurrenceId>()
    var fails = false

    override suspend fun start(request: SoundRequest, source: WakeSource): AudioStart = when {
        fails -> AudioStart.FAILED
        request.occurrenceId in playing -> AudioStart.PLAYING
        !source.mayStartService && playing.isEmpty() -> AudioStart.NEEDS_EXACT_ALARM
        else -> {
            playing += request.occurrenceId
            starts += request.occurrenceId
            AudioStart.PLAYING
        }
    }

    override suspend fun stop(occurrenceId: OccurrenceId) {
        playing -= occurrenceId
    }

    override suspend fun holds(occurrenceId: OccurrenceId) = occurrenceId in playing
}

class FakeOutbox : Outbox {
    private val rows = LinkedHashMap<Pair<MessageId, DeviceId>, OutboxEntry>()

    override suspend fun enqueue(effect: Effect.Broadcast, nowUtcMs: Long) = effect.recipients.forEach {
        rows.putIfAbsent(effect.messageId to it, OutboxEntry(effect.messageId, it, effect.message, nowUtcMs))
    }

    override suspend fun entries() = rows.values.toList()

    override suspend fun setDeadline(messageId: MessageId, deadlineUtcMs: Long) = Unit

    override suspend fun countAttempt(messageId: MessageId, recipient: DeviceId, atUtcMs: Long) = Unit

    override suspend fun recordAck(messageId: MessageId, recipient: DeviceId, code: ResultCode) = Unit

    override suspend fun remove(messageId: MessageId, recipient: DeviceId) {
        rows.remove(messageId to recipient)
    }
}

class ProcessKilled : Exception()

/** Smallest possible core handler over the real stores, merge and executor. A07 does the same on Android. */
class TestCore(directory: File, val clock: FakeClock) {
    val main = MemoryStore()
    val directBoot = DirectBootStorage(directory, Dispatchers.Unconfined)
    val alarms = FakeAlarms()
    var audio = FakeAudio()
    val outbox = FakeOutbox()
    val notices = LinkedHashMap<String, Notice>()
    var failProjection = false

    /** Kills the process before the effect with this index of the next run. */
    var killBeforeEffect: Int? = null
    var locked = false
        private set
    private var stored: StoredState? = null

    val state get() = checkNotNull(stored).state

    fun phase(id: OccurrenceId): Phase = state.occurrences.getValue(id).phase

    suspend fun setUp() {
        stored = main.create(emptyState())
    }

    suspend fun submit(input: Input, source: WakeSource = WakeSource.SYSTEM): ResultCode {
        val store: StateStore = if (locked) directBoot.lockedStore() else main
        val base = stored ?: load(store, input).also { stored = it }
        val transition = WakeEngine().reduce(base.state, input, clock.now())
        stored = store.commit(base, transition.state)
        execute(transition.effects, store, source)
        return transition.reply.code
    }

    /** Fires every due timer the way the receiver does. */
    suspend fun fireDue() {
        while (true) {
            val uri = alarms.timers.entries.firstOrNull { it.value <= clock.utcMs }?.key ?: return
            alarms.timers.remove(uri)
            val event = checkNotNull(SystemEvents.ofTrigger(uri))
            submit(event.input, event.source)
        }
    }

    fun killProcess() {
        stored = null
        audio = FakeAudio()
    }

    suspend fun reboot() {
        killProcess()
        alarms.timers.clear()
        clock.reboot()
        locked = true
        submit(Input.Reconcile(ReconcileReason.BOOT), WakeSource.BOOT)
    }

    suspend fun unlock() {
        locked = false
        stored = null
        submit(Input.Reconcile(ReconcileReason.BOOT), WakeSource.BOOT)
    }

    private suspend fun load(store: StateStore, input: Input): StoredState = when (val result = store.load()) {
        is LoadResult.Loaded -> if (locked) result.stored else absorb(result.stored)
        LoadResult.Empty -> error("not set up")
        is LoadResult.Unreadable -> directBoot.emergencyState((input as Input.TimerFired).key, clock.utcMs)
    }

    private suspend fun absorb(base: StoredState): StoredState {
        val merged = directBoot.merge(base.state, clock.utcMs)
        val saved = if (merged == base.state) base else main.commit(base, merged)
        directBoot.forgetJournal(saved, clock.utcMs)
        return saved
    }

    private suspend fun execute(effects: List<Effect>, store: StateStore, source: WakeSource) {
        val executor = EffectExecutor(
            store = store,
            projection = if (locked) LockedProjection else FailingProjection(),
            scheduler = AlarmClockScheduler(alarms),
            audio = audio,
            notices = { notices[it.id.value] = it.notice },
            watchdog = RingWatchdog(AlarmClockScheduler(alarms), audio) { clock.utcMs },
            outbox = if (locked) null else outbox,
            utcNow = { clock.utcMs },
        )
        val limit = killBeforeEffect
        killBeforeEffect = null
        val run = if (limit == null) effects else effects.take(limit)
        executor.run(run, source, Host(store))
        if (limit != null) {
            killProcess()
            throw ProcessKilled()
        }
    }

    private inner class Host(private val store: StateStore) : EffectHost {
        override val current get() = checkNotNull(stored)

        override suspend fun complete(result: Input.EffectCompleted): List<Effect> {
            val transition = WakeEngine().reduce(current.state, result, clock.now())
            stored = store.commit(current, transition.state)
            return transition.effects
        }
    }

    private inner class FailingProjection : PlanProjection {
        override suspend fun update(stored: StoredState, nowUtcMs: Long) {
            if (failProjection) throw StorageException("no space")
            directBoot.update(stored, nowUtcMs)
        }
    }
}
