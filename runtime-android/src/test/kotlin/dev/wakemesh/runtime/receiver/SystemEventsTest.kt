package dev.wakemesh.runtime.receiver

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import dev.wakemesh.runtime.storage.B
import dev.wakemesh.runtime.storage.occ
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SystemEventsTest {
    private val key = TriggerKey(B, occ("2027-01-04"), 42, 0)

    @Test
    fun `broadcasts become reconcile requests`() {
        val expected = mapOf(
            "android.intent.action.LOCKED_BOOT_COMPLETED" to ReconcileReason.BOOT,
            "android.intent.action.BOOT_COMPLETED" to ReconcileReason.BOOT,
            "android.intent.action.MY_PACKAGE_REPLACED" to ReconcileReason.APP_UPDATED,
            "android.intent.action.TIME_SET" to ReconcileReason.TIME_SET,
            "android.intent.action.TIMEZONE_CHANGED" to ReconcileReason.TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" to ReconcileReason.PERMISSION_CHANGED,
        )
        assertEquals(expected.keys, SystemEvents.actions)
        expected.forEach { (action, reason) ->
            val event = SystemEvents.ofBroadcast(action)!!
            assertEquals(Input.Reconcile(reason), event.input)
            assertFalse(event.source.mayStartService)
        }
        assertNull(SystemEvents.ofBroadcast("com.example.OTHER"))
        assertNull(SystemEvents.ofBroadcast(null))
    }

    @Test
    fun `timers carry their key and a check only reconciles`() {
        assertEquals(SystemEvent(Input.TimerFired(key), WakeSource.EXACT_ALARM), SystemEvents.ofTrigger(key.toUri()))
        assertEquals(
            SystemEvent(Input.Reconcile(ReconcileReason.PROCESS_RESTART), WakeSource.EXACT_ALARM),
            SystemEvents.ofTrigger(key.copy(purpose = TriggerPurpose.CHECK).toUri()),
        )
        assertNull(SystemEvents.ofTrigger(null))
        assertNull(SystemEvents.ofTrigger("wakemesh://trigger/broken"))
    }
}
