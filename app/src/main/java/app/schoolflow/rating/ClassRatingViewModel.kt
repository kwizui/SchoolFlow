package app.schoolflow.rating

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.schoolflow.ai.AiPreferences
import app.schoolflow.data.DiaryAccountEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ClassRatingViewModel @Inject constructor(
    private val repository: ClassRatingRepository,
    private val aiPreferences: AiPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(ClassRatingUiState())
    val uiState: StateFlow<ClassRatingUiState> = _uiState.asStateFlow()

    private var activeAccount: DiaryAccountEntity? = null
    private var activeOwnerKey: String = "local"
    private var ratingRequestId = 0L
    private var namedRequestId = 0L
    private var isNamedBoardActive = true
    private var cachedIdentities: Map<String, ResolvedClassmateIdentity> = emptyMap()
    private var activeSubjectIdentities: Map<String, ResolvedClassmateIdentity> = emptyMap()
    private var hiddenSlotIds: Set<String> = emptySet()
    private var revealedHiddenSlotIds: Set<String> = emptySet()
    private var cachedBaseStats: NamedRatingStats = NamedRatingStats()

    fun bind(ownerKey: String, account: DiaryAccountEntity?) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val accountChanged = activeAccount?.id != account?.id || activeOwnerKey != ownerKey
        activeOwnerKey = ownerKey
        activeAccount = account
        if (accountChanged || !eligible) {
            ratingRequestId++
            namedRequestId++
            cachedIdentities = emptyMap()
            activeSubjectIdentities = emptyMap()
            hiddenSlotIds = emptySet()
            revealedHiddenSlotIds = emptySet()
            cachedBaseStats = NamedRatingStats()
        }

        _uiState.update { previous ->
            val state = if (accountChanged || !eligible) ClassRatingUiState() else previous
            state.copy(
                activeAccountId = account?.id,
                canFetchMesh = eligible
            )
        }
        viewModelScope.launch {
            val signedIn = aiPreferences.snapshot().account.signedIn
            if (activeOwnerKey != ownerKey || activeAccount?.id != account?.id) return@launch
            _uiState.update { it.copy(isSignedIntoSkullFlow = signedIn) }
        }
        if (eligible && (accountChanged || _uiState.value.snapshot == null)) {
            loadCurrent(forceRefresh = false)
        }
    }

    fun onBoardChanged(isNamed: Boolean) {
        isNamedBoardActive = true
        val snap = _uiState.value.snapshot
        if (snap != null) {
            reprojectNamed(snap, _uiState.value.periodMode, _uiState.value.optInEntries, _uiState.value.myProfileName, _uiState.value.myAvatarUrl)
            ensureNamedResolved(forceRefresh = false)
        }
    }

    fun selectPeriod(mode: RatingPeriodMode) {
        if (_uiState.value.periodMode == mode) return
        changeFilter { it.copy(periodMode = mode) }
    }

    fun selectSubject(subjectId: Long?) {
        if (_uiState.value.selectedSubjectId == subjectId) return
        changeFilter { it.copy(selectedSubjectId = subjectId) }
    }

    private fun changeFilter(updateFilter: (ClassRatingUiState) -> ClassRatingUiState) {
        if (!_uiState.value.canFetchMesh) return
        namedRequestId++
        activeSubjectIdentities = emptyMap()
        _uiState.update {
            updateFilter(it).copy(
                snapshot = null,
                displayRows = emptyList(),
                namedRows = emptyList(),
                namedResolving = false,
                namedErrorMessage = null,
                optInEntries = emptyList(),
                optInOnlyEntries = emptyList(),
                loading = true,
                refreshing = false,
                offlineFallback = false,
                errorMessage = null
            )
        }
        loadCurrent(forceRefresh = false)
    }

    fun refresh() {
        loadCurrent(forceRefresh = true)
    }

    fun refreshNamed() {
        val snap = _uiState.value.snapshot
        if (snap == null) {
            loadCurrent(forceRefresh = true)
            return
        }
        ensureNamedResolved(forceRefresh = true)
    }

    fun clearOptInMessage() {
        _uiState.update { it.copy(optInMessage = null, hiddenMessage = null) }
    }

    fun setHiddenSelf(hidden: Boolean) {
        val account = activeAccount ?: return
        val snap = _uiState.value.snapshot ?: return
        val owner = activeOwnerKey
        _uiState.update { it.copy(hiddenBusy = true, hiddenMessage = null) }
        viewModelScope.launch {
            val res = repository.setHiddenSelf(owner, account, snap.classScopeHash, hidden)
            res.onSuccess { (hiddenState, _) ->
                _uiState.update {
                    it.copy(
                        hiddenBusy = false,
                        hiddenState = hiddenState,
                        optIn = if (hiddenState.enabled) ClassRatingOptInState(enabled = false) else it.optIn,
                        hiddenMessage = if (hiddenState.enabled) {
                            "Вы скрыты из рейтинга у других пользователей."
                        } else {
                            "Скрытие в рейтинге отключено."
                        }
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        hiddenBusy = false,
                        hiddenMessage = err.message ?: "Не удалось обновить настройку видимости."
                    )
                }
            }
        }
    }

    private fun effectiveNamedIdentities(): Map<String, ResolvedClassmateIdentity> =
        cachedIdentities + activeSubjectIdentities

    private fun reprojectNamed(
        snapshot: ClassRatingSnapshot?,
        period: RatingPeriodMode,
        optInEntries: List<OptInRatingEntry>,
        myName: String,
        myAvatar: String
    ) {
        val projection = if (snapshot != null) {
            ClassmateIdentityCorrelator.buildNamedProjection(
                members = snapshot.members,
                periodMode = period,
                identitiesBySlot = effectiveNamedIdentities(),
                optInEntries = optInEntries,
                baseStats = cachedBaseStats,
                myDisplayName = myName,
                myAvatarUrl = myAvatar,
                hiddenSlotIds = hiddenSlotIds,
                revealedHiddenSlotIds = revealedHiddenSlotIds
            )
        } else {
            ClassmateIdentityCorrelator.NamedProjection(
                rows = emptyList(),
                optInOnlyEntries = ClassRatingGrouper.sortOptInEntries(optInEntries),
                stats = cachedBaseStats
            )
        }
        _uiState.update {
            it.copy(
                namedRows = projection.rows,
                optInOnlyEntries = projection.optInOnlyEntries,
                namedStats = projection.stats
            )
        }
    }

    private fun ensureNamedResolved(forceRefresh: Boolean) {
        val account = activeAccount ?: return
        if (account.isSyntheticDemo || account.providerId != "mesh") return
        val snap = _uiState.value.snapshot ?: return
        val owner = activeOwnerKey
        val period = _uiState.value.periodMode
        val reqId = ++namedRequestId
        val myName = _uiState.value.myProfileName.ifBlank { account.displayName }
        val myAvatar = _uiState.value.myAvatarUrl

        _uiState.update { it.copy(namedResolving = true, namedErrorMessage = null) }
        viewModelScope.launch {
            try {
                val res = repository.resolveNamedRating(
                    ownerKey = owner,
                    account = account,
                    snapshot = snap,
                    myDisplayName = myName,
                    forceRefresh = forceRefresh
                )
                if (reqId != namedRequestId) return@launch
                // Keep only CONFIRMED/HIGH across subjects; keep INFERRED/subject-scoped separate.
                hiddenSlotIds = res.hiddenSlotIds
                revealedHiddenSlotIds = res.revealedHiddenSlotIds
                val reusable = res.identitiesBySlot.filterValues { entry ->
                    entry.source != IdentitySource.UNRESOLVED &&
                        entry.source != IdentitySource.HIDDEN &&
                        entry.confidence in setOf(IdentityConfidence.CONFIRMED, IdentityConfidence.HIGH)
                }
                cachedIdentities = (cachedIdentities - hiddenSlotIds) + reusable
                activeSubjectIdentities = res.identitiesBySlot
                cachedBaseStats = res.stats
                val activeSnap = res.refreshedSnapshot ?: _uiState.value.snapshot ?: snap
                val projection = ClassmateIdentityCorrelator.buildNamedProjection(
                    members = activeSnap.members,
                    periodMode = period,
                    identitiesBySlot = effectiveNamedIdentities(),
                    optInEntries = _uiState.value.optInEntries,
                    baseStats = res.stats,
                    myDisplayName = myName,
                    myAvatarUrl = myAvatar,
                    hiddenSlotIds = hiddenSlotIds,
                    revealedHiddenSlotIds = revealedHiddenSlotIds
                )
                val (anonRows, anonGrouped) = if (res.refreshedSnapshot != null) {
                    ClassRatingGrouper.buildDisplayRows(
                        members = res.refreshedSnapshot.members,
                        periodMode = period,
                        fallbackMyRank = res.refreshedSnapshot.myRankPlace,
                        myDisplayName = myName,
                        myAvatarUrl = myAvatar
                    )
                } else {
                    _uiState.value.displayRows to _uiState.value.isAnonymousGrouped
                }
                _uiState.update {
                    it.copy(
                        snapshot = activeSnap,
                        displayRows = anonRows,
                        isAnonymousGrouped = anonGrouped,
                        namedRows = projection.rows,
                        optInOnlyEntries = projection.optInOnlyEntries,
                        namedStats = projection.stats,
                        hiddenState = res.hiddenState,
                        namedResolving = false,
                        namedErrorMessage = res.errorMessage
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (reqId != namedRequestId) return@launch
                _uiState.update {
                    it.copy(
                        namedResolving = false,
                        namedErrorMessage = "Не удалось сопоставить имена одноклассников."
                    )
                }
            }
        }
    }

    private fun loadCurrent(forceRefresh: Boolean) {
        val account = activeAccount ?: return
        if (account.isSyntheticDemo || account.providerId != "mesh") return
        val owner = activeOwnerKey
        val subjectId = _uiState.value.selectedSubjectId
        val period = _uiState.value.periodMode
        val requestId = ++ratingRequestId

        viewModelScope.launch {
            try {
                val cached = repository.loadCachedOnly(owner, account.id, subjectId, period)
                if (requestId != ratingRequestId) return@launch
                if (cached.resolvedIdentities.isNotEmpty()) {
                    cachedIdentities = (cachedIdentities + cached.resolvedIdentities) - cached.hiddenSlotIds
                }
                hiddenSlotIds = cached.hiddenSlotIds
                revealedHiddenSlotIds = cached.revealedHiddenSlotIds
                if (cached.snapshot != null) {
                    val myName = _uiState.value.myProfileName.ifBlank { account.displayName }
                    val myAvatar = _uiState.value.myAvatarUrl
                    val (rows, grouped) = ClassRatingGrouper.buildDisplayRows(
                        members = cached.snapshot.members,
                        periodMode = period,
                        fallbackMyRank = cached.snapshot.myRankPlace,
                        myDisplayName = myName,
                        myAvatarUrl = myAvatar
                    )
                    val namedProj = ClassmateIdentityCorrelator.buildNamedProjection(
                        members = cached.snapshot.members,
                        periodMode = period,
                        identitiesBySlot = cachedIdentities,
                        optInEntries = cached.optInEntries,
                        baseStats = cachedBaseStats,
                        myDisplayName = myName,
                        myAvatarUrl = myAvatar,
                        hiddenSlotIds = hiddenSlotIds,
                        revealedHiddenSlotIds = revealedHiddenSlotIds
                    )
                    _uiState.update {
                        it.copy(
                            snapshot = cached.snapshot,
                            displayRows = rows,
                            isAnonymousGrouped = grouped,
                            namedRows = namedProj.rows,
                            optInOnlyEntries = namedProj.optInOnlyEntries,
                            namedStats = namedProj.stats,
                            subjects = cached.subjects.ifEmpty { it.subjects },
                            optIn = cached.optIn,
                            optInEntries = cached.optInEntries,
                            hiddenState = cached.hiddenState,
                            loading = false,
                            refreshing = true,
                            errorMessage = null
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            loading = true,
                            refreshing = false,
                            errorMessage = null
                        )
                    }
                }

                val result = repository.loadRating(
                    ownerKey = owner,
                    account = account,
                    subjectId = subjectId,
                    period = period,
                    forceRefresh = forceRefresh
                )
                val signedIn = aiPreferences.snapshot().account.signedIn
                if (requestId != ratingRequestId) return@launch
                if (result.resolvedIdentities.isNotEmpty()) {
                    cachedIdentities = (cachedIdentities + result.resolvedIdentities) - result.hiddenSlotIds
                }
                hiddenSlotIds = result.hiddenSlotIds
                revealedHiddenSlotIds = result.revealedHiddenSlotIds
                val myName = result.myDisplayName.ifBlank { _uiState.value.myProfileName }.ifBlank { account.displayName }
                val myAvatar = result.myAvatarUrl.ifBlank { _uiState.value.myAvatarUrl }
                val snap = result.snapshot
                val (rows, grouped) = if (snap != null) {
                    ClassRatingGrouper.buildDisplayRows(
                        members = snap.members,
                        periodMode = period,
                        fallbackMyRank = snap.myRankPlace,
                        myDisplayName = myName,
                        myAvatarUrl = myAvatar
                    )
                } else {
                    emptyList<ClassRatingRow>() to true
                }
                val namedProj = if (snap != null) {
                    ClassmateIdentityCorrelator.buildNamedProjection(
                        members = snap.members,
                        periodMode = period,
                        identitiesBySlot = cachedIdentities,
                        optInEntries = result.optInEntries,
                        baseStats = cachedBaseStats,
                        myDisplayName = myName,
                        myAvatarUrl = myAvatar,
                        hiddenSlotIds = hiddenSlotIds,
                        revealedHiddenSlotIds = revealedHiddenSlotIds
                    )
                } else {
                    ClassmateIdentityCorrelator.NamedProjection(
                        rows = emptyList(),
                        optInOnlyEntries = ClassRatingGrouper.sortOptInEntries(result.optInEntries),
                        stats = cachedBaseStats
                    )
                }
                _uiState.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offlineFallback = result.offlineFallback,
                        errorMessage = result.errorMessage,
                        snapshot = snap,
                        displayRows = rows,
                        isAnonymousGrouped = grouped,
                        namedRows = namedProj.rows,
                        optInOnlyEntries = namedProj.optInOnlyEntries,
                        namedStats = namedProj.stats,
                        subjects = result.subjects,
                        optIn = result.optIn,
                        optInEntries = result.optInEntries,
                        hiddenState = result.hiddenState,
                        myProfileName = myName,
                        myAvatarUrl = myAvatar,
                        isSignedIntoSkullFlow = signedIn
                    )
                }
                if (isNamedBoardActive && snap != null) {
                    ensureNamedResolved(forceRefresh = forceRefresh)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (requestId != ratingRequestId) return@launch
                _uiState.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offlineFallback = it.snapshot != null,
                        errorMessage = if (it.snapshot == null) "Не удалось загрузить рейтинг класса." else null
                    )
                }
            }
        }
    }

    fun enableOptIn(displayName: String) {
        val account = activeAccount ?: return
        val snap = _uiState.value.snapshot ?: run {
            _uiState.update { it.copy(optInMessage = "Сначала дождитесь загрузки рейтинга МЭШ.") }
            return
        }
        val owner = activeOwnerKey
        _uiState.update { it.copy(optInBusy = true, optInMessage = null) }
        viewModelScope.launch {
            val res = repository.enableOptIn(
                ownerKey = owner,
                accountId = account.id,
                snapshot = snap,
                displayName = displayName,
                avatarUrl = _uiState.value.myAvatarUrl
            )
            res.onSuccess { (optIn, entries) ->
                _uiState.update {
                    it.copy(
                        optInBusy = false,
                        optIn = optIn,
                        optInEntries = entries,
                        optInMessage = "Вы отображаетесь в списке SchoolFlow."
                    )
                }
                reprojectNamed(_uiState.value.snapshot, _uiState.value.periodMode, entries, _uiState.value.myProfileName, _uiState.value.myAvatarUrl)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        optInBusy = false,
                        optInMessage = err.message ?: "Не удалось обновить карточку SchoolFlow."
                    )
                }
            }
        }
    }

    fun disableOptIn() {
        val owner = activeOwnerKey
        _uiState.update { it.copy(optInBusy = true, optInMessage = null) }
        viewModelScope.launch {
            val res = repository.disableOptIn(owner)
            res.onSuccess { off ->
                _uiState.update {
                    it.copy(
                        optInBusy = false,
                        optIn = off,
                        optInEntries = emptyList(),
                        optInMessage = "Карточка SchoolFlow удалена с сервера."
                    )
                }
                reprojectNamed(_uiState.value.snapshot, _uiState.value.periodMode, emptyList(), _uiState.value.myProfileName, _uiState.value.myAvatarUrl)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        optInBusy = false,
                        optInMessage = err.message ?: "Не удалось удалить карточку SchoolFlow."
                    )
                }
            }
        }
    }
}
