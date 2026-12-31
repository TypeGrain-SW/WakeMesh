package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.domain.model.TriggerKey

/** Deterministic reducer: equal arguments always give an equal [Transition]. */
interface Engine {
    fun reduce(state: State, input: Input, now: TimeSample): Transition
}

/** Platform timers. Both calls are idempotent; [arm] replaces a timer with an equal key. */
interface Scheduler {
    suspend fun arm(plan: LocalPlan): ArmResult

    suspend fun cancel(key: TriggerKey)
}
