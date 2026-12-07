package com.clinref.app.repository

import com.clinref.app.data.SearchDao
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
data class SearchRepositoryOutcome(
    val results: List<SearchResult> = emptyList(),
    val matchType: SearchDao.SearchMatchType = SearchDao.SearchMatchType.UNSET,
    val effectiveQuery: String = "",
    val droppedTokens: List<String> = emptyList()
)

class SearchRepository(
    private val searchDao: SearchDao
) {
    fun getTopicTitle(topicId: String): String? {
        return searchDao.getTopicTitle(topicId)
    }

    fun getSuggestions(query: String): List<String> {
        return searchDao.getSuggestions(query)
    }

    fun searchTopics(query: String, audience: Audience = Audience.ALL): List<SearchResult> {
        return mapResults(searchDao.searchTopics(query, audience.code))
    }

    fun searchTopicsWithMeta(query: String, audience: Audience = Audience.ALL): SearchRepositoryOutcome {
        val outcome = searchDao.searchTopicsDetailed(query, audience.code)
        return SearchRepositoryOutcome(
            results = mapResults(outcome.results),
            matchType = outcome.matchType,
            effectiveQuery = outcome.effectiveQuery,
            droppedTokens = outcome.droppedTokens
        )
    }

    private fun mapResults(raw: List<Map<String, String>>): List<SearchResult> =
        raw.map { map ->
            val rawId = map["topic_id"] ?: ""
            val title = map["title"] ?: ""
            if (rawId.startsWith("Graphic-")) {
                SearchResult.Graphic(title, rawId.removePrefix("Graphic-"))
            } else {
                SearchResult.Topic(title, rawId)
            }
        }
}
