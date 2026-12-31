package dev.wakemesh.simulator.mapping

import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.AckReason
import dev.wakemesh.protocol.AckResult
import dev.wakemesh.protocol.confirmsApplied
import dev.wakemesh.protocol.v1.Ack

/**
 * Engine reply as an ACK. A copy of a refused message keeps its reason, a copy of a stale one stays
 * STALE, so a repeated failure never looks like a success (ADR-003).
 */
fun Reply.toAck(inReplyTo: MessageId): Ack {
    val refusedCopy = code == ResultCode.DUPLICATE && original == ResultCode.REJECTED
    val result = if (code == ResultCode.DUPLICATE && original == ResultCode.STALE) AckResult.STALE else AckResult.valueOf(code.name)
    val needsReason = refusedCopy || code == ResultCode.REJECTED || code == ResultCode.FAILED
    return ack(inReplyTo, result, if (needsReason) (reason ?: Reason.INVALID_STATE).toWire() else null)
}

fun ack(inReplyTo: MessageId, result: AckResult, reason: AckReason? = null): Ack =
    Ack.newBuilder().setInReplyTo(inReplyTo.value).setResult(result.name).setReason(reason?.name.orEmpty()).build()

/** Result of the original message, never DUPLICATE. */
fun Ack.originalResult(): ResultCode = when {
    confirmsApplied -> ResultCode.APPLIED
    result == AckResult.STALE.name -> ResultCode.STALE
    result == AckResult.FAILED.name -> ResultCode.FAILED
    else -> ResultCode.REJECTED
}

/** Loss: WM/1 has one INVALID_STATE for all domain details. */
private fun Reason.toWire(): AckReason = when (this) {
    Reason.FORBIDDEN -> AckReason.FORBIDDEN
    Reason.WRONG_EPOCH -> AckReason.WRONG_EPOCH
    Reason.CLOCK_SKEW -> AckReason.CLOCK_SKEW
    Reason.INVALID_STATE, Reason.UNKNOWN_PLAN, Reason.INVALID_PLAN, Reason.REVISION_CONFLICT,
    Reason.SNOOZE_LIMIT, Reason.OUT_OF_WINDOW, Reason.NOT_DUE, Reason.OUTDATED, Reason.SKIP_LIMIT,
    -> AckReason.INVALID_STATE
}
