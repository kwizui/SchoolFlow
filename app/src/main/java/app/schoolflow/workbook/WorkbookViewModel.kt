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
    private var lessonJob: Job? = null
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
        localLessonId: String = "",
        forceRefresh: Boolean = false
    ) {
        val eligibleAccount = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val nextKey = "$ownerKey|${account?.id.orEmpty()}|$localLessonId|${lessonScheduleItemId ?: 0L}"
        // Same lesson re-opened: skip only when its work is already loaded or a load is running.
        // A work that never loaded (error/offline) is requested again on every reopen.
        val current = _lessonState.value
        val needsRetry = current.canAttach && current.workDetail == null && !current.loading
        if (!forceRefresh && nextKey == boundKey && !needsRetry) return
        boundKey = nextKey
        lessonJob?.cancel()
        if (!eligibleAccount || account == null || (lessonScheduleItemId == null && localLessonId.isBlank())) {
            _lessonState.value = WorkbookLessonUiState(
                lessonScheduleItemId = lessonScheduleItemId,
                canAttach = false,
                loadPhase = WorkbookLoadPhase.EMPTY
            )
            return
        }
        val initialEligible = lessonScheduleItemId != null && lessonScheduleItemId > 0L
        _lessonState.value = WorkbookLessonUiState(
            lessonScheduleItemId = lessonScheduleItemId,
            loading = true,
            canAttach = initialEligible,
            workDetail = if (forceRefresh && current.lessonScheduleItemId == lessonScheduleItemId) current.workDetail else null,
            draft = if (forceRefresh && current.lessonScheduleItemId == lessonScheduleItemId) current.draft else null,
            loadPhase = WorkbookLoadPhase.LOADING
        )
        lessonJob = viewModelScope.launch {
            val resolvedId = (lessonScheduleItemId?.takeIf { it > 0L })
                ?: if (localLessonId.isNotBlank()) repository.resolveLessonScheduleItemId(ownerKey, account.id, localLessonId) else null
            if (boundKey != nextKey) return@launch
            if (resolvedId == null || resolvedId <= 0L) {
                _lessonState.value = WorkbookLessonUiState(
                    lessonScheduleItemId = null,
                    loading = false,
                    canAttach = false,
                    loadPhase = WorkbookLoadPhase.EMPTY
                )
                return@launch
            }
            val cached = repository.getCachedWorkForLesson(account.id, resolvedId)
            val draft = repository.getDraft(ownerKey, account.id, resolvedId)
            if (boundKey != nextKey) return@launch
            _lessonState.update {
                it.copy(
                    lessonScheduleItemId = resolvedId,
                    canAttach = true,
                    workDetail = cached ?: it.workDetail,
                    draft = draft,
                    loadPhase = if (cached != null) WorkbookLoadPhase.SUCCESS else WorkbookLoadPhase.LOADING,
                    loading = cached == null || forceRefresh
                )
            }
            val outcome = repository.loadWorkResult(account, resolvedId, forceRefresh = forceRefresh)
            if (boundKey != nextKey) return@launch
            _lessonState.update { st ->
                when (outcome) {
                    is WorkLoadOutcome.Success -> st.copy(
                        workDetail = outcome.detail,
                        loading = false,
                        loadPhase = WorkbookLoadPhase.SUCCESS,
                        loadError = if (outcome.stale) "МЭШ недоступен — показана сохранённая копия." else null
                    )
                    WorkLoadOutcome.Empty -> st.copy(
                        loading = false,
                        loadPhase = if (st.workDetail != null) WorkbookLoadPhase.SUCCESS else WorkbookLoadPhase.EMPTY,
                        loadError = null
                    )
                    is WorkLoadOutcome.Error -> st.copy(
                        loading = false,
                        loadPhase = if (st.workDetail != null) WorkbookLoadPhase.SUCCESS else WorkbookLoadPhase.ERROR,
                        loadError = outcome.message
                    )
                }
            }
        }
    }

    fun retryLesson(
        ownerKey: String,
        account: DiaryAccountEntity?,
        lessonScheduleItemId: Long?,
        localLessonId: String = ""
    ) {
        bindLesson(ownerKey, account, lessonScheduleItemId, localLessonId, forceRefresh = true)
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
        } else {
            // Same subject re-opened: previews whose detail/pages failed earlier are requested again
            // (single-flight guarded, bounded by the first 24 works).
            prev.works.take(24).forEach { summary ->
                if (summary.lessonScheduleItemId > 0L && prev.previewFilesByLessonId[summary.lessonScheduleItemId].isNullOrEmpty()) {
                    ensurePreviewForWork(ownerKey, account, summary)
                }
            }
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

    /** Весь учебный год: дефолтный сентябрь–июнь, расширенный границами периодов МЭШ этого года. */
    private fun wholeYearRange(periods: List<WorkbookPeriod>, today: LocalDate): Pair<String, String> {
        val (defStart, defEnd) = defaultAcademicRange(today)
        val startYear = defStart.take(4).toInt()
        val windowStart = "$startYear-08-01"
        val windowEnd = "${startYear + 1}-08-31"
        val inYear = periods.filter {
            val s = it.startDate.take(10)
            val e = it.endDate.take(10)
            s.length == 10 && e.length == 10 && s >= windowStart && e <= windowEnd
        }
        val start = (inYear.map { it.startDate.take(10) } + defStart).min()
        val end = (inYear.map { it.endDate.take(10) } + defEnd).max()
        return start to end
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
            // Электронные тетради идут подряд за весь учебный год, без деления на четверти.
            val (startDate, endDate) = wholeYearRange(periods, today)
            val periodKey = "year_${startDate}_$endDate"
            val cachedWorks = repository.loadCachedSubjectWorks(ownerKey, account.id, subjectId, periodKey)
            if (seq != subjectWorksSeq) return@launch

            _subjectWorksState.update {
                it.copy(
                    subjectId = subjectId,
                    subjectName = subjectName,
                    canLoad = true,
                    periods = emptyList(),
                    selectedPeriodId = null,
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
        workType: WorkbookWorkType,
        forceRefresh: Boolean = false
    ) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh" && lessonScheduleItemId > 0L
        if (!eligible || account == null) {
            viewerSeq++
            viewerJob?.cancel()
            _viewerState.value = WorkbookWorkViewerUiState(
                lessonScheduleItemId = lessonScheduleItemId,
                workType = workType,
                phase = WorkbookLoadPhase.ERROR,
                errorKind = WorkbookErrorKind.NO_PROFILE,
                errorMessage = "Подключите аккаунт МЭШ для просмотра работы."
            )
            return
        }
        val seq = ++viewerSeq
        viewerJob?.cancel()
        val sameWork = _viewerState.value.let { it.lessonScheduleItemId == lessonScheduleItemId && it.workType == workType }
        _viewerState.value = WorkbookWorkViewerUiState(
            lessonScheduleItemId = lessonScheduleItemId,
            workType = workType,
            loading = true,
            phase = WorkbookLoadPhase.LOADING,
            // keep what is already on screen while a manual retry / refresh is running
            detail = if (sameWork) _viewerState.value.detail else null
        )
        viewerJob = viewModelScope.launch {
            val cached = repository.getCachedWorkForLesson(account.id, lessonScheduleItemId)
            if (seq != viewerSeq) return@launch
            if (cached != null) {
                _viewerState.update { it.copy(detail = cached, phase = WorkbookLoadPhase.SUCCESS) }
            }
            // Every (re)open triggers a request: a fresh cache hit is answered locally, anything else hits the
            // network (single-flight + bounded exponential backoff live in the repository).
            val outcome = repository.loadWorkResult(account, lessonScheduleItemId, workType, forceRefresh = forceRefresh)
            if (seq != viewerSeq) return@launch
            _viewerState.update { st ->
                when (outcome) {
                    is WorkLoadOutcome.Success -> st.copy(
                        loading = false,
                        phase = WorkbookLoadPhase.SUCCESS,
                        stale = outcome.stale,
                        detail = outcome.detail,
                        errorKind = WorkbookErrorKind.NONE,
                        errorMessage = null
                    )
                    WorkLoadOutcome.Empty -> st.copy(
                        loading = false,
                        phase = WorkbookLoadPhase.EMPTY,
                        stale = false,
                        detail = null,
                        errorKind = WorkbookErrorKind.NONE,
                        errorMessage = null
                    )
                    is WorkLoadOutcome.Error -> st.copy(
                        loading = false,
                        // Previously loaded data is never thrown away because of a temporary failure.
                        phase = if (st.detail != null) WorkbookLoadPhase.SUCCESS else WorkbookLoadPhase.ERROR,
                        stale = st.detail != null,
                        errorKind = outcome.kind,
                        errorMessage = outcome.message
                    )
                }
            }
        }
    }
}