package dev.wakemesh.simulator.node

import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.core.VirtualClock
import dev.wakemesh.simulator.net.Station
import java.time.ZoneId

enum class CrashPoint {
    /** The input is lost with the process. */
    BEFORE_COMMIT,

    /** The transaction is stored, none of its effects has run. */
    AFTER_COMMIT,

    /** The system timer is set, the result is not stored. */
    AFTER_ARM,

    /** The sound has started, the result is not stored. */
    AFTER_SOUND,
}

/** One-shot fault: [skip] matching moments pass before it hits. [reboot] also loses the timers. */
data class CrashPlan(val point: CrashPoint, val reboot: Boolean = false, val skip: Int = 0)

/**
 * One device: disk, clock, system timers, player and a Core process that handles inputs one by one.
 * The process may die at a [CrashPoint]; the disk and, without a reboot, the timers survive.
 */
class SimNode(val station: Station, val world: World, val clock: VirtualClock, state: State) {
    private class ProcessDied : RuntimeException(null, null, false, false)

    val disk = Disk(state)
    val scheduler: VirtualScheduler = VirtualScheduler(world.loop, clock, ::onTimer)
    val player: VirtualPlayer = VirtualPlayer(world.loop, clock, ::onRingLimit)
    val delivery = SimDelivery(this)

    var powered = true
        private set
    var running = false
        private set

    /** Grows with every process start; work scheduled by an older process is void. */
    var incarnation = 0
        private set

    /** True time since when the process has run without a clock change. */
    var stableSince = world.loop.now
        private set
    var crashPlan: CrashPlan? = null

    private val queue = ArrayDeque<Pair<Effect, String>>()
    private var draining = false

    val state: State get() = disk.state

    /** Public buttons of the ringing screen: allowed without authorization. */
    fun pressStop(id: OccurrenceId): Reply = userAction { Input.LocalStop(it, id) }

    fun pressSnooze(id: OccurrenceId, durationSec: Int?): Reply = userAction { Input.LocalSnooze(it, id, durationSec) }

    fun userAction(authority: Authority = Authority.PUBLIC, input: (Origin.Local) -> Input): Reply {
        val messageId = MessageId(world.ids.nextUuid())
        var reply = NOT_RUNNING
        guarded { reply = apply(input(Origin.Local(authority, messageId)), "user", messageId.value) }
        return reply
    }

    /** Runs [work] in the current process, if there is one, and ends it quietly at a crash. */
    fun guarded(work: () -> Unit) {
        if (!running) return
        try {
            work()
        } catch (_: ProcessDied) {
            // The process state is already reset by the crash.
        }
    }

    /** Schedules [work] for this process only. */
    fun later(delayMs: Long, work: () -> Unit) {
        val expected = incarnation
        world.loop.at(clock.whenElapsed(delayMs)) { if (incarnation == expected) guarded(work) }
    }

    fun apply(input: Input, cause: String, corr: String): Reply = applyAll(listOf(input), cause, corr).single()

    /** Reduces [inputs] in order and stores the outcome in one transaction. */
    fun applyAll(inputs: List<Input>, cause: String, corr: String): List<Reply> {
        world.observer.beforeInput(this)
        crashAt(CrashPoint.BEFORE_COMMIT)
        val now = clock.sample()
        var state = disk.state
        val effects = ArrayList<Effect>()
        val replies = inputs.map { input ->
            val transition = world.engine.reduce(state, input, now)
            world.observer.reduced(this, input, state, transition)
            trace("INPUT", cause, corr) { describe(input) + describe(transition.reply) }
            state = transition.state
            effects += transition.effects
            transition.reply
        }
        disk.commit(state, corr)
        world.observer.committed(this)
        if (effects.isNotEmpty()) crashAt(CrashPoint.AFTER_COMMIT)
        effects.forEach { queue += it to corr }
        drain()
        return replies
    }

    private fun drain() {
        if (draining) return
        draining = true
        while (true) {
            val (effect, corr) = queue.removeFirstOrNull() ?: break
            if (!disk.state.isCurrent(effect)) continue
            disk.countAttempt(effect.id)
            val result = execute(effect, corr)
            if (effect is Effect.ArmTimer) crashAt(CrashPoint.AFTER_ARM)
            if (effect is Effect.StartAudio) crashAt(CrashPoint.AFTER_SOUND)
            apply(Input.EffectCompleted(effect.id, effect.version, result), "effect", corr)
        }
        draining = false
    }

