package com.clinref.app.repository

import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.SearchDao
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
data class SearchRepositoryOutcome(
    val results: List<SearchResult> = emptyList(),
    val matchType: SearchDao.SearchMatchType = SearchDao.SearchMatchType.UNSET,
    val effectiveQuery: String = "",
    val droppedTokens: List<String> = emptyList(),
    val matchedSections: List<MatchedSectionHint> = emptyList(),
    val matchedTables: List<MatchedTableHint> = emptyList()
)

class SearchRepository(
    private val searchDao: SearchDao
) {
    fun hasFtsDatabase(): Boolean = searchDao.hasFtsDatabase()

    fun getTopicTitle(topicId: String): String? {
        return searchDao.getTopicTitle(topicId)
    }

    fun getSuggestions(query: String, limit: Int = 30): List<String> {
        return searchDao.getSuggestions(query, limit)
    }

    fun searchTopics(query: String, audience: Audience = Audience.ALL): List<SearchResult> {
        return mapResults(searchDao.searchTopics(query, audience.code))
    }

    fun searchTopicsWithMeta(query: String, audience: Audience = Audience.ALL): SearchRepositoryOutcome =
        searchTopicsWithMeta(query, audience, includeSnippets = true, includeTables = true)

    fun searchTopicsWithMeta(
        query: String,
        audience: Audience,
        includeSnippets: Boolean,
        includeTables: Boolean
    ): SearchRepositoryOutcome {
        val outcome = searchDao.searchTopicsDetailed(
            query = query,
            preference = audience.code,
            includeSnippets = includeSnippets,
            includeTables = includeTables
        )
        return SearchRepositoryOutcome(
            results = mapResults(outcome.results),
            matchType = outcome.matchType,
            effectiveQuery = outcome.effectiveQuery,
            droppedTokens = outcome.droppedTokens,
            matchedSections = outcome.matchedSections,
            matchedTables = outcome.matchedTables
        )
    }

    fun searchTopicSectionsFts(
        topicId: String,
        question: String,
        searchQuery: String = "",
        limit: Int = 8
    ): List<MatchedSectionHint> = searchDao.searchTopicSectionsFts(
        topicId = topicId,
        question = question,
        searchQuery = searchQuery,
        limit = limit
    )

    fun searchFullText(
        query: String,
        audience: Audience = Audience.ALL,
        limit: Int = 30
    ): List<SearchResult> {
        val hits = searchDao.searchFts(
            query = query,
            preference = audience.code,
            includeMedia = true,
            includeSnippets = true,
            highlightMatches = true,
            limit = limit
        )
        return hits.map { hit ->
            when (hit.kind) {
                2, 4 -> SearchResult.Graphic(
                    title = hit.topicTitle,
                    graphicId = hit.entityId,
                    subtype = hit.topicSubtype,
                    parentTopicTitle = hit.parentTopicTitle,
                    snippet = hit.snippet.takeIf { it.isNotBlank() }
                )
                else -> SearchResult.Topic(
                    title = hit.topicTitle,
                    topicId = hit.entityId,
                    sectionId = hit.sectionId,
                    sectionTitle = hit.heading.takeIf { it.isNotBlank() && it != hit.topicTitle },
                    snippet = hit.snippet.takeIf { it.isNotBlank() }
                )
            }
        }
    }

    fun getTopicsForGraphic(graphicId: String): List<SearchResult.Topic> =
        mapResults(searchDao.getTopicsForGraphic(graphicId)).filterIsInstance<SearchResult.Topic>()

    private fun mapResults(raw: List<Map<String, String>>): List<SearchResult> =
        raw.map { map ->
            SearchResult.Topic(
                title = map["title"] ?: "",
                topicId = map["topic_id"] ?: ""
            )
        }
}
