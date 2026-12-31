package dev.wakemesh.app.client

import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.runtime.core.PublicSnapshot
import kotlinx.coroutines.flow.StateFlow

/** The only Core surface available to locked screens. A null state means Core is not connected. */
interface PublicStationClient {
    val state: StateFlow<PublicSnapshot?>

    suspend fun stop(token: String): PublicActionResult

    suspend fun snooze(token: String): PublicActionResult
}
