package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.Transition

/** The only [Engine]: RFC sections 6, 7 and 11 without I/O, clocks or randomness. */
class WakeEngine : Engine {
    override fun reduce(state: State, input: Input, now: TimeSample): Transition {
        val reduction = Reduction(state, now)
        // Timers do not survive a reboot, so any first input after it also reconciles.
        val rebooted = state.bootId != now.bootId
        if (rebooted) reduction.state = state.copy(bootId = now.bootId)
        if (rebooted || input is Input.Reconcile) {
            val reason = (input as? Input.Reconcile)?.reason
            reduction.reconcile(
                processLost = rebooted || reason?.processLost == true,
                prunes = !rebooted && reason == ReconcileReason.PERIODIC,
            )
        }
        val reply = reduction.handle(input)
        reduction.ensureArmed()
        return reduction.finish(reply)
    }

    private fun Reduction.handle(input: Input): Reply = when (input) {
        is Input.UpdateHousehold -> updateHousehold(input)
        is Input.LeaveGroup -> leaveGroup()
        is Input.UpsertAlarm -> once(input.origin) { upsert(input) }
        is Input.DeleteAlarm -> once(input.origin) { delete(input) }
        is Input.SkipOccurrence -> once(input.origin) { skip(input) }
        is Input.LocalStop -> once(input.origin) { localStop(input) }
        is Input.LocalSnooze -> once(input.origin) { localSnooze(input) }
        is Input.RemoteStop -> once(input.origin) { remoteStop(input) }
        is Input.RemoteSnooze -> once(input.origin) { remoteSnooze(input) }
        is Input.PeerArmed -> peerArmed(input)
        is Input.PeerAck -> peerAck(input)
        is Input.PresenceUpdate -> presenceUpdate(input)
        is Input.LocalHomeContact -> homeContact(input)
        is Input.TimerFired -> timerFired(input)
        is Input.RingTimeout -> ringTimeout(input)
        is Input.EffectCompleted -> effectCompleted(input)
        is Input.Reconcile -> APPLIED
    }
}
