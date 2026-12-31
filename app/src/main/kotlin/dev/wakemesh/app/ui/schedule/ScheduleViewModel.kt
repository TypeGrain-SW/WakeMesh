package dev.wakemesh.app.ui.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow

/** Keeps a draft across rotation, in memory only, and only while the session stays the same. */
class ScheduleViewModel(sessions: StateFlow<PrivateScheduleSession?>) : ViewModel() {
    val holder = ScheduleHolder(sessions, viewModelScope)
}
