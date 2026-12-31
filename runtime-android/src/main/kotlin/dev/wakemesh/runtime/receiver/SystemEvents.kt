package dev.wakemesh.runtime.receiver

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.runtime.scheduling.TriggerUri

/** Input for the core together with the reason of the wake-up. */
data class SystemEvent(val input: Input, val source: WakeSource)

/** Pure translation of system callbacks. The core decides what is still valid. */
object SystemEvents {
    const val ACTION_TRIGGER = "dev.wakemesh.runtime.action.TRIGGER"

    private val REASONS = mapOf(
        "android.intent.action.LOCKED_BOOT_COMPLETED" to ReconcileReason.BOOT,
        "android.intent.action.BOOT_COMPLETED" to ReconcileReason.BOOT,
        "android.intent.action.MY_PACKAGE_REPLACED" to ReconcileReason.APP_UPDATED,
        "android.intent.action.TIME_SET" to ReconcileReason.TIME_SET,
        "android.intent.action.TIMEZONE_CHANGED" to ReconcileReason.TIMEZONE_CHANGED,
        "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" to ReconcileReason.PERMISSION_CHANGED,
    )

    val actions: Set<String> get() = REASONS.keys

    /** Null for an action that is not ours. */
    fun ofBroadcast(action: String?): SystemEvent? {
        val reason = REASONS[action] ?: return null
        val source = if (reason == ReconcileReason.BOOT) WakeSource.BOOT else WakeSource.SYSTEM
        return SystemEvent(Input.Reconcile(reason), source)
    }

    /** Null when the intent carries no valid key. */
    fun ofTrigger(uri: String?): SystemEvent? {
        val key = uri?.let(TriggerUri::parse) ?: return null
        val input = when (key.purpose) {
            // Starts a sound that had to wait for an exact alarm. PERIODIC would also forget old outcomes,
            // which is unsafe right after a boot, when the clock may still be wrong.
            TriggerPurpose.CHECK -> Input.Reconcile(ReconcileReason.PROCESS_RESTART)
            TriggerPurpose.RING, TriggerPurpose.DAWN -> Input.TimerFired(key)
        }
        return SystemEvent(input, WakeSource.EXACT_ALARM)
    }
}
