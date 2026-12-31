package dev.wakemesh.app.ui.schedule

import dev.wakemesh.runtime.core.EditResult
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ScheduleUi {
    /** No session: nothing private may be on the screen. */
    data object Locked : ScheduleUi

    data object Loading : ScheduleUi

    data class Alarms(
        val snapshot: ScheduleSnapshot,
        val isBusy: Boolean = false,
        /** Why the last skip was refused. */
        val error: EditResult? = null,
    ) : ScheduleUi

    data class Editing(
        val draft: AlarmDraft,
        val snapshot: ScheduleSnapshot,
        /** Empty until the first attempt to save. */
        val errors: Set<DraftError>,
        val isSaving: Boolean,
        val saveError: EditResult?,
        val confirmation: EditorConfirmation?,
    ) : ScheduleUi
}

/** A question over the editor. */
enum class EditorConfirmation { DISCARD, DELETE }

private data class Editor(
    val session: PrivateScheduleSession,
    val original: AlarmDraft,
    val draft: AlarmDraft = original,
    val showErrors: Boolean = false,
    val isSaving: Boolean = false,
    val saveError: EditResult? = null,
    val confirmation: EditorConfirmation? = null,
)

private data class ListState(val session: PrivateScheduleSession, val isBusy: Boolean, val error: EditResult?)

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
    private val list = MutableStateFlow<ListState?>(null)
    private var editJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val ui: StateFlow<ScheduleUi> = sessions
        .flatMapLatest { session ->
            if (session == null) {
                flowOf(ScheduleUi.Locked)
            } else {
                combine(session.schedule, editor, list) { snapshot, edit, shown ->
                    toUi(snapshot, edit?.takeIf { it.session === session }, shown?.takeIf { it.session === session })
                }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, ScheduleUi.Locked)

    init {
        scope.launch {
            sessions.collectLatest { session ->
                if (editor.value?.session !== session) editor.value = null
                if (list.value?.session !== session) list.value = null
                if (editor.value == null && list.value == null) editJob?.cancel()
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

    fun change(transform: (AlarmDraft) -> AlarmDraft) {
        updateEditor { if (it.isSaving) it else it.copy(draft = transform(it.draft), saveError = null) }
        sessions.value?.touch()
    }

    /** Closes at once when nothing would be lost, otherwise asks. */
    fun close() {
        val current = currentEditor() ?: return
        if (current.isSaving) return
        if (current.draft == current.original) editor.value = null else ask(EditorConfirmation.DISCARD)
    }

    fun discard() {
        if (currentEditor()?.isSaving == false) editor.value = null
    }

    fun keepEditing() = updateEditor { it.copy(confirmation = null) }

    fun askToDelete() {
        if (currentEditor()?.draft?.alarmId != null) ask(EditorConfirmation.DELETE)
    }

    fun save() {
        val current = currentEditor() ?: return
        if (current.isSaving) return
        val snapshot = current.session.schedule.value ?: return
        if (errorsOf(current.draft, snapshot).isNotEmpty()) {
            updateEditor { it.copy(showErrors = true) }
            return
        }
        run(current) { it.save(current.draft.normalized()) }
    }

    /** A one-shot that has already rung cannot move to a later time, but the same values may become a new alarm. */
    fun saveAsNew() {
        updateEditor { if (it.isSaving) it else it.copy(draft = it.draft.copy(alarmId = null, baseRevision = null)) }
        save()
    }

    fun delete() {
        val current = currentEditor() ?: return
        val alarmId = current.draft.alarmId ?: return
        if (current.isSaving) return
        run(current) { it.delete(alarmId, current.draft.baseRevision ?: 0) }
    }

    fun setSkipped(alarmId: String, date: LocalDate, skipped: Boolean) {
        val session = sessions.value ?: return
        val before = list.value
        if (before?.session === session && before.isBusy) return
        val busy = ListState(session, isBusy = true, error = null)
        if (!list.compareAndSet(before, busy)) return
        editJob = scope.launch {
            val result = call { session.setSkipped(alarmId, date, skipped) }
            list.compareAndSet(busy, ListState(session, isBusy = false, error = result.takeIf { it != EditResult.SAVED }))
        }
    }

    /** The editor closes only after Core has accepted the change. */
    private fun run(current: Editor, action: suspend (PrivateScheduleSession) -> EditResult) {
        val saving = current.copy(isSaving = true, showErrors = true, saveError = null, confirmation = null)
        if (!editor.compareAndSet(current, saving)) return
        list.value = null
        editJob = scope.launch {
            val result = call { action(current.session) }
            val next = if (result == EditResult.SAVED) null else saving.copy(isSaving = false, saveError = result)
            editor.compareAndSet(saving, next)
        }
    }

    private suspend fun call(action: suspend () -> EditResult): EditResult = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The screen stays as it was and shows the failure.
        EditResult.FAILED
    }

    private fun open(session: PrivateScheduleSession, draft: AlarmDraft) {
        editor.compareAndSet(null, Editor(session, draft))
    }

    private fun ask(question: EditorConfirmation) =
        updateEditor { if (it.isSaving) it else it.copy(confirmation = question) }

    private fun currentEditor(): Editor? = editor.value?.takeIf { it.session === sessions.value }

    private fun updateEditor(transform: (Editor) -> Editor) {
        if (currentEditor() == null) return
        editor.update { it?.let(transform) }
    }

    private fun toUi(snapshot: ScheduleSnapshot?, edit: Editor?, shown: ListState?): ScheduleUi = when {
        snapshot == null -> ScheduleUi.Loading
        edit == null -> ScheduleUi.Alarms(snapshot, shown?.isBusy == true, shown?.error)
        else -> ScheduleUi.Editing(
            draft = edit.draft,
            snapshot = snapshot,
            errors = if (edit.showErrors) errorsOf(edit.draft, snapshot) else emptySet(),
            isSaving = edit.isSaving,
            saveError = edit.saveError,
            confirmation = edit.confirmation,
        )
    }

    private fun errorsOf(draft: AlarmDraft, snapshot: ScheduleSnapshot): Set<DraftError> = validateDraft(
        draft = draft,
        stationIds = snapshot.stations.mapTo(mutableSetOf()) { it.deviceId },
        now = ZonedDateTime.ofInstant(clock.instant(), draft.zone ?: snapshot.zone),
    )
}
