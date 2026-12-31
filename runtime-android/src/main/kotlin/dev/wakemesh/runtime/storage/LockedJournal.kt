package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.InboxKey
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
        val atUtcMs: Long,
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

    data class Stopped(
        override val occurrenceId: OccurrenceId,
        override val planRevision: Long,
        val messageId: MessageId,
        val atUtcMs: Long,
    ) : LockedEvent
}

/** Journal contents. The whole list is one [DurableFile], so a torn write never loses older events. */
internal object LockedJournal {
    private const val VERSION = 1

    /** Events that turn [before] into [after]; both come from the engine on this node. */
    fun between(before: State, after: State): List<LockedEvent> = after.occurrences.values.flatMap { new ->
        val old = before.occurrences[new.id]
        if (old == new) emptyList() else changes(old, new, after)
    }

    private fun changes(old: Occurrence?, new: Occurrence, after: State): List<LockedEvent> = buildList {
        val vector = new.snooze
        if (vector != null && vector != old?.snooze) {
            val receivedUtcMs = after.inbox[InboxKey(vector.senderId, vector.messageId)]?.receivedUtcMs
            add(LockedEvent.Snoozed(new.id, new.planRevision, vector, receivedUtcMs ?: vector.resumeUtcMs))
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

    fun encode(events: List<LockedEvent>): ByteArray = encodePayload(VERSION) {
        list(events) { event ->
            text(kindOf(event))
            occurrenceId(event.occurrenceId)
            long(event.planRevision)
            when (event) {
                is LockedEvent.Snoozed -> {
                    snooze(event.vector)
                    long(event.atUtcMs)
                }
                is LockedEvent.RingStarted -> {
                    int(event.round)
                    time(event.started)
                }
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
        if (version != VERSION) unsupportedVersion(version)
        list {
            val kind = text()
            val id = occurrenceId()
            val revision = long()
            when (kind) {
                "SNOOZED" -> LockedEvent.Snoozed(id, revision, snooze(), long())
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
        is LockedEvent.Stopped -> "STOPPED"
    }
}
