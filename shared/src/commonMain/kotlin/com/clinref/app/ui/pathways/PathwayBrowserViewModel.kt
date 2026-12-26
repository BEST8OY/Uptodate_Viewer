package com.clinref.app.ui.pathways

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.clinref.app.domain.pathways.PathwaySummaryItem
import com.clinref.app.domain.pathways.PathwayTocSpecialty
import com.clinref.app.repository.PathwayRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PathwayBrowserUiState(
    val isLoading: Boolean = true,
    val isAvailable: Boolean = true,
    val specialties: List<PathwayTocSpecialty> = emptyList(),
    val expandedSpecialtyIds: Set<Int> = emptySet(),
    val searchQuery: String = "",
    val searchResults: List<PathwaySummaryItem> = emptyList(),
    val error: String? = null
)

class PathwayBrowserViewModel(
    private val pathwayRepository: PathwayRepository,
    private val searchDebounceMs: Long = 300L
) : ViewModel() {

    private val _uiState = MutableStateFlow(PathwayBrowserUiState())
    val uiState: StateFlow<PathwayBrowserUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null
    private var searchJob: Job? = null

    init {
        load()
    }

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                if (!pathwayRepository.isAvailable()) {
                    _uiState.value = PathwayBrowserUiState(
                        isLoading = false,
                        isAvailable = false
                    )
                    return@launch
                }
                _uiState.value = _uiState.value.copy(isLoading = true, isAvailable = true, error = null)
                val specialties = pathwayRepository.getTocSpecialties()
                val all = pathwayRepository.getCanonicalPathways()
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    specialties = specialties,
                    searchResults = all,
                    expandedSpecialtyIds = emptySet(),
                    error = null
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.message ?: "Failed to load pathways"
                )
            }
        }
    }

    fun toggleSpecialty(specialtyId: Int) {
        val current = _uiState.value.expandedSpecialtyIds
        val updated = if (specialtyId in current) current - specialtyId else current + specialtyId
        _uiState.value = _uiState.value.copy(expandedSpecialtyIds = updated)
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            try {
                if (query.isNotBlank() && searchDebounceMs > 0L) {
                    delay(searchDebounceMs)
                }
                val results = pathwayRepository.searchPathways(query)
                if (_uiState.value.searchQuery == query) {
                    _uiState.value = _uiState.value.copy(searchResults = results, error = null)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (_uiState.value.searchQuery == query) {
                    _uiState.value = _uiState.value.copy(error = e.message ?: "Failed to search pathways")
                }
            }
        }
    }
}
