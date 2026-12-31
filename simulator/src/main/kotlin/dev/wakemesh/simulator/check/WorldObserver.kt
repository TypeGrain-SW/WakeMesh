package dev.wakemesh.simulator.check

import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.protocol.Payload
import dev.wakemesh.simulator.node.SimNode

/** Sees what really happened on the virtual hardware, independently of what the engine claims. */
interface WorldObserver {
    fun beforeInput(node: SimNode) = Unit

    /** [input] was reduced and will be committed; its effects have not run yet. */
    fun reduced(node: SimNode, input: Input, before: State, transition: Transition) = Unit

    fun committed(node: SimNode) = Unit

    fun soundStarted(node: SimNode, id: OccurrenceId, version: EffectVersion) = Unit

    fun soundStopped(node: SimNode, id: OccurrenceId) = Unit

    fun soundCut(node: SimNode, ids: Set<OccurrenceId>) = Unit

    fun frameSent(node: SimNode, payload: Payload, bytes: ByteArray) = Unit

    fun afterEvent() = Unit

    /** A fault of the simulator or of the contract that no rule describes. */
    fun problem(node: SimNode, text: String) = Unit

    object None : WorldObserver
}
