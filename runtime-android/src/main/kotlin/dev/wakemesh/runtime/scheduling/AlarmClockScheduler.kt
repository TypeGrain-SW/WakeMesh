package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.engine.Scheduler
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.TriggerKey

/** The part of AlarmManager that WakeMesh uses. An equal [uri] means the same timer. */
interface AlarmClockPort {
    fun canScheduleExactAlarms(): Boolean

    fun set(uri: String, triggerUtcMs: Long)

    fun cancel(uri: String)
}

/**
 * Exact timers only. When the platform refuses, the result says why; there is no inexact
 * replacement (RFC section 12).
 */
class AlarmClockScheduler(private val alarms: AlarmClockPort) : Scheduler {
    override suspend fun arm(plan: LocalPlan): ArmResult = try {
        if (alarms.canScheduleExactAlarms()) {
            alarms.set(plan.key.toUri(), plan.triggerUtcMs)
            ArmResult.Armed(plan.triggerUtcMs)
        } else {
            ArmResult.Failed(ArmFailure.EXACT_ALARM_DENIED)
        }
    } catch (_: SecurityException) {
        // The permission may be revoked between the check and the call.
        ArmResult.Failed(ArmFailure.EXACT_ALARM_DENIED)
    } catch (_: RuntimeException) {
        // For example, the limit of concurrent alarms or a dead system service.
        ArmResult.Failed(ArmFailure.SCHEDULER_ERROR)
    }

    override suspend fun cancel(key: TriggerKey) = alarms.cancel(key.toUri())
}
