package dev.wakemesh.runtime.security

import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.domain.model.TriggerKey
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

const val OWN_UID = 10_123
const val LABEL = "Dentist with Anna"

val PHONE = DeviceId("P")
val BEDROOM = DeviceId("B")
val OFFICE = DeviceId("O")
val MEMBERS = setOf(PHONE, BEDROOM, OFFICE)
val ALARM = AlarmId("morning-work")
val TODAY = OccurrenceId(ALARM, LocalDate.parse("2026-12-31"))
val TOMORROW = OccurrenceId(ALARM, LocalDate.parse("2027-01-01"))

fun utc(text: String): Long =
    ZonedDateTime.of(LocalDateTime.parse(text), ZoneId.of("Asia/Jerusalem")).toInstant().toEpochMilli()

class FakeClock(var now: Long = 1_000L) : MonotonicClock {
    override fun nowMs() = now
}

class SequentialTokens : TokenSource {
    private var last = 0

    override fun next() = "token-${++last}"
}

/** A station with the real Engine. Timers are armed at once and fire when [advanceTo] passes them. */
class Station(val id: DeviceId) {
    private val engine = WakeEngine()
    private val timers = LinkedHashMap<TriggerKey, Long>()
    private var messages = 0
    var now = utc("2026-12-30T22:00")
        private set
    var state = State(id, Household(PHONE, membershipEpoch = 1, members = MEMBERS))
        private set
    var reduced = 0
        private set

    fun messageId() = MessageId("local-${++messages}")

    fun remote(sender: DeviceId, message: String, epoch: Long = 1) =
        Origin.Remote(sender, MessageId(message), epoch, now)

    fun apply(input: Input): Transition {
        reduced++
        val transition = engine.reduce(state, input, TimeSample(now, now, "boot"))
        state = transition.state
        transition.effects.forEach(::execute)
        return transition
    }

    fun receivePlan(revision: Long = 42): Transition =
        apply(Input.UpsertAlarm(remote(PHONE, "plan-$revision"), spec(revision)))

    fun advanceTo(target: Long) {
        while (true) {
            val due = timers.entries.filter { it.value <= target }.minByOrNull { it.value } ?: break
            now = maxOf(now, due.value)
            timers.remove(due.key)
            apply(Input.TimerFired(due.key))
        }
        now = target
    }

    private fun execute(effect: Effect) {
        val result = when (effect) {
            is Effect.ArmTimer -> {
                timers[effect.plan.key] = effect.plan.triggerUtcMs
                EffectResult.Arm(ArmResult.Armed(effect.plan.triggerUtcMs))
            }
            is Effect.CancelTimer -> {
                timers.remove(effect.key)
                EffectResult.Done
            }
            else -> EffectResult.Done
        }
        apply(Input.EffectCompleted(effect.id, effect.version, result))
    }
}

fun spec(revision: Long = 42) = AlarmSpec(
    alarmId = ALARM,
    revision = revision,
    writerId = PHONE,
    zoneId = ZoneId.of("Asia/Jerusalem"),
    localTime = LocalTime.of(7, 0),
    targets = listOf(AlarmTarget(PHONE), AlarmTarget(BEDROOM), AlarmTarget(OFFICE, offsetSec = 300)),
    weekdays = DayOfWeek.entries.toSet(),
    privateLabel = LABEL,
)

fun ringingStation(id: DeviceId = BEDROOM) = Station(id).apply {
    receivePlan()
    advanceTo(utc("2026-12-31T07:00") + if (id == OFFICE) 300_000 else 0)
}
