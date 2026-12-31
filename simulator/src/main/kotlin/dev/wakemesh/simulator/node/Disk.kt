package dev.wakemesh.simulator.node

import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.Payload

data class OutboxKey(val messageId: MessageId, val recipient: DeviceId)

/** One message for one recipient. A retry keeps the ID, the send time and the deadline. */
data class OutboxEntry(
    val key: OutboxKey,
    val payload: Payload,
    val sentUtcMs: Long,
    val expiresUtcMs: Long,
    val corr: String,
)

/** An effect that must still be executed or confirmed. */
data class JournalEntry(val effect: Effect, val corr: String, val attempts: Int = 0)

/** Everything that survives a crash. */
data class DiskImage(
    val state: State,
    val journal: Map<EffectId, JournalEntry> = emptyMap(),
    val outbox: Map<OutboxKey, OutboxEntry> = emptyMap(),
)

/** Storage with atomic transactions: a crash sees the image before or after, never between. */
class Disk(state: State) {
    var image = DiskImage(state)
        private set

    val state: State get() = image.state

    /** State, Inbox (inside [State]) and the effect journal change together. */
    fun commit(state: State, corr: String) {
        val known = image.journal
        val pending = state.pendingEffects
        val journal = if (known.isEmpty() && pending.isEmpty()) {
            known
        } else {
            pending.mapValues { (id, effect) ->
                known[id]?.takeIf { it.effect == effect } ?: JournalEntry(effect, corr)
            }
        }
        image = image.copy(state = state, journal = journal)
    }

    fun countAttempt(id: EffectId) {
        val entry = image.journal[id] ?: return
        image = image.copy(journal = image.journal + (id to entry.copy(attempts = entry.attempts + 1)))
    }

    fun putOutbox(entries: List<OutboxEntry>) {
        image = image.copy(outbox = image.outbox + entries.associateBy { it.key })
    }

    fun removeOutbox(keys: Collection<OutboxKey>) {
        image = image.copy(outbox = image.outbox - keys.toSet())
    }
}
