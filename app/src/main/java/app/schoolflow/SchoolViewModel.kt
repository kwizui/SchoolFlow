package app.schoolflow

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.schoolflow.data.InterfacePreferences
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolRepository
import app.schoolflow.data.SetupSession
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.styledSubject
import app.schoolflow.data.withRecentSubject
import app.schoolflow.domain.BackupBundle
import app.schoolflow.domain.InvalidData
import app.schoolflow.domain.ScheduleDraft
import app.schoolflow.domain.SetupStep
import app.schoolflow.domain.newScheduleDraft
import app.schoolflow.ui.issueText
import app.schoolflow.widget.BackgroundUpdates
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetAiProposal
import app.schoolflow.widget.WidgetApplyResult
import app.schoolflow.widget.WidgetConfigurationEngine
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetLibrary
import app.schoolflow.widget.WidgetPreferences
import app.schoolflow.widget.WidgetStyleFormat
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject

data class Notice(val message: String, val undo: (() -> Unit)? = null, val isError: Boolean = false)

@HiltViewModel
class SchoolViewModel @Inject constructor(
    private val repository: SchoolRepository,
    private val interfacePreferences: InterfacePreferences,
    private val background: BackgroundUpdates,
    private val widgetPreferences: WidgetPreferences,
    internal val widgetEngine: WidgetConfigurationEngine,
    internal val styledWidgetRenderer: StyledWidgetRenderer
) : ViewModel() {
    val data = repository.data.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private val messages = Channel<Notice>(Channel.UNLIMITED)
    val notices = messages.receiveAsFlow()
    private val error = MutableStateFlow<String?>(null)
    val formError = error.asStateFlow()
    private val setupState = MutableStateFlow<SetupSession?>(null)
    internal val setup = setupState.asStateFlow()
    private val setupWrites = Channel<SetupSession>(Channel.CONFLATED)
    private val setupSaving = MutableStateFlow(false)
    internal val savingSetup = setupSaving.asStateFlow()

    init {
        viewModelScope.launch {
            setupState.value = interfacePreferences.readSetup()
            for (state in setupWrites) {
                try { interfacePreferences.writeSetup(state) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { messages.send(Notice(copyText(R.string.setup_draft_save_failed))) }
            }
        }
    }

    fun clearError() { error.value = null }

    fun postNotice(message: String) {
        viewModelScope.launch { messages.send(Notice(message)) }
    }

    fun edit(success: String? = null, undo: (() -> Unit)? = null, complete: () -> Unit = {},
             failed: () -> Unit = {}, change: (SchoolData) -> SchoolData) = perform(failed) {
        repository.edit(change)
        complete()
        if (success != null) messages.send(Notice(success, undo))
        refreshBackground(force = true)
    }

    internal fun editHomework(success: String? = null, undo: (() -> Unit)? = null, complete: () -> Unit = {},
                              failed: () -> Unit = {}, change: (SchoolData) -> SchoolData) = perform(failed) {
        repository.editHomework(change)
        complete()
        if (success != null) messages.send(Notice(success, undo))
        refreshBackground(force = true)
    }

    fun toggleHomeworkDone(homeworkId: String, done: Boolean) {
        viewModelScope.launch {
            try {
                repository.setHomeworkDone(homeworkId, done)
                refreshBackground(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                messages.send(Notice(copyText(R.string.copy_operatsiya_ne_vypolnena_poprobuyte_esche_raz), isError = true))
            }
        }
    }

    internal fun deleteLocalSubject(subjectId: String, complete: () -> Unit) = perform {
        repository.deleteLocalSubject(subjectId)
        complete()
        messages.send(Notice(copyText(R.string.copy_predmet_udalen)))
        refreshBackground(force = true)
    }

    internal fun chooseSubject(name: String, chosen: (String) -> Unit, failed: () -> Unit = {}) {
        var selectedName = name
        edit(complete = { chosen(selectedName) }, failed = failed) { state ->
            val existing = SubjectCatalog.existing(state.subjects, name)
            val selected = existing ?: styledSubject(name)
            selectedName = selected.name
            state.copy(
                subjects = if (existing == null) state.subjects + selected else state.subjects,
                config = state.config.withRecentSubject(selected.id)
            )
        }
    }

    private fun updateSetup(change: (SetupSession) -> SetupSession) {
        val current = setupState.value ?: return
        val next = change(current)
        if (next == current) return
        setupState.value = next
        setupWrites.trySend(next)
    }

    internal fun dismissWelcome() = updateSetup { it.copy(welcomeDismissed = true) }

    internal fun openSetup(today: LocalDate) {
        val current = data.value ?: return
        clearError()
        updateSetup { state ->
            state.copy(welcomeDismissed = true, draft = state.draft?.copy(open = true) ?: current.newScheduleDraft(today))
        }
    }

    internal fun updateDraft(change: (ScheduleDraft) -> ScheduleDraft) {
        if (setupSaving.value) return
        clearError()
        updateSetup { state -> state.copy(draft = state.draft?.let(change)) }
    }

    internal fun saveSetup(complete: () -> Unit) {
        val draft = setupState.value?.draft ?: return
        if (setupSaving.value || !draft.validThrough(SetupStep.REVIEW)) return
        setupSaving.value = true
        edit(success = copyText(R.string.setup_saved), complete = {
            updateSetup { it.copy(welcomeDismissed = true, draft = null) }
            setupSaving.value = false
            complete()
        }, failed = { setupSaving.value = false }, change = draft::applyTo)
    }

    private var widgetEditorSeed: app.schoolflow.widget.WidgetPreset? = null
    internal fun seedWidgetEditor(value: app.schoolflow.widget.WidgetPreset) { widgetEditorSeed = value }
    internal fun takeWidgetEditorSeed() = widgetEditorSeed.also { widgetEditorSeed = null }

    internal val widgets = widgetEngine.libraryFlow.stateIn<WidgetLibrary?>(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    internal val hasWidgetBackup = widgetEngine.hasBackupFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    internal fun changeWidgets(change: (WidgetLibrary) -> WidgetLibrary) = perform {
        widgetEngine.editLibraryAndRefresh(saveBackup = true, transform = change)
    }

    internal suspend fun applyAiWidgetProposal(
        proposal: WidgetAiProposal,
        userPromptHint: String,
        targetInstanceId: Int?,
        targetKind: WidgetKind?,
        applyToAll: Boolean,
        onStage: (String) -> Unit = {}
    ): WidgetApplyResult = widgetEngine.applyAiProposal(
        proposal = proposal,
        userPromptHint = userPromptHint,
        targetInstanceId = targetInstanceId,
        targetKind = targetKind,
        applyToAll = applyToAll,
        onStage = onStage
    )

    internal suspend fun restorePreviousWidgets(onStage: (String) -> Unit = {}): WidgetApplyResult =
        widgetEngine.restorePrevious(onStage)

    internal suspend fun resetWidgetsToDefaults(
        targetInstanceId: Int?,
        targetKind: WidgetKind?,
        resetAll: Boolean,
        onStage: (String) -> Unit = {}
    ): WidgetApplyResult = widgetEngine.resetToDefaults(targetInstanceId, targetKind, resetAll, onStage)

    private var lastResumeRefreshMs: Long = 0L

    fun refreshBackground(force: Boolean = false) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (!force && lastResumeRefreshMs > 0L && (nowMs - lastResumeRefreshMs) < 15_000L) {
            return
        }
        lastResumeRefreshMs = nowMs
        viewModelScope.launch { runCatching { background.refresh(force = force) } }
    }
    fun export(resolver: ContentResolver, uri: Uri) = perform {
        val snapshotWidgets = widgets.value ?: widgetPreferences.snapshot()
        val preparedWidgets = widgetPreferences.migrate(repository.config(), snapshotWidgets)
        repository.export(resolver, uri, preparedWidgets)
        messages.send(Notice(copyText(R.string.copy_dannye_sohraneny_v_json)))
    }

    internal fun readBackup(resolver: ContentResolver, uri: Uri, ready: (BackupBundle) -> Unit) = perform {
        ready(repository.readBackupBundle(resolver, uri))
    }

    internal fun restore(bundle: BackupBundle, done: () -> Unit) = perform {
        repository.restore(bundle.data)
        if (bundle.widgets != null) widgetPreferences.edit { WidgetStyleFormat.sanitize(bundle.widgets) }
        done()
        messages.send(Notice(copyText(R.string.copy_dannye_vosstanovleny)))
        refreshBackground(force = true)
    }

    fun erase(done: () -> Unit) = perform {
        repository.erase()
        widgetPreferences.edit { WidgetLibrary() }
        updateSetup { it.copy(draft = null) }
        done()
        messages.send(Notice(copyText(R.string.copy_vse_dannye_udaleny)))
        refreshBackground(force = true)
    }

    private fun perform(failed: () -> Unit = {}, action: suspend () -> Unit) {
        clearError()
        suspend fun report(message: String) {
            error.value = message
            failed()
            messages.send(Notice(message, isError = true))
        }
        viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: app.schoolflow.domain.MeshReadOnly) { report(e.message.orEmpty()) }
            catch (e: InvalidData) { report(issueText(e.issue, data.value?.config?.sessionKind ?: SessionKind.LESSONS)) }
            catch (_: Exception) { report(copyText(R.string.copy_operatsiya_ne_vypolnena_poprobuyte_esche_raz)) }
        }
    }
}
