package dev.wakemesh.domain.engine

import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.Authority
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.InboxEntry
import dev.wakemesh.domain.model.InboxKey
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode

/** Null when the sender belongs to the current composition. */
internal fun Reduction.refuseSender(origin: Origin): Reply? {
    if (origin !is Origin.Remote) return null
    val household = state.household
    return when {
        origin.senderId !in household.members || origin.senderId == self -> rejected(Reason.FORBIDDEN)
        origin.membershipEpoch < household.membershipEpoch -> rejected(Reason.WRONG_EPOCH)
        origin.membershipEpoch > household.membershipEpoch -> failed(Reason.WRONG_EPOCH)
        else -> null
    }
}

/**
 * Runs a command once per (sender, message). A copy gets the stored result. Refusals of strangers
 * and temporary failures are not stored.
 */
internal fun Reduction.once(origin: Origin, command: () -> Reply): Reply {
    refuseSender(origin)?.let { return it }
    val key = InboxKey(senderOf(origin), origin.messageId)
    state.inbox[key]?.let { return Reply(ResultCode.DUPLICATE, it.reply.reason, it.reply.code) }
    val reply = command()
    if (reply.code != ResultCode.FAILED) {
        state = state.copy(inbox = state.inbox + (key to InboxEntry(reply, now.utcMs)))
    }
    return reply
}

internal fun Reduction.senderOf(origin: Origin): DeviceId = when (origin) {
    is Origin.Local -> self
    is Origin.Remote -> origin.senderId
}

internal fun isAuthorized(origin: Origin): Boolean =
    origin is Origin.Remote || (origin as Origin.Local).authority == Authority.AUTHORIZED

/** The shared schedule has one author. A station may author only alarms for itself (Independent). */
internal fun Reduction.mayWrite(origin: Origin, spec: AlarmSpec): Boolean {
    val writer = senderOf(origin)
    val independent = writer == self && spec.targets.all { it.deviceId == self }
    return isAuthorized(origin) && spec.writerId == writer &&
        (writer == state.household.ownerId || independent) &&
        (spec.alarmId !in state.alarms || mayReplace(origin, state.alarms[spec.alarmId]))
}

/**
 * Records of a former member may be taken over by the current owner, and by this node itself: a new phone does
 * not know the alarms of a lost one, and somebody must be able to remove them.
 */
internal fun Reduction.mayReplace(origin: Origin, record: AlarmRecord?): Boolean {
    val writer = senderOf(origin)
    if (!isAuthorized(origin)) return false
    if (record == null) return writer == state.household.ownerId
    return record.writerId == writer ||
        (writer == state.household.ownerId || writer == self) && record.writerId !in state.household.members
}

/** Stop and Snooze are allowed to stored targets, controllers and the owner. */
internal fun Reduction.mayControl(sender: DeviceId, occurrence: Occurrence): Boolean =
    // A target added by an edit rings on the same date while older occurrences keep their first targets.
    sender in occurrence.targets || state.alarms[occurrence.id.alarmId]?.spec?.target(sender) != null || sender in state.household.controllers || sender == state.household.ownerId