    private fun execute(effect: Effect, corr: String): EffectResult {
        when (effect) {
            is Effect.ArmTimer -> {
                val result = scheduler.arm(effect.plan)
                trace("TIMER_ARM", "effect", corr) {
                    describe(effect.plan.key) + listOf("trigger" to effect.plan.triggerUtcMs, "result" to result::class.simpleName)
                }
                return EffectResult.Arm(result)
            }
            is Effect.CancelTimer -> {
                scheduler.cancel(effect.key)
                trace("TIMER_CANCEL", "effect", corr) { describe(effect.key) }
            }
            is Effect.StartAudio -> if (player.start(effect.occurrenceId, effect.maxDurationMs)) {
                trace("SOUND_START", "effect", corr) { listOf("occ" to alias(effect.occurrenceId), "round" to effect.version.round) }
                world.observer.soundStarted(this, effect.occurrenceId, effect.version)
            }
            is Effect.StopAudio -> if (player.stop(effect.occurrenceId)) {
                trace("SOUND_STOP", "effect", corr) { listOf("occ" to alias(effect.occurrenceId)) }
                world.observer.soundStopped(this, effect.occurrenceId)
            }
            is Effect.Broadcast -> delivery.run { enqueue(effect, corr) }
            is Effect.RequestSnapshot -> delivery.run { sync.request(effect.peer, "revision-conflict") }
            is Effect.Notify -> trace("NOTICE", "effect", corr) {
                listOf("notice" to effect.notice, "occ" to effect.occurrenceId?.let(::alias))
            }
        }
        return EffectResult.Done
    }

    private fun onTimer(key: TriggerKey) {
        val corr = "timer:${alias(key.occurrenceId)}#${key.planRevision}.${key.round}"
        trace("TIMER_FIRED", "clock", corr) { emptyList() }
        // The system starts the process for the receiver when it is not running.
        if (powered && !running) startProcess(ReconcileReason.PROCESS_RESTART)
        guarded { apply(Input.TimerFired(key), "timer", corr) }
    }

    private fun onRingLimit(id: OccurrenceId): Unit = guarded {
        val reply = apply(Input.RingTimeout(id), "ring-limit", "ring:${alias(id)}")
        if (reply.reason == Reason.NOT_DUE) player.awaitLimit(id, RECHECK_MS)
    }

    private fun crashAt(point: CrashPoint) {
        val plan = crashPlan?.takeIf { it.point == point } ?: return
        if (plan.skip > 0) {
            crashPlan = plan.copy(skip = plan.skip - 1)
            return
        }
        crashPlan = null
        if (plan.reboot) reboot("crash:$point") else killProcess("crash:$point")
        throw ProcessDied()
    }

    /** The process dies; the system restarts it a little later (START_STICKY) or at the next timer. */
    fun killProcess(cause: String) {
        if (!running) return
        endProcess("PROCESS_KILLED", cause)
        val expected = incarnation
        world.loop.after(RESTART_MS) {
            if (powered && !running && incarnation == expected) startProcess(ReconcileReason.PROCESS_RESTART)
        }
    }

    fun reboot(cause: String) {
        powerOff(cause)
        world.loop.after(BOOT_MS) { powerOn() }
    }

    fun powerOff(cause: String) {
        if (!powered) return
        powered = false
        scheduler.clear()
        endProcess("POWER_OFF", cause)
    }

    fun powerOn() {
        if (powered) return
        powered = true
        clock.reboot()
        startProcess(ReconcileReason.BOOT)
    }

    /** A wall clock change by the user or the network. Monotonic time goes on. */
    fun setClock(utcMs: Long) {
        clock.setUtc(utcMs)
        stableSince = world.loop.now
        trace("CLOCK_SET", "system", "-") { listOf("errorMs" to clock.errorMs) }
        scheduler.onClockChanged()
        guarded { apply(Input.Reconcile(ReconcileReason.TIME_SET), "system", "clock-set") }
        guarded { delivery.run { sync.requestAll("clock-set") } }
    }

