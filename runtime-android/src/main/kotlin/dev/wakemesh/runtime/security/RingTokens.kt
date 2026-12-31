package dev.wakemesh.runtime.security

import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample

/** The ring shown on the screen and controlled by its buttons: the one that started first. */
fun currentRinging(state: State): Occurrence? = state.occurrences.values
    .filter { it.phase == Phase.RINGING }
    .minWithOrNull(compareBy({ it.ringing?.started?.utcMs }, { it.id.toString() }))

/**
 * Random names of the current ring for locked screens. A token lives in memory and dies with its round.
 * Not thread-safe: use it only in the serial Core handler.
 */
class RingTokens(private val tokens: TokenSource) {
    private data class RingKey(val id: OccurrenceId, val round: Int, val started: TimeSample?)

    private data class Issued(val token: String, val key: RingKey)

    private var issued: Issued? = null

    /** The same ring always gets the same token. */
    fun tokenFor(ringing: Occurrence): String {
        val key = keyOf(ringing)
        issued?.takeIf { it.key == key }?.let { return it.token }
        return tokens.next().also { issued = Issued(it, key) }
    }

    fun resolve(token: String, state: State): OccurrenceId? {
        val ringing = currentRinging(state) ?: return null
        return issued?.takeIf { it.token == token && it.key == keyOf(ringing) }?.key?.id
    }

    private fun keyOf(ringing: Occurrence) = RingKey(ringing.id, ringing.round, ringing.ringing?.started)
}
