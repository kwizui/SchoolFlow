package app.schoolflow.olympiads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
class OlympiadsViewModel @Inject constructor(
    private val repository: OlympiadsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(OlympiadsUiState())
    val uiState: StateFlow<OlympiadsUiState> = _uiState.asStateFlow()

    private var activeOwner: String = "local"
    private var activeAccount: DiaryAccountEntity? = null
    private var requestSeq = 0L

    fun bind(ownerKey: String, account: DiaryAccountEntity?) {
        val eligible = account != null && !account.isSyntheticDemo && account.providerId == "mesh"
        val changed = activeOwner != ownerKey || activeAccount?.id != account?.id
        activeOwner = ownerKey
        activeAccount = account
        if (!eligible || account == null) {
            requestSeq++
            _uiState.value = OlympiadsUiState(canLoad = false)
            return
        }
        if (changed || _uiState.value.snapshot == null) {
            load(forceRefresh = false)
        }
    }

    fun refresh() = load(forceRefresh = true)

    fun selectFilter(filter: OlympiadsFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun selectItem(item: OlympiadItem?) {
        _uiState.update { it.copy(selectedItem = item) }
    }

    private fun load(forceRefresh: Boolean) {
        val acc = activeAccount ?: return
        val owner = activeOwner
        val seq = ++requestSeq
        viewModelScope.launch {
            try {
                val cached = repository.loadCached(owner, acc.id)
                if (seq != requestSeq) return@launch
                if (cached != null) {
                    _uiState.update { it.copy(canLoad = true, snapshot = cached, loading = false, refreshing = true, errorMessage = null) }
                } else {
                    _uiState.update { it.copy(canLoad = true, loading = true, refreshing = false, errorMessage = null) }
                }
                val res = repository.load(owner, acc, forceRefresh)
                if (seq != requestSeq) return@launch
                _uiState.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        offlineFallback = res.offlineFallback,
                        errorMessage = res.errorMessage,
                        snapshot = res.snapshot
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
                        errorMessage = if (it.snapshot == null) "Не удалось загрузить список олимпиад." else null
                    )
                }
            }
        }
    }
}
