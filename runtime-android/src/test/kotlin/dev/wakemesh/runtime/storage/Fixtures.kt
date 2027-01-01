package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

val P = DeviceId("P")
val B = DeviceId("B")
val O = DeviceId("O")
val HOUSEHOLD = Household(ownerId = P, membershipEpoch = 1, members = setOf(P, B, O))
val ZONE: ZoneId = ZoneId.of("Asia/Jerusalem")
const val SECRET_LABEL = "Dentist-Appointment"

/** Local time of the schedule as UTC milliseconds. 2027-01-04 is a Monday. */
fun at(local: String): Long = LocalDateTime.parse(local).atZone(ZONE).toInstant().toEpochMilli()

fun occ(date: String, id: String = "work") = OccurrenceId(AlarmId(id), LocalDate.parse(date))

fun alarm(id: String = "work", time: String = "07:00", revision: Long = 42, presence: PresenceRule = PresenceRule.ALWAYS) =
    AlarmSpec(
        alarmId = AlarmId(id),
        revision = revision,
        writerId = P,
        zoneId = ZONE,
        localTime = LocalTime.parse(time),
        targets = listOf(AlarmTarget(P), AlarmTarget(B, 0, presence), AlarmTarget(O, 300, presence)),
        weekdays = DayOfWeek.entries.toSet(),
        privateLabel = SECRET_LABEL,
    )

fun emptyState(self: DeviceId = B) = State(self, HOUSEHOLD)

fun upsert(spec: AlarmSpec, sentUtcMs: Long) =
    Input.UpsertAlarm(Origin.Remote(P, MessageId("plan-${spec.alarmId}-${spec.revision}"), 1, sentUtcMs), spec)

fun tap(message: String) = Origin.Local(Authority.PUBLIC, MessageId(message))

class FakeClock(var utcMs: Long) {
    private var monotonicMs = 1_000L
    private var boot = 1

    fun now() = TimeSample(utcMs, monotonicMs, "boot-$boot")

    fun advanceTo(target: Long) {
        monotonicMs += target - utcMs
        utcMs = target
    }

    fun reboot() {
        boot++
        monotonicMs = 0
    }
}

/** Tables in memory; a commit goes through the same rows as in Room. */
class MemoryStore : StateStore {
    private var rows: StateRows? = null
    var failWrites = false
    val attempts = HashMap<String, Int>()

    override suspend fun load(): LoadResult = rows?.let { LoadResult.Loaded(it.toStored()) } ?: LoadResult.Empty

    override suspend fun create(state: State) = write(null, StoredState(state, 1))

    override suspend fun commit(
        base: StoredState,
        next: State,
        group: GroupRecord?,
        farewells: Map<String, GroupRecord>,
        keyChanges: Map<String, KeyChange>,
        wasRemoved: Boolean,
    ): StoredState {
        val actual = rows?.node?.sequence
        if (actual != base.sequence) throw StaleCommitException(base.sequence, actual)
        return write(base, StoredState(next, base.sequence + 1, group, farewells, keyChanges, wasRemoved))
    }

    override suspend fun countAttempt(id: dev.wakemesh.domain.model.EffectId) {
        attempts.merge(id.value, 1, Int::plus)
    }

    private fun write(base: StoredState?, next: StoredState): StoredState {
        if (failWrites) throw StorageException("disk is full")
        val changes = RowChanges.between(base, next)
        val old = rows
        rows = StateRows(
            node = changes.node,
            alarms = replace(old?.alarms, changes.alarms, changes.deletedAlarms) { it.alarmId },
            occurrences = replace(old?.occurrences, changes.occurrences, changes.deletedOccurrences) { it.occurrenceId },
            inbox = replace(old?.inbox, changes.inbox, changes.deletedInbox.map { it.senderId.value to it.messageId.value }) {
                it.senderId to it.messageId
            },
            effects = replace(old?.effects, changes.effects, changes.deletedEffects) { it.effectId }.sortedBy { it.position },
            membership = changes.membership ?: old?.membership.takeUnless { changes.deletesMembership },
            farewells = replace(old?.farewells, changes.farewells, changes.deletedFarewells) { it.deviceId },
            keyChanges = replace(old?.keyChanges, changes.keyChanges, changes.deletedKeyChanges) { it.deviceId },
        )
        return next
    }

    private fun <T, K> replace(old: List<T>?, put: List<T>, deleted: List<K>, key: (T) -> K): List<T> {
        val touched = put.map(key).toSet() + deleted
        return old.orEmpty().filter { key(it) !in touched } + put
    }
}
