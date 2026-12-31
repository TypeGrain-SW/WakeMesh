package dev.wakemesh.simulator.node

import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.simulator.core.EventLoop
import dev.wakemesh.simulator.core.VirtualClock

/**
 * System alarm service. It outlives the process, but not a reboot. Timers follow the wall clock:
 * after a clock change the due ones fire at once.
 */
class VirtualScheduler(private val loop: EventLoop, private val clock: VirtualClock, private val onFire: (TriggerKey) -> Unit) {
    private val active = LinkedHashMap<TriggerKey, Long>()

    /** Ground truth for receipts: every timer that has really been set. */
    private val history = HashSet<Pair<TriggerKey, Long>>()

    /** Set to simulate a refusal, for example a revoked permission. */
    var failure: ArmFailure? = null

    val timers: Map<TriggerKey, Long> get() = active

    fun arm(plan: LocalPlan): ArmResult {
        failure?.let { return ArmResult.Failed(it) }
        active[plan.key] = plan.triggerUtcMs
        history += plan.key to plan.triggerUtcMs
        await(plan.key, plan.triggerUtcMs)
        return ArmResult.Armed(plan.triggerUtcMs)
    }

    fun cancel(key: TriggerKey) {
        active.remove(key)
    }

    fun clear() = active.clear()

    fun wasArmed(key: TriggerKey, triggerUtcMs: Long): Boolean = key to triggerUtcMs in history

    fun onClockChanged() = active.forEach { (key, trigger) -> await(key, trigger) }

    private fun await(key: TriggerKey, trigger: Long) {
        loop.at(clock.whenUtc(trigger)) {
            // The timer may have been cancelled or replaced, or the clock moved back since.
            if (active[key] == trigger && clock.utcMs >= trigger) {
                active.remove(key)
                onFire(key)
            }
        }
    }
}

/** Alarm player of the process. Several occurrences may sound together; each ends on its own. */
class VirtualPlayer(private val loop: EventLoop, private val clock: VirtualClock, private val onLimit: (OccurrenceId) -> Unit) {
    private val active = LinkedHashMap<OccurrenceId, Long>()
    private var starts = 0L

    val playing: Set<OccurrenceId> get() = active.keys

    /** Returns false when this occurrence already plays: the sound is not restarted. */
    fun start(id: OccurrenceId, maxDurationMs: Long): Boolean {
        if (id in active) return false
        active[id] = ++starts
        awaitLimit(id, starts, maxDurationMs)
        return true
    }

    fun awaitLimit(id: OccurrenceId, delayMs: Long) = active[id]?.let { awaitLimit(id, it, delayMs) }

    fun stop(id: OccurrenceId): Boolean = active.remove(id) != null

    /** The process is gone. Returns what was cut. */
    fun cut(): Set<OccurrenceId> = active.keys.toSet().also { active.clear() }

    private fun awaitLimit(id: OccurrenceId, start: Long, delayMs: Long) {
        loop.at(clock.whenElapsed(delayMs)) { if (active[id] == start) onLimit(id) }
    }
}
