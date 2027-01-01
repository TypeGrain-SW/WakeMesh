package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.SnoozeVector
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample

/** What happened to one occurrence while the main store was locked. */
sealed interface LockedEvent {
    val occurrenceId: OccurrenceId
    val planRevision: Long

    data class Snoozed(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val vector: SnoozeVector,
        val at: TimeSample,
    ) : LockedEvent

    data class RingStarted(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val round: Int,
        val started: TimeSample,
    ) : LockedEvent

    /** Local end without Stop: SUPPRESSED, TIMED_OUT or MISSED. */
    data class Closed(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val round: Int,
        val phase: Phase,
        val atUtcMs: Long,
    ) : LockedEvent {
        init {
            require(phase in PHASES) { "Not a local end: $phase" }
        }

        companion object {
            val PHASES = setOf(Phase.SUPPRESSED, Phase.TIMED_OUT, Phase.MISSED)
        }
    }

    /** The clock was wrong: a false ring or end is taken back, and the round is planned again. */
    data class Reopened(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val round: Int,
    ) : LockedEvent

    data class Stopped(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val messageId: MessageId,
        val atUtcMs: Long,
    ) : LockedEvent
}

/** Journal contents. The whole list is one [DurableFile], so a torn write never loses older events. */
internal object LockedJournal {
    /** Version 2 adds the delay that a Snooze counts from. */
    private const val VERSION = 2

    /** Events that turn [before] into [after]; both come from the engine on this node. */
    fun between(before: State, after: State): List<LockedEvent> = after.occurrences.values.flatMap { new ->
        val old = before.occurrences[new.id]
        if (old == new) emptyList() else changes(old, new)
    }

    private fun changes(old: Occurrence?, new: Occurrence): List<LockedEvent> = buildList {
        val vector = new.snooze
        val snoozedAt = new.snoozedAt
        if (vector != null && snoozedAt != null && vector != old?.snooze) {
            add(LockedEvent.Snoozed(new.id, new.planRevision, vector, snoozedAt))
        }
        if (old != null && old.round == new.round && !old.isWaiting && new.isWaiting) {
            add(LockedEvent.Reopened(new.id, new.planRevision, new.round))
        }
        val ringing = new.ringing
        if (ringing != null && ringing != old?.ringing) {
            add(LockedEvent.RingStarted(new.id, new.planRevision, new.round, ringing.started))
        }
        if (new.phase in LockedEvent.Closed.PHASES && new.phase != old?.phase) {
            add(LockedEvent.Closed(new.id, new.planRevision, new.round, new.phase, new.closedUtcMs ?: new.baseUtcMs))
        }
        val dismissal = new.dismissal
        if (dismissal != null && old?.dismissal == null) {
            add(LockedEvent.Stopped(new.id, new.planRevision, dismissal.messageId, new.closedUtcMs ?: new.baseUtcMs))
        }
    }

    fun encode(events: List<LockedEvent>): ByteArray = encode(events, VERSION)

    /**
     * Bytes that identify [events] in the mark of a merged journal. They keep the format of version 1 for ever:
     * otherwise an update of the app would not recognise a journal that is merged but not deleted yet.
     */
    fun identity(events: List<LockedEvent>): ByteArray = encode(events, version = 1)

    private fun encode(events: List<LockedEvent>, version: Int): ByteArray = encodePayload(version) {
        list(events) { event ->
            text(kindOf(event))
            occurrenceId(event.occurrenceId)
            long(event.planRevision)
            when (event) {
                is LockedEvent.Snoozed -> {
                    snooze(event.vector, hasOffset = version >= 2)
                    time(event.at)
                }
                is LockedEvent.RingStarted -> {
                    int(event.round)
                    time(event.started)
                }
                is LockedEvent.Reopened -> int(event.round)
                is LockedEvent.Closed -> {
                    int(event.round)
                    enum(event.phase)
                    long(event.atUtcMs)
                }
                is LockedEvent.Stopped -> {
                    text(event.messageId.value)
                    long(event.atUtcMs)
                }
            }
        }
    }

    fun decode(bytes: ByteArray): List<LockedEvent> = decodePayload(bytes) { version ->
        if (version !in 1..VERSION) unsupportedVersion(version)
        list {
            val kind = text()
            val id = occurrenceId()
            val revision = long()
            when (kind) {
                "SNOOZED" -> LockedEvent.Snoozed(id, revision, snooze(hasOffset = version >= 2), time())
                "REOPENED" -> LockedEvent.Reopened(id, revision, int())
                "RING_STARTED" -> LockedEvent.RingStarted(id, revision, int(), time())
                "CLOSED" -> LockedEvent.Closed(id, revision, int(), enum(), long())
                "STOPPED" -> LockedEvent.Stopped(id, revision, MessageId(text()), long())
                else -> throw CorruptDataException("Unknown journal event")
            }
        }
    }

    private fun kindOf(event: LockedEvent) = when (event) {
        is LockedEvent.Snoozed -> "SNOOZED"
        is LockedEvent.RingStarted -> "RING_STARTED"
        is LockedEvent.Closed -> "CLOSED"
        is LockedEvent.Reopened -> "REOPENED"
        is LockedEvent.Stopped -> "STOPPED"
    }
}
