package dev.wakemesh.runtime.scheduling

import android.app.PendingIntent
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.TriggerKey
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemAlarmClockTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clock = SystemAlarmClock(context) { null }
    private val key = TriggerKey(DeviceId("B"), OccurrenceId(AlarmId("test"), LocalDate.parse("2027-01-04")), 1, 0)

    @Test
    fun onlyTheUriIdentifiesATimer() {
        val first = clock.operation(key.toUri(), PendingIntent.FLAG_UPDATE_CURRENT)
        assertEquals(first, clock.operation(key.toUri(), PendingIntent.FLAG_UPDATE_CURRENT))
        assertNotEquals(first, clock.operation(key.copy(round = 1).toUri(), PendingIntent.FLAG_UPDATE_CURRENT))
        assertTrue(first!!.isImmutable)
        clock.cancel(key.toUri())
        assertNull(clock.operation(key.toUri(), PendingIntent.FLAG_NO_CREATE))
        assertNotNull(clock.operation(key.copy(round = 1).toUri(), PendingIntent.FLAG_NO_CREATE))
        clock.cancel(key.copy(round = 1).toUri())
    }

    /** The timer is a day ahead and is removed at once. */
    @Test
    fun resultMatchesThePermission() = runBlocking {
        val scheduler = AlarmClockScheduler(clock)
        val trigger = System.currentTimeMillis() + 24 * 60 * 60_000L
        val result = scheduler.arm(LocalPlan(key, trigger, "default"))
        val expected = if (clock.canScheduleExactAlarms()) {
            ArmResult.Armed(trigger)
        } else {
            ArmResult.Failed(ArmFailure.EXACT_ALARM_DENIED)
        }
        assertEquals(expected, result)
        scheduler.cancel(key)
    }
}
