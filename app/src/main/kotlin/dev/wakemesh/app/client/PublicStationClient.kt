package dev.wakemesh.app.client

import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicStationState
import kotlinx.coroutines.flow.StateFlow

/** The only Core surface available to locked screens. A null state means Core is not connected. */
interface PublicStationClient {
    val state: StateFlow<PublicStationState?>

    suspend fun stop(token: String): PublicActionResult

    suspend fun snooze(token: String): PublicActionResult
}
