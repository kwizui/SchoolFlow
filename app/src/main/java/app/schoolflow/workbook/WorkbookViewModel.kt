package app.schoolflow.workbook

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.schoolflow.data.DiaryAccountEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class WorkbookViewModel @Inject constructor(
    private val repository: WorkbookRepository
) : ViewModel() {

    private val _lessonState = MutableStateFlow(WorkbookLessonUiState())
    val lessonState: StateFlow<WorkbookLessonUiState> = _lessonState.asStateFlow()

    private val _gradeWork = MutableStateFlow<WorkbookWorkDetail?>(null)
    val gradeWork: StateFlow<WorkbookWorkDetail?> = _gradeWork.asStateFlow()

    private val _gradeWorkLoading = MutableStateFlow(false)
    val gradeWorkLoading: StateFlow<Boolean> = _gradeWorkLoading.asStateFlow()

    private val _subjectsState = MutableStateFlow(WorkbookSubjectsUiState())
    val subjectsState: StateFlow<WorkbookSubjectsUiState> = _subjectsState.asStateFlow()

    private val _subjectWorksState = MutableStateFlow(WorkbookSubjectWorksUiState())
    val subjectWorksState: StateFlow<WorkbookSubjectWorksUiState> = _subjectWorksState.asStateFlow()

    private val _viewerState = MutableStateFlow(WorkbookWorkViewerUiState())
    val viewerState: StateFlow<WorkbookWorkViewerUiState> = _viewerState.asStateFlow()

    private var boundKey: String = ""
    private var subjectsOwner: String = "local"
    private var subjectsAccount: DiaryAccountEntity? = null
    private var subjectsSeq = 0L
    private var subjectsJob: Job? = null
    private var subjectWorksSeq = 0L
    private var subjectWorksJob: Job? = null
    private var previewJobs = mutableMapOf<Long, Job>()
    private var viewerSeq = 0L
    private var viewerJob: Job? = null

    fun bindLesson(
        ownerKey: String,
        account: DiaryAccountEntity?,
        lessonScheduleItemId: Long?,
        localLessonId: String = ""
    ) {
        val eligibleAccount = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val nextKey = "$ownerKey|${account?.id.orEmpty()}|$localLessonId|${lessonScheduleItemId ?: 0L}"
        if (nextKey == boundKey) return
        boundKey = nextKey
        if (!eligibleAccount || account == null || (lessonScheduleItemId == null && localLessonId.isBlank())) {
            _lessonState.value = WorkbookLessonUiState(lessonScheduleItemId = lessonScheduleItemId, canAttach = false)
            return
        }
        val initialEligible = lessonScheduleItemId != null && lessonScheduleItemId > 0L
        _lessonState.value = WorkbookLessonUiState(
            lessonScheduleItemId = lessonScheduleItemId,
            loading = true,
            canAttach = initialEligible
        )
        viewModelScope.launch {
            val resolvedId = (lessonScheduleItemId?.takeIf { it > 0L })
                ?: if (localLessonId.isNotBlank()) repository.resolveLessonScheduleItemId(ownerKey, account.id, localLessonId) else null
            if (boundKey != nextKey) return@launch
            if (resolvedId == null || resolvedId <= 0L) {
                _lessonState.value = WorkbookLessonUiState(lessonScheduleItemId = null, loading = false, canAttach = false)
                return@launch
            }
            val cached = repository.getCachedWorkForLesson(account.id, resolvedId)
            val draft = repository.getDraft(ownerKey, account.id, resolvedId)
            if (boundKey != nextKey) return@launch
            _lessonState.update {
                it.copy(lessonScheduleItemId = resolvedId, canAttach = true, workDetail = cached, draft = draft, loading = cached == null)
            }
            val fresh = try {
                repository.loadWorkForLesson(account, resolvedId, forceRefresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                cached
            }
            if (boundKey != nextKey) return@launch
            _lessonState.update {
                it.copy(workDetail = fresh ?: it.workDetail, loading = false)
            }
        }
    }

    fun addFiles(ownerKey: String, account: DiaryAccountEntity, lessonScheduleItemId: Long, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val res = repository.addDraftUris(ownerKey, account.id, lessonScheduleItemId, uris)
            res.onSuccess { draft ->
                _lessonState.update {
                    it.copy(draft = draft, uploadPhase = WorkbookUploadPhase.IDLE, message = null, isError = false)
                }
            }.onFailure { err ->
                _lessonState.update {
                    it.copy(message = err.message ?: "Не удалось добавить файл.", isError = true)
                }
            }
        }
    }

    fun removeDraftFile(ownerKey: String, account: DiaryAccountEntity, lessonScheduleItemId: Long, localId: String) {
        viewModelScope.launch {
            val next = repository.removeDraftFile(ownerKey, account.id, lessonScheduleItemId, localId)
            _lessonState.update { it.copy(draft = next, message = null, isError = false) }
        }
    }

    fun setVariant(ownerKey: String, account: DiaryAccountEntity, lessonScheduleItemId: Long, variant: Int?) {
        viewModelScope.launch {
            val next = repository.updateDraftVariant(ownerKey, account.id, lessonScheduleItemId, variant)
            _lessonState.update { it.copy(draft = next) }
        }
    }

    fun submitDraft(ownerKey: String, account: DiaryAccountEntity, lessonScheduleItemId: Long) {
        if (_lessonState.value.uploadPhase in setOf(WorkbookUploadPhase.PREPARING, WorkbookUploadPhase.UPLOADING)) return
        viewModelScope.launch {
            val res = repository.submitDraft(ownerKey, account, lessonScheduleItemId) { phase, current, total ->
                _lessonState.update {
                    it.copy(
                        uploadPhase = phase,
                        uploadProgressCurrent = current,
                        uploadProgressTotal = total,
                        message = null,
                        isError = false
                    )
                }
            }
            res.onSuccess { fresh ->
                _lessonState.update {
                    it.copy(
                        draft = null,
                        workDetail = fresh ?: it.workDetail,
                        uploadPhase = WorkbookUploadPhase.SENT,
                        message = "Работа отправлена",
                        isError = false
                    )
                }
            }.onFailure { err ->
                _lessonState.update {
                    it.copy(
                        message = err.message ?: "Не удалось отправить работу.",
                        isError = it.uploadPhase != WorkbookUploadPhase.OFFLINE_SAVED
                    )
                }
            }
        }
    }

    fun clearMessage() {
        _lessonState.update { it.copy(message = null, isError = false) }
    }

    fun loadWorkForGrade(account: DiaryAccountEntity?, lessonScheduleItemId: Long?, markId: Long?) {
        if (account == null || account.isSyntheticDemo || account.providerId != "mesh" ||
            ((lessonScheduleItemId == null || lessonScheduleItemId <= 0L) && (markId == null || markId <= 0L))
        ) {
            _gradeWork.value = null
            _gradeWorkLoading.value = false
            return
        }
        _gradeWork.value = null
        _gradeWorkLoading.value = true
        viewModelScope.launch {
            val found = try {
                repository.findWorkForGrade(account, lessonScheduleItemId, markId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            _gradeWork.value = found?.takeIf { it.hasDisplayableContent }
            _gradeWorkLoading.value = false
        }
    }

    suspend fun downloadFile(account: DiaryAccountEntity, file: WorkbookFile): Result<File> =
        repository.downloadWorkFile(account, file)

    suspend fun downloadFile(ownerKey: String, account: DiaryAccountEntity, file: WorkbookFile): Result<File> =
        repository.downloadWorkFile(ownerKey, account, file)

    fun bindSubjects(ownerKey: String, account: DiaryAccountEntity?) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val changed = subjectsOwner != ownerKey || subjectsAccount?.id != account?.id
        subjectsOwner = ownerKey
        subjectsAccount = account
        if (!eligible || account == null) {
            subjectsSeq++
            subjectsJob?.cancel()
            _subjectsState.value = WorkbookSubjectsUiState(canLoad = false)
            return
        }
        if (changed || _subjectsState.value.subjects.isEmpty()) {
            loadSubjects(forceRefresh = false)
        }
    }

    fun refreshSubjects() = loadSubjects(forceRefresh = true)

    private fun loadSubjects(forceRefresh: Boolean) {
        val acc = subjectsAccount ?: return
        val owner = subjectsOwner
        val seq = ++subjectsSeq
        subjectsJob?.cancel()
        subjectsJob = viewModelScope.launch {
            val (cachedSubjects, cachedPeriods) = repository.loadCachedSubjects(owner, acc.id)
            if (seq != subjectsSeq) return@launch
            if (cachedSubjects.isNotEmpty()) {
                _subjectsState.update {
                    it.copy(
                        canLoad = true,
                        subjects = cachedSubjects,
                        loading = false,
                        refreshing = true,
                        errorKind = WorkbookErrorKind.NONE,
                        errorMessage = null
                    )
                }
            } else {
                _subjectsState.update {
                    it.copy(canLoad = true, loading = true, refreshing = false, errorKind = WorkbookErrorKind.NONE, errorMessage = null)
                }
            }
            val res = repository.loadSubjects(owner, acc, forceRefresh)
            if (seq != subjectsSeq) return@launch
            _subjectsState.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    offlineFallback = res.offlineFallback,
                    subjects = res.subjects,
                    errorKind = res.errorKind,
                    errorMessage = res.errorMessage
                )
            }
            if (res.periods.isNotEmpty() || cachedPeriods.isNotEmpty()) {
                _subjectWorksState.update { st ->
                    if (st.periods.isEmpty()) st.copy(periods = res.periods.ifEmpty { cachedPeriods }) else st
                }
            }
        }
    }

    fun bindSubjectWorks(ownerKey: String, account: DiaryAccountEntity?, subjectId: Long, subjectName: String) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh" && subjectId > 0L
        subjectsOwner = ownerKey
        subjectsAccount = account
        if (!eligible || account == null) {
            subjectWorksSeq++
            subjectWorksJob?.cancel()
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            _subjectWorksState.value = WorkbookSubjectWorksUiState(subjectId = subjectId, subjectName = subjectName, canLoad = false)
            return
        }
        val prev = _subjectWorksState.value
        val changed = prev.subjectId != subjectId || prev.works.isEmpty()
        if (changed) {
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            _subjectWorksState.value = WorkbookSubjectWorksUiState(
                subjectId = subjectId,
                subjectName = subjectName,
                canLoad = true,
                loading = true
            )
            loadSubjectWorksInternal(ownerKey, account, subjectId, subjectName, periodId = null, forceRefresh = false)
        }
    }

    fun selectSubjectPeriod(periodId: String) {
        val acc = subjectsAccount ?: return
        val st = _subjectWorksState.value
        if (st.selectedPeriodId == periodId) return
        loadSubjectWorksInternal(subjectsOwner, acc, st.subjectId, st.subjectName, periodId = periodId, forceRefresh = false)
    }

    fun refreshSubjectWorks() {
        val acc = subjectsAccount ?: return
        val st = _subjectWorksState.value
        loadSubjectWorksInternal(subjectsOwner, acc, st.subjectId, st.subjectName, periodId = st.selectedPeriodId, forceRefresh = true)
    }

    private fun defaultAcademicRange(today: LocalDate = LocalDate.now()): Pair<String, String> {
        val startYear = if (today.monthValue >= 9) today.year else today.year - 1
        return "${startYear}-09-01" to "${startYear + 1}-06-30"
    }

    private fun loadSubjectWorksInternal(
        ownerKey: String,
        account: DiaryAccountEntity,
        subjectId: Long,
        subjectName: String,
        periodId: String?,
        forceRefresh: Boolean
    ) {
        val seq = ++subjectWorksSeq
        subjectWorksJob?.cancel()
        subjectWorksJob = viewModelScope.launch {
            val (_, cachedPeriods) = repository.loadCachedSubjects(ownerKey, account.id)
            val periods = if (cachedPeriods.isNotEmpty()) cachedPeriods else {
                runCatching { repository.loadSubjects(ownerKey, account, forceRefresh = false).periods }.getOrDefault(emptyList())
            }
            if (seq != subjectWorksSeq) return@launch
            val today = LocalDate.now()
            val selectedPeriod = periodId?.let { id -> periods.firstOrNull { it.id == id } }
                ?: periods.firstOrNull { p ->
                    val s = runCatching { LocalDate.parse(p.startDate.take(10)) }.getOrNull()
                    val e = runCatching { LocalDate.parse(p.endDate.take(10)) }.getOrNull()
                    s != null && e != null && !today.isBefore(s) && !today.isAfter(e)
                }
                ?: periods.lastOrNull()

            val (startDate, endDate) = if (selectedPeriod != null &&
                selectedPeriod.startDate.isNotBlank() && selectedPeriod.endDate.isNotBlank()
            ) {
                selectedPeriod.startDate.take(10) to selectedPeriod.endDate.take(10)
            } else {
                defaultAcademicRange(today)
            }
            val periodKey = selectedPeriod?.id ?: "year_${startDate}_$endDate"
            val cachedWorks = repository.loadCachedSubjectWorks(ownerKey, account.id, subjectId, periodKey)
            if (seq != subjectWorksSeq) return@launch

            _subjectWorksState.update {
                it.copy(
                    subjectId = subjectId,
                    subjectName = subjectName,
                    canLoad = true,
                    periods = periods,
                    selectedPeriodId = selectedPeriod?.id,
                    works = cachedWorks ?: it.works.takeIf { _ -> it.subjectId == subjectId }.orEmpty(),
                    loading = cachedWorks == null,
                    refreshing = cachedWorks != null,
                    errorKind = WorkbookErrorKind.NONE,
                    errorMessage = null
                )
            }

            val res = repository.loadSubjectWorks(
                ownerKey = ownerKey,
                account = account,
                subjectId = subjectId,
                periodKey = periodKey,
                startDate = startDate,
                endDate = endDate,
                forceRefresh = forceRefresh
            )
            if (seq != subjectWorksSeq) return@launch
            _subjectWorksState.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    offlineFallback = res.offlineFallback,
                    works = res.works,
                    errorKind = res.errorKind,
                    errorMessage = res.errorMessage
                )
            }

            // Lazily enrich each work with cached/fetched real page attachments (bounded concurrency via repository Semaphore).
            res.works.take(24).forEach { summary ->
                if (summary.lessonScheduleItemId > 0L) {
                    ensurePreviewForWork(ownerKey, account, summary)
                }
            }
        }
    }

    private fun ensurePreviewForWork(
        ownerKey: String,
        account: DiaryAccountEntity,
        summary: WorkbookWorkSummary
    ) {
        val lessonId = summary.lessonScheduleItemId
        if (previewJobs[lessonId]?.isActive == true) return
        previewJobs[lessonId] = viewModelScope.launch {
            val detail = repository.loadWorkDetailForPreview(account, lessonId, summary.workType) ?: return@launch
            _subjectWorksState.update { st ->
                st.copy(detailsByLessonId = st.detailsByLessonId + (lessonId to detail))
            }
            val images = detail.workFiles.filter { it.isImage && it.fileLink.isNotBlank() }.take(3)
            if (images.isEmpty()) return@launch
            val paths = mutableListOf<String>()
            for (img in images) {
                val res = repository.downloadWorkFile(ownerKey, account, img)
                res.getOrNull()?.let { paths += it.absolutePath }
            }
            if (paths.isNotEmpty()) {
                _subjectWorksState.update { st ->
                    st.copy(previewFilesByLessonId = st.previewFilesByLessonId + (lessonId to paths))
                }
            }
        }
    }

    fun openWorkViewer(
        ownerKey: String,
        account: DiaryAccountEntity?,
        lessonScheduleItemId: Long,
        workType: WorkbookWorkType
    ) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh" && lessonScheduleItemId > 0L
        if (!eligible || account == null) {
            viewerSeq++
            viewerJob?.cancel()
            _viewerState.value = WorkbookWorkViewerUiState(
                lessonScheduleItemId = lessonScheduleItemId,
                workType = workType,
                errorKind = WorkbookErrorKind.NO_PROFILE,
                errorMessage = "Подключите аккаунт МЭШ для просмотра работы."
            )
            return
        }
        val seq = ++viewerSeq
        viewerJob?.cancel()
        _viewerState.value = WorkbookWorkViewerUiState(
            lessonScheduleItemId = lessonScheduleItemId,
            workType = workType,
            loading = true
        )
        viewerJob = viewModelScope.launch {
            val cached = repository.getCachedWorkForLesson(account.id, lessonScheduleItemId)
            if (seq != viewerSeq) return@launch
            if (cached != null) {
                _viewerState.update { it.copy(detail = cached, loading = false) }
            }
            val fresh = try {
                repository.loadWorkForLesson(account, lessonScheduleItemId, workType, forceRefresh = cached == null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (seq != viewerSeq) return@launch
            _viewerState.update {
                it.copy(
                    loading = false,
                    detail = fresh ?: it.detail,
                    errorKind = if (fresh == null && it.detail == null) WorkbookErrorKind.NETWORK_ERROR else WorkbookErrorKind.NONE,
                    errorMessage = if (fresh == null && it.detail == null) "Не удалось загрузить электронную работу." else null
                )
            }
        }
    }
}
