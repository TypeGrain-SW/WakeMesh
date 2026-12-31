package dev.wakemesh.app.ui.publicstation

import dev.wakemesh.app.client.PublicStationClient
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicStationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface PublicStationUi {
    data object Disconnected : PublicStationUi

    data class Ambient(
        val readiness: PublicReadiness,
        val batteryPercent: Int?,
        val externalPower: Boolean?,
        val nextAlarmUtcMs: Long?,
        val notice: PublicNotice?,
    ) : PublicStationUi

    /** [token] goes back with a tap, so a tap can never act on a ring the user has not seen. */
    data class Ringing(
        val token: String,
        val allowedActions: Set<PublicAction>,
        val snoozeSec: Int,
        val pending: PublicAction?,
        val blocked: Set<PublicAction>,
        val notice: PublicNotice?,
    ) : PublicStationUi

    data class Snoozed(val untilUtcMs: Long, val notice: PublicNotice?) : PublicStationUi
}

enum class PublicNotice { STOPPED, OTHER_STATION_MAY_RING, ALREADY_ENDED, UNLOCK_REQUIRED, FAILED, NOT_CONFIRMED }

data class PublicStationTimings(
    /** A lost Core must not leave the buttons disabled while the alarm sounds. */
    val requestTimeoutMs: Long = 5_000,
    /** Core accepted the action but still reports the same ring: allow another attempt after this. */
    val settleMs: Long = 3_000,
    val shortNoticeMs: Long = 10_000,
    /** How long another station may plausibly still ring, in addition to a snooze. */
    val deliveryRiskMs: Long = 30 * 60_000,
)

private enum class RequestPhase { SENT, ANSWERED, SETTLED }

/** One tap and its outcome. Identity matters: a late answer may update only its own request. */
private class Request(
    val token: String,
    val action: PublicAction,
    val phase: RequestPhase,
    val result: PublicActionResult? = null,
) {
    fun next(phase: RequestPhase, result: PublicActionResult?) = Request(token, action, phase, result)

    val isApplied: Boolean
        get() = result == PublicActionResult.APPLIED || result == PublicActionResult.APPLIED_PARTIAL_DELIVERY
}

class PublicStationHolder(
    private val client: PublicStationClient,
    private val scope: CoroutineScope,
    private val timings: PublicStationTimings = PublicStationTimings(),
) {
    private val request = MutableStateFlow<Request?>(null)

    val ui: StateFlow<PublicStationUi> = combine(client.state, request, ::toUi)
        .stateIn(scope, SharingStarted.Eagerly, toUi(client.state.value, null))

    fun stop(token: String) = send(token, PublicAction.STOP)

    fun snooze(token: String) = send(token, PublicAction.SNOOZE)

    private fun send(token: String, action: PublicAction) {
        val ringing = client.state.value?.ringing ?: return
        if (ringing.token != token || action !in ringing.allowedActions) return
        val previous = request.value
        if (action in blockedActions(previous, token)) return
        val sent = Request(token, action, RequestPhase.SENT)
        if (!request.compareAndSet(previous, sent)) return
        scope.launch { run(sent, ringing.snoozeSec) }
    }

    private suspend fun run(sent: Request, snoozeSec: Int) {
        val result = withTimeoutOrNull(timings.requestTimeoutMs) { call(sent) } ?: PublicActionResult.FAILED
        val answered = sent.next(RequestPhase.ANSWERED, result)
        if (!request.compareAndSet(sent, answered)) return
        if (!answered.isApplied) {
            if (result == PublicActionResult.STALE) clearLater(answered, timings.shortNoticeMs)
            return
        }
        delay(timings.settleMs)
        val settled = answered.next(RequestPhase.SETTLED, result)
        if (!request.compareAndSet(answered, settled)) return
        val snoozeMs = if (sent.action == PublicAction.SNOOZE) snoozeSec * 1_000L else 0L
        val isPartial = result == PublicActionResult.APPLIED_PARTIAL_DELIVERY
        clearLater(settled, if (isPartial) timings.deliveryRiskMs + snoozeMs else timings.shortNoticeMs)
    }

    private suspend fun call(sent: Request): PublicActionResult = try {
        when (sent.action) {
            PublicAction.STOP -> client.stop(sent.token)
            PublicAction.SNOOZE -> client.snooze(sent.token)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // IPC failures reach the user as FAILED. The alarm keeps ringing and the button works again.
        PublicActionResult.FAILED
    }

    private suspend fun clearLater(expected: Request, afterMs: Long) {
        delay(afterMs)
        request.compareAndSet(expected, null)
    }
}

/** Stop stays available while a snooze is on its way, because Stop wins over Snooze. */
private fun blockedActions(request: Request?, token: String): Set<PublicAction> = when {
    request == null || request.token != token -> emptySet()
    request.phase == RequestPhase.SETTLED -> emptySet()
    request.phase == RequestPhase.ANSWERED && !request.isApplied -> emptySet()
    request.action == PublicAction.STOP -> setOf(PublicAction.STOP, PublicAction.SNOOZE)
    else -> setOf(PublicAction.SNOOZE)
}

private fun toUi(state: PublicStationState?, request: Request?): PublicStationUi {
    if (state == null) return PublicStationUi.Disconnected
    return when (state.mode) {
        PublicMode.AMBIENT -> PublicStationUi.Ambient(
            readiness = state.readiness,
            batteryPercent = state.batteryPercent,
            externalPower = state.externalPower,
            nextAlarmUtcMs = state.nextAlarmUtcMs,
            notice = noticeAfterRing(request),
        )

        PublicMode.RINGING -> {
            val ringing = requireNotNull(state.ringing)
            val own = request?.takeIf { it.token == ringing.token }
            PublicStationUi.Ringing(
                token = ringing.token,
                allowedActions = ringing.allowedActions,
                snoozeSec = ringing.snoozeSec,
                pending = own?.takeIf { it.phase == RequestPhase.SENT }?.action,
                blocked = blockedActions(own, ringing.token),
                notice = own?.let(::noticeWhileRinging),
            )
        }

        PublicMode.SNOOZED -> PublicStationUi.Snoozed(
            untilUtcMs = requireNotNull(state.snoozedUntilUtcMs),
            // The new time on the screen already confirms the snooze.
            notice = noticeAfterRing(request)?.takeIf { it != PublicNotice.STOPPED },
        )
    }
}

private fun noticeWhileRinging(request: Request): PublicNotice? = when (request.result) {
    null -> null
    PublicActionResult.APPLIED, PublicActionResult.APPLIED_PARTIAL_DELIVERY ->
        PublicNotice.NOT_CONFIRMED.takeIf { request.phase == RequestPhase.SETTLED }

    PublicActionResult.STALE -> PublicNotice.ALREADY_ENDED
    PublicActionResult.AUTH_REQUIRED -> PublicNotice.UNLOCK_REQUIRED
    PublicActionResult.FAILED -> PublicNotice.FAILED
}

private fun noticeAfterRing(request: Request?): PublicNotice? = when (request?.result) {
    PublicActionResult.APPLIED -> PublicNotice.STOPPED.takeIf { request.action == PublicAction.STOP }
    PublicActionResult.APPLIED_PARTIAL_DELIVERY -> PublicNotice.OTHER_STATION_MAY_RING
    PublicActionResult.STALE -> PublicNotice.ALREADY_ENDED
    PublicActionResult.AUTH_REQUIRED, PublicActionResult.FAILED, null -> null
}
