package dev.wakemesh.app.ui.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.ZonedDateTime

sealed interface ScheduleUi {
    /** No session: nothing private may be on the screen. */
    data object Locked : ScheduleUi

    data object Loading : ScheduleUi

    data class Alarms(val snapshot: ScheduleSnapshot) : ScheduleUi

    data class Editing(
        val draft: AlarmDraft,
        val snapshot: ScheduleSnapshot,
        /** Empty until the first attempt to save. */
        val errors: Set<DraftError>,
        val isSaving: Boolean,
        val saveError: SaveResult?,
        val isConfirmingDiscard: Boolean,
    ) : ScheduleUi
}

private data class Editor(
    val session: PrivateScheduleSession,
    val original: AlarmDraft,
    val draft: AlarmDraft = original,
    val showErrors: Boolean = false,
    val isSaving: Boolean = false,
    val saveError: SaveResult? = null,
    val isConfirmingDiscard: Boolean = false,
)

/**
 * Lives exactly as long as the unlocked session in [sessions]. When the session disappears or is
 * replaced, the draft and a save in progress are dropped. Drafts are never written to saved state.
 */
class ScheduleHolder(
    private val sessions: StateFlow<PrivateScheduleSession?>,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val editor = MutableStateFlow<Editor?>(null)
    private var saveJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val ui: StateFlow<ScheduleUi> = sessions
        .flatMapLatest { session ->
            if (session == null) {
                flowOf(ScheduleUi.Locked)
            } else {
                combine(session.schedule, editor) { snapshot, edit -> toUi(snapshot, edit?.takeIf { it.session === session }) }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, ScheduleUi.Locked)

    init {
        scope.launch {
            sessions.collectLatest { session ->
                if (editor.value?.session !== session) {
                    saveJob?.cancel()
                    editor.value = null
                }
            }
        }
    }

    fun create() {
        val session = sessions.value ?: return
        val stations = session.schedule.value?.stations ?: return
        open(session, AlarmDraft(targets = stations.associate { it.deviceId to 0 }))
    }

    fun edit(alarmId: String) {
        val session = sessions.value ?: return
        val item = session.schedule.value?.alarms?.find { it.draft.alarmId == alarmId } ?: return
        open(session, item.draft)
    }

    fun change(transform: (AlarmDraft) -> AlarmDraft) = updateEditor {
        if (it.isSaving) it else it.copy(draft = transform(it.draft), saveError = null)
    }

    /** Closes at once when nothing would be lost, otherwise asks. */
    fun close() {
        val current = currentEditor() ?: return
        if (current.isSaving) return
        if (current.draft == current.original) editor.value = null else updateEditor { it.copy(isConfirmingDiscard = true) }
    }

    fun discard() {
        if (currentEditor()?.isSaving == false) editor.value = null
    }

    fun keepEditing() = updateEditor { it.copy(isConfirmingDiscard = false) }

    fun save() {
        val current = currentEditor() ?: return
        if (current.isSaving) return
        val snapshot = current.session.schedule.value ?: return
        if (errorsOf(current.draft, snapshot).isNotEmpty()) {
            updateEditor { it.copy(showErrors = true) }
            return
        }
        val saving = current.copy(isSaving = true, showErrors = true, saveError = null)
        if (!editor.compareAndSet(current, saving)) return
        saveJob = scope.launch {
            val result = callSave(current.session, current.draft.normalized())
            val next = if (result == SaveResult.SAVED) null else saving.copy(isSaving = false, saveError = result)
            editor.compareAndSet(saving, next)
        }
    }

    private suspend fun callSave(session: PrivateScheduleSession, draft: AlarmDraft): SaveResult = try {
        session.save(draft)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The editor stays open with the draft and shows the failure.
        SaveResult.FAILED
    }

    private fun open(session: PrivateScheduleSession, draft: AlarmDraft) {
        editor.compareAndSet(null, Editor(session, draft))
    }

    private fun currentEditor(): Editor? = editor.value?.takeIf { it.session === sessions.value }

    private fun updateEditor(transform: (Editor) -> Editor) {
        if (currentEditor() == null) return
        editor.update { it?.let(transform) }
    }

    private fun toUi(snapshot: ScheduleSnapshot?, edit: Editor?): ScheduleUi = when {
        snapshot == null -> ScheduleUi.Loading
        edit == null -> ScheduleUi.Alarms(snapshot)
        else -> ScheduleUi.Editing(
            draft = edit.draft,
            snapshot = snapshot,
            errors = if (edit.showErrors) errorsOf(edit.draft, snapshot) else emptySet(),
            isSaving = edit.isSaving,
            saveError = edit.saveError,
            isConfirmingDiscard = edit.isConfirmingDiscard,
        )
    }

    private fun errorsOf(draft: AlarmDraft, snapshot: ScheduleSnapshot): Set<DraftError> = validateDraft(
        draft = draft,
        stationIds = snapshot.stations.mapTo(mutableSetOf()) { it.deviceId },
        now = ZonedDateTime.ofInstant(clock.instant(), snapshot.zone),
    )
}
