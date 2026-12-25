package com.clinref.app.ui.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.clinref.app.data.SearchDao
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
import com.clinref.app.domain.embeddings.HybridSearchRanker
import com.clinref.app.domain.embeddings.LexicalTopicCandidate
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import com.clinref.app.repository.SearchRepository
import com.clinref.app.repository.SearchRepositoryOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchViewModel(
    private val searchRepository: SearchRepository,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val semanticRetrievalService: SemanticRetrievalService? = null
) : ViewModel() {

    enum class SearchMode(val label: String) {
        TOPICS("Topics"),
        FULL_TEXT("Full Text & Tables")
    }

    companion object {
        private const val KEY_QUERY = "search_query"
        private const val KEY_AUDIENCE = "selected_audience"
        private const val KEY_SEARCH_MODE = "selected_search_mode"
    }

    val isFullTextAvailable: Boolean
        get() = searchRepository.hasFtsDatabase()

    private val searchModeNameFlow = savedStateHandle.getMutableStateFlow(KEY_SEARCH_MODE, SearchMode.TOPICS.name)
    val selectedSearchMode: StateFlow<SearchMode> = searchModeNameFlow
        .map { name -> SearchMode.entries.firstOrNull { it.name == name } ?: SearchMode.TOPICS }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            SearchMode.entries.firstOrNull { it.name == searchModeNameFlow.value } ?: SearchMode.TOPICS
        )

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults

    private val audienceNameFlow = savedStateHandle.getMutableStateFlow(KEY_AUDIENCE, Audience.ALL.name)
    val selectedAudience: StateFlow<Audience> = audienceNameFlow
        .map { name -> Audience.entries.firstOrNull { it.name == name } ?: Audience.ALL }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Audience.entries.firstOrNull { it.name == audienceNameFlow.value } ?: Audience.ALL)

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _searchNotice = MutableStateFlow<String?>(null)
    val searchNotice: StateFlow<String?> = _searchNotice

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private var searchJob: Job? = null
    private var activeSearchJob: Job? = null
    val searchQueryState = savedStateHandle.getMutableStateFlow(KEY_QUERY, "")

    init {
        if (searchQueryState.value.isNotEmpty()) {
            search(searchQueryState.value)
        }
    }

    fun onQueryChanged(query: String) {
        searchJob?.cancel()
        searchQueryState.value = query
        if (query.isBlank()) {
            activeSearchJob?.cancel()
            _isLoading.value = false
            _searchResults.value = emptyList()
            _searchNotice.value = null
            _error.value = null
            _suggestions.value = emptyList()
            return
        }
        if (query.length > 2) {
            searchJob = viewModelScope.launch {
                delay(300)
                try {
                    _suggestions.value = withContext(ioDispatcher) {
                        searchRepository.getSuggestions(query)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // suggestions are best-effort; silently ignore failures
                }
            }
        } else {
            _suggestions.value = emptyList()
        }
    }

    fun search(query: String) {
        if (query.isBlank()) return
        searchQueryState.value = query
        val currentAudience = Audience.entries.firstOrNull { it.name == audienceNameFlow.value } ?: Audience.ALL
        val currentMode = SearchMode.entries.firstOrNull { it.name == searchModeNameFlow.value } ?: SearchMode.TOPICS
        activeSearchJob?.cancel()
        _searchResults.value = emptyList()
        _searchNotice.value = null
        _error.value = null
        _isLoading.value = true
        activeSearchJob = viewModelScope.launch {
            try {
                val (results, notice) = withContext(ioDispatcher) {
                    executeSearchWithFallback(query, currentAudience, currentMode)
                }
                _searchResults.value = results
                _searchNotice.value = notice
                _suggestions.value = emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.message ?: "Search failed"
            } finally {
                _isLoading.value = false
            }
        }
    }

    private suspend fun executeSearchWithFallback(
        query: String,
        audience: Audience,
        mode: SearchMode = SearchMode.TOPICS
    ): Pair<List<SearchResult>, String?> {
        if (mode == SearchMode.FULL_TEXT) {
            val ftsResults = searchRepository.searchFullText(query, audience)
            val service = semanticRetrievalService
            if (service == null || !service.isTier1Ready) {
                return ftsResults to null
            }
            val qVec = service.embedSearchVector768(query) ?: return ftsResults to null
            val merged = ArrayList<SearchResult>(ftsResults.size + 12)
            val seenGraphics = HashSet<String>()
            val seenTopics = HashSet<String>()
            ftsResults.forEach { res ->
                merged.add(res)
                when (res) {
                    is SearchResult.Graphic -> seenGraphics.add(res.graphicId)
                    is SearchResult.Topic -> seenTopics.add(res.topicId)
                }
            }
            // UI-only kind=4 semantic algorithms (strictly never exposed to AI tools).
            if (service.isUiMediaReady) {
                service.searchUiMedia(qVec, limit = 8).forEach { hit ->
                    if (seenGraphics.add(hit.id)) {
                        merged.add(
                            SearchResult.Graphic(
                                title = hit.title,
                                graphicId = hit.id,
                                subtype = hit.subtype,
                                parentTopicTitle = null,
                                snippet = null
                            )
                        )
                    }
                }
            }
            // Empty-result semantic topic fallback (with advisory threshold).
            if (ftsResults.isEmpty()) {
                val hybrid = service.rerankTopicsAndSections(
                    lexical = emptyList(),
                    matchType = SearchDao.SearchMatchType.EMPTY,
                    queryVec768 = qVec
                )
                if (!hybrid.triage.isLowConfidence) {
                    hybrid.rankedTopicIds.take(15).forEach { tid ->
                        if (seenTopics.add(tid)) {
                            hybrid.topicHitsById[tid]?.let { hit ->
                                merged.add(SearchResult.Topic(title = hit.title, topicId = tid))
                            }
                        }
                    }
                    return merged to "Showing semantic matches"
                }
            }
            return merged to null
        }
        val detailed = searchRepository.searchTopicsWithMeta(query, audience)
        val isUnstubbedMockOutcome = detailed.results.isEmpty() && detailed.effectiveQuery.isBlank()
        val outcome = if (isUnstubbedMockOutcome || detailed.matchType == SearchDao.SearchMatchType.UNSET) {
            val legacy = searchRepository.searchTopics(query, audience)
            SearchRepositoryOutcome(
                results = legacy,
                matchType = if (legacy.isNotEmpty()) SearchDao.SearchMatchType.EXACT else SearchDao.SearchMatchType.EMPTY,
                effectiveQuery = query
            )
        } else {
            detailed
        }

        // Optional semantic rerank/fallback when embedding pack is ready (300ms typeahead remains lexical).
        val service = semanticRetrievalService
        if (service != null && service.isTier1Ready && audience == Audience.ALL) {
            val qVec = service.embedSearchVector768(query)
            if (qVec != null) {
                val lexCandidates = outcome.results.filterIsInstance<SearchResult.Topic>()
                    .map { LexicalTopicCandidate(it.topicId, it.title) }
                val hybrid = service.rerankTopicsAndSections(
                    lexical = lexCandidates,
                    matchType = outcome.matchType,
                    queryVec768 = qVec
                )
                if (outcome.results.isNotEmpty() || !hybrid.triage.isLowConfidence) {
                    val byId = outcome.results.filterIsInstance<SearchResult.Topic>().associateBy { it.topicId }
                    val fused = hybrid.rankedTopicIds.take(30).mapNotNull { tid ->
                        byId[tid] ?: hybrid.topicHitsById[tid]?.let { hit ->
                            SearchResult.Topic(title = hit.title, topicId = tid)
                        }
                    }
                    if (fused.isNotEmpty()) {
                        val notice = when {
                            outcome.results.isEmpty() -> "Showing semantic matches"
                            outcome.matchType == SearchDao.SearchMatchType.ANCHOR_FALLBACK ->
                                "Showing results for '${outcome.effectiveQuery}'"
                            else -> null
                        }
                        return fused to notice
                    }
                }
            }
        }

        if (outcome.results.isNotEmpty()) {
            val notice = if (outcome.matchType == SearchDao.SearchMatchType.ANCHOR_FALLBACK) {
                val dropped = outcome.droppedTokens.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ")
                    ?.let { " (unmatched: $it)" }
                    .orEmpty()
                "Showing results for '${outcome.effectiveQuery}'$dropped"
            } else {
                null
            }
            return outcome.results to notice
        }

        if (outcome.matchType == SearchDao.SearchMatchType.EMPTY) {
            val suggestions = searchRepository.getSuggestions(query).distinct().take(5)
            for (suggestion in suggestions) {
                if (suggestion.equals(outcome.effectiveQuery, ignoreCase = true)) continue
                val retry = searchRepository.searchTopics(suggestion, audience)
                if (retry.isNotEmpty()) {
                    return retry to "Showing results for '$suggestion'"
                }
            }
        }

        return emptyList<SearchResult>() to null
    }

    fun onAudienceChanged(audience: Audience) {
        audienceNameFlow.value = audience.name
        if (searchQueryState.value.isNotEmpty()) {
            search(searchQueryState.value)
        }
    }

    fun onSearchModeChanged(mode: SearchMode) {
        searchModeNameFlow.value = mode.name
        if (searchQueryState.value.isNotEmpty()) {
            search(searchQueryState.value)
        }
    }
}
