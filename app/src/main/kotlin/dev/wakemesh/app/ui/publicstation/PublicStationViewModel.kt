package dev.wakemesh.app.ui.publicstation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.wakemesh.app.client.PublicStationClient

/** Keeps a delivery warning and a request in flight across rotation. Nothing is written to saved state. */
class PublicStationViewModel(client: PublicStationClient) : ViewModel() {
    val holder = PublicStationHolder(client, viewModelScope)
}
