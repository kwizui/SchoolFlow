package app.schoolflow.meals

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
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class MealsViewModel @Inject constructor(
    private val repository: MealsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(MealsUiState())
    val uiState: StateFlow<MealsUiState> = _uiState.asStateFlow()

    private var activeOwner: String = "local"
    private var activeAccount: DiaryAccountEntity? = null
    private var requestSeq = 0L
    private var menuSeq = 0L
    private var snapshotJob: Job? = null
    private var menuJob: Job? = null
    private var ordersRangeJob: Job? = null
    private var holidayEpochs: Set<Long> = emptySet()

    fun bind(ownerKey: String, account: DiaryAccountEntity?, holidayEpochDays: Set<Long> = emptySet()) {
        holidayEpochs = holidayEpochDays
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val changed = activeOwner != ownerKey || activeAccount?.id != account?.id
        activeOwner = ownerKey
        activeAccount = account
        if (!eligible || account == null) {
            requestSeq++
            menuSeq++
            snapshotJob?.cancel()
            menuJob?.cancel()
            ordersRangeJob?.cancel()
            _uiState.value = MealsUiState(canLoad = false)
            return
        }
        if (changed || _uiState.value.snapshot == null) {
            load(forceRefresh = false)
            if (_uiState.value.section == MealsSection.CANTEEN) {
                loadMenu(_uiState.value.selectedDate, _uiState.value.selectedMenuKind, forceRefresh = false)
            }
        }
    }

    fun refresh() {
        load(forceRefresh = true)
        if (_uiState.value.section == MealsSection.CANTEEN) {
            loadMenu(_uiState.value.selectedDate, _uiState.value.selectedMenuKind, forceRefresh = true)
        }
    }

    fun selectSection(section: MealsSection) {
        _uiState.update { it.copy(section = section) }
        if (section == MealsSection.CANTEEN) {
            val st = _uiState.value
            loadMenu(st.selectedDate, st.selectedMenuKind, forceRefresh = false)
        }
    }

    fun selectDate(date: LocalDate) {
        val iso = date.toString()
        if (_uiState.value.selectedDateIso == iso) return
        _uiState.update { it.copy(selectedDateIso = iso) }
        val acc = activeAccount ?: return
        val owner = activeOwner
        if (_uiState.value.section == MealsSection.CANTEEN) {
            loadMenu(date, _uiState.value.selectedMenuKind, forceRefresh = false)
        } else {
            ordersRangeJob?.cancel()
            ordersRangeJob = viewModelScope.launch {
                val updated = runCatching { repository.ensureOrdersForDate(owner, acc, date) }.getOrNull()
                if (updated != null && activeAccount?.id == acc.id && activeOwner == owner) {
                    _uiState.update { it.copy(snapshot = updated) }
                }
            }
        }
    }

    fun selectMenuKind(kind: MealMenuKind) {
        if (_uiState.value.selectedMenuKind == kind && _uiState.value.dayMenu?.menuKind == kind) return
        _uiState.update { it.copy(selectedMenuKind = kind) }
        loadMenu(_uiState.value.selectedDate, kind, forceRefresh = false)
    }

    fun retryMenu() {
        val st = _uiState.value
        loadMenu(st.selectedDate, st.selectedMenuKind, forceRefresh = true)
    }

    fun selectFilter(filter: TransactionsFilter) {
        _uiState.update { it.copy(txFilter = filter) }
    }

    fun selectCard(cardId: String) {
        _uiState.update { it.copy(selectedCardId = cardId) }
    }

    private fun load(forceRefresh: Boolean) {
        val acc = activeAccount ?: return
        val owner = activeOwner
        val seq = ++requestSeq
        snapshotJob?.cancel()
        snapshotJob = viewModelScope.launch {
            try {
                val cached = repository.loadCached(owner, acc.id)
                if (seq != requestSeq) return@launch
                if (cached != null) {
                    _uiState.update {
                        it.copy(
                            canLoad = true,
                            snapshot = cached,
                            selectedCardId = it.selectedCardId ?: cached.cards.firstOrNull()?.id,
                            loading = false,
                            refreshing = true,
                            errorKind = MealsErrorKind.NONE,
                            errorMessage = null
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            canLoad = true,
                            loading = true,
                            refreshing = false,
                            errorKind = MealsErrorKind.NONE,
                            errorMessage = null
                        )
                    }
                }

                val res = repository.load(owner, acc, forceRefresh)
                if (seq != requestSeq) return@launch
                _uiState.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offlineFallback = res.offlineFallback,
                        errorKind = res.errorKind,
                        errorMessage = res.errorMessage,
                        snapshot = res.snapshot,
                        selectedCardId = it.selectedCardId ?: res.snapshot?.cards?.firstOrNull()?.id
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (seq != requestSeq) return@launch
                _uiState.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offlineFallback = it.snapshot != null,
                        errorKind = MealsErrorKind.NETWORK_ERROR,
                        errorMessage = if (it.snapshot == null) "Не удалось загрузить данные о питании." else null
                    )
                }
            }
        }
    }

    private fun loadMenu(date: LocalDate, kind: MealMenuKind, forceRefresh: Boolean) {
        val acc = activeAccount ?: return
        val owner = activeOwner
        val dateIso = date.toString()
        val isHoliday = date.toEpochDay() in holidayEpochs
        val seq = ++menuSeq
        menuJob?.cancel()
        menuJob = viewModelScope.launch {
            try {
                val cached = repository.loadCachedMenu(owner, acc.id, dateIso, kind)
                if (seq != menuSeq) return@launch
                if (cached != null) {
                    _uiState.update { it.copy(dayMenu = cached, menuLoading = forceRefresh) }
                } else {
                    _uiState.update { it.copy(dayMenu = null, menuLoading = true) }
                }
                val fresh = repository.loadDayMenu(
                    ownerKey = owner,
                    account = acc,
                    date = date,
                    menuKind = kind,
                    isHoliday = isHoliday,
                    forceRefresh = forceRefresh
                )
                if (seq != menuSeq) return@launch
                _uiState.update { it.copy(dayMenu = fresh, menuLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (seq != menuSeq) return@launch
                _uiState.update {
                    it.copy(
                        menuLoading = false,
                        dayMenu = it.dayMenu ?: MealsDayMenu(
                            dateIso = dateIso,
                            menuKind = kind,
                            status = MealsMenuStatus.NETWORK_ERROR,
                            fetchedAtMs = System.currentTimeMillis(),
                            diagnosticMessage = "Не удалось загрузить меню столовой."
                        )
                    )
                }
            }
        }
    }
}
