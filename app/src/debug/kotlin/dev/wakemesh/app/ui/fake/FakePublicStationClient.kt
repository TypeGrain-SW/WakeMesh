package dev.wakemesh.app.ui.fake

import dev.wakemesh.app.client.PublicStationClient
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.domain.publicapi.PublicStationState
import dev.wakemesh.runtime.core.PublicSnapshot
import kotlinx.coroutines.flow.MutableStateFlow

/** Debug only. Behaves like a Core that answers at once with [result]. */
class FakePublicStationClient(
    initial: PublicStationState?,
    var result: PublicActionResult = PublicActionResult.APPLIED,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) : PublicStationClient {
    override val state = MutableStateFlow(initial?.let { PublicSnapshot(it, otherStationMayRing = false) })

    override suspend fun stop(token: String): PublicActionResult = apply(token) { ambientState() }

    override suspend fun snooze(token: String): PublicActionResult = apply(token) {
        ambientState().copy(mode = PublicMode.SNOOZED, snoozedUntilUtcMs = nowUtcMs() + it.snoozeSec * 1_000L)
    }

    private fun apply(token: String, next: (PublicRinging) -> PublicStationState): PublicActionResult {
        val ringing = state.value?.station?.ringing?.takeIf { it.token == token } ?: return PublicActionResult.STALE
        if (result == PublicActionResult.APPLIED || result == PublicActionResult.APPLIED_PARTIAL_DELIVERY) {
            state.value = PublicSnapshot(next(ringing), result == PublicActionResult.APPLIED_PARTIAL_DELIVERY)
        }
        return result
    }
}

fun ambientState(readiness: PublicReadiness = PublicReadiness.READY) =
    PublicStationState(PublicMode.AMBIENT, readiness, batteryPercent = 80, externalPower = true)

fun ringingState(
    token: String = "fake-token",
    actions: Set<PublicAction> = PublicAction.entries.toSet(),
    snoozeSec: Int = 600,
) = ambientState().copy(mode = PublicMode.RINGING, ringing = PublicRinging(token, actions, snoozeSec))
