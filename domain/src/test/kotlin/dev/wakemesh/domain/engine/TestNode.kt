package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.ArmFailure
import dev.wakemesh.domain.model.ArmResult
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectResult
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.domain.model.TriggerKey
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

val P = DeviceId("P")
val B = DeviceId("B")
val O = DeviceId("O")
val HOUSEHOLD = Household(ownerId = P, membershipEpoch = 1, members = setOf(P, B, O))
val WORKDAYS: Set<DayOfWeek> = listOf(7, 1, 2, 3, 4).map(DayOfWeek::of).toSet()

fun workAlarm(
    revision: Long = 42,
    id: String = "morning-work",
    time: String = "07:00",
    presence: PresenceRule = PresenceRule.ALWAYS,
) = AlarmSpec(
    alarmId = AlarmId(id),
    revision = revision,
    writerId = P,
    zoneId = JERUSALEM,
    localTime = LocalTime.parse(time),
    targets = listOf(AlarmTarget(P), AlarmTarget(B, 0, presence), AlarmTarget(O, 300, presence)),
    weekdays = WORKDAYS,
)

fun occ(date: String, id: String = "morning-work") = OccurrenceId(AlarmId(id), LocalDate.parse(date))

fun local(message: String, authority: Authority = Authority.AUTHORIZED) = Origin.Local(authority, MessageId(message))

fun remote(sender: DeviceId, message: String, sentUtcMs: Long, epoch: Long = 1) =
    Origin.Remote(sender, MessageId(message), epoch, sentUtcMs)

/** One node with a simulated platform: timers, player and Outbox are the visible effects. */
class TestNode(val id: DeviceId, val clock: FakeClock, household: Household = HOUSEHOLD) {
    private val engine: Engine = WakeEngine()
    var state = State(id, household)
        private set
    val timers = LinkedHashMap<TriggerKey, Long>()
    val playing = LinkedHashSet<OccurrenceId>()

    /** Every real start of the sound; a repeated start of a playing occurrence is not one. */
    val rings = mutableListOf<Pair<OccurrenceId, Long>>()
    val sent = mutableListOf<Effect.Broadcast>()
    val notices = mutableListOf<Notice>()
    var armFailure: ArmFailure? = null

    /** When false, effects are lost after commit, as in a crash. */
    var executes = true

    fun apply(input: Input): Transition {
        val transition = engine.reduce(state, input, clock.now())
        state = transition.state
        if (executes) transition.effects.forEach(::execute)
        return transition
    }

    /** Independent copy with its own clock, platform and history. */
    fun fork(): TestNode = TestNode(id, FakeClock(clock.utcMs)).also {
        it.state = state
        it.timers.putAll(timers)
        it.playing.addAll(playing)
    }

    fun occurrence(id: OccurrenceId): Occurrence = state.occurrences.getValue(id)

    fun phase(id: OccurrenceId): Phase = occurrence(id).phase

    fun trigger(id: OccurrenceId): Long = occurrence(id).targets.getValue(this.id).triggerUtcMs

    fun timersOf(id: OccurrenceId): List<Long> = timers.filterKeys { it.occurrenceId == id }.values.toList()

    /** Fires due timers in time order up to [target]. */
    fun runTo(target: Long) {
        while (true) {
            val (key, time) = timers.entries.filter { it.value <= target }.minByOrNull { it.value } ?: break
            if (time > clock.utcMs) clock.advanceTo(time)
            timers.remove(key)
            apply(Input.TimerFired(key))
        }
        clock.advanceTo(maxOf(target, clock.utcMs))
    }

    /** Process loss: the player stops, memory is gone, system timers stay. */
    fun loseProcess() {
        playing.clear()
    }

    fun reboot() {
        clock.reboot()
        playing.clear()
        timers.clear()
    }

    private fun execute(effect: Effect) {
        if (!state.isCurrent(effect)) return
        val result: EffectResult = when (effect) {
            is Effect.ArmTimer -> EffectResult.Arm(arm(effect))
            is Effect.CancelTimer -> done { timers.remove(effect.key) }
            is Effect.StartAudio -> done {
                if (playing.add(effect.occurrenceId)) rings += effect.occurrenceId to clock.utcMs
            }
            is Effect.StopAudio -> done { playing.remove(effect.occurrenceId) }
            is Effect.Broadcast -> done { sent += effect }
            is Effect.Notify -> done { notices += effect.notice }
            is Effect.RequestSnapshot -> done { }
        }
        apply(Input.EffectCompleted(effect.id, effect.version, result))
    }

    private fun arm(effect: Effect.ArmTimer): ArmResult {
        armFailure?.let { return ArmResult.Failed(it) }
        timers[effect.plan.key] = effect.plan.triggerUtcMs
        return ArmResult.Armed(effect.plan.triggerUtcMs)
    }

    private fun done(action: () -> Unit): EffectResult {
        action()
        return EffectResult.Done
    }
}