    fun setZone(zone: ZoneId) {
        clock.zone = zone
        guarded { apply(Input.Reconcile(ReconcileReason.TIMEZONE_CHANGED), "system", "zone-changed") }
    }

    fun startProcess(reason: ReconcileReason) {
        running = true
        incarnation++
        stableSince = world.loop.now
        trace("PROCESS_START", reason.name, "-") { listOf("boot" to clock.sample().bootId) }
        guarded { apply(Input.Reconcile(reason), "system", "start") }
        world.network.refresh()
        world.useMailboxes(this)
        later(DAY_MS, ::maintain)
    }

    /** Daily check of the plan and comparison with the peers. */
    private fun maintain() {
        later(DAY_MS, ::maintain)
        apply(Input.Reconcile(ReconcileReason.PERIODIC), "system", "daily")
        delivery.run { sync.requestAll("daily") }
    }

    private fun endProcess(event: String, cause: String) {
        running = false
        incarnation++
        queue.clear()
        draining = false
        delivery.reset()
        trace(event, cause, "-") { listOf("pendingEffects" to disk.image.journal.size, "outbox" to disk.image.outbox.size) }
        world.observer.soundCut(this, player.cut())
        world.relay.onProcessEnd(station)
        world.network.refresh()
    }

    fun alias(id: OccurrenceId): String = world.alias(id)

    inline fun trace(event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>) =
        world.trace.event(world.loop.now, station.name, event, cause, corr, data)

    private fun describe(key: TriggerKey): List<Pair<String, Any?>> =
        listOf("occ" to alias(key.occurrenceId), "revision" to key.planRevision, "round" to key.round)

    private fun describe(reply: Reply): List<Pair<String, Any?>> =
        listOf("reply" to reply.code, "reason" to reply.reason, "original" to reply.original)

    private fun describe(input: Input): List<Pair<String, Any?>> = listOf<Pair<String, Any?>>("input" to input::class.simpleName) + when (input) {
        is Input.UpsertAlarm -> listOf("alarm" to world.alias(input.spec.alarmId), "revision" to input.spec.revision, "moved" to input.spec.movedRevision, "time" to input.spec.localTime)
        is Input.DeleteAlarm -> listOf("alarm" to world.alias(input.alarmId), "revision" to input.revision)
        is Input.SkipOccurrence -> listOf("occ" to alias(input.occurrenceId), "revision" to input.revision, "skip" to input.skip)
        is Input.LocalStop -> listOf("occ" to alias(input.occurrenceId))
        is Input.LocalSnooze -> listOf("occ" to alias(input.occurrenceId), "durationSec" to input.durationSec)
        is Input.RemoteStop ->
            listOf("occ" to alias(input.occurrenceId), "from" to Station.alias(input.origin.senderId), "revision" to input.planRevision)
        is Input.RemoteSnooze ->
            listOf("occ" to alias(input.occurrenceId), "round" to input.round, "resume" to input.resumeUtcMs, "fromOffset" to input.fromOffsetSec)
        is Input.PeerArmed -> listOf(
            "occ" to alias(input.occurrenceId),
            "from" to Station.alias(input.origin.senderId),
            "round" to input.round,
            "trigger" to input.triggerUtcMs,
        )
        is Input.PeerAck -> listOf("from" to Station.alias(input.origin.senderId), "code" to input.code)
        is Input.PresenceUpdate -> listOf("source" to input.source)
        is Input.TimerFired -> listOf("occ" to alias(input.key.occurrenceId))
        is Input.RingTimeout -> listOf("occ" to alias(input.occurrenceId))
        is Input.EffectCompleted -> listOf("effect" to state.pendingEffects[input.effectId]?.let { it::class.simpleName })
        is Input.Reconcile -> listOf("why" to input.reason)
        is Input.UpdateHousehold -> listOf("epoch" to input.household.membershipEpoch)
        is Input.LocalHomeContact, is Input.LeaveGroup -> emptyList()
    }

    companion object {
        val NOT_RUNNING = Reply(ResultCode.FAILED, Reason.INVALID_STATE)
        const val RESTART_MS = 1_500L
        const val BOOT_MS = 25_000L
        private const val RECHECK_MS = 1_000L
        private const val DAY_MS = 24 * 60 * 60_000L
    }
}
