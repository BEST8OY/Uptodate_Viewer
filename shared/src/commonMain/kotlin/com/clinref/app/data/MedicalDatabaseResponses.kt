@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.clinref.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonNames

/**
 * Single candidate topic returned by searchTopics.
 */
@Serializable
data class SearchResultTopicItem(
    val id: String,
    val title: String,
    val type: String = "topic"
)

/**
 * Concise FTS5 section hit hint surfaced inside searchTopics when content search triggers.
 */
@Serializable
data class MatchedSectionHint(
    @JsonNames("topic_id", "topicId")
    val topicId: String = "",
    @JsonNames("topic_title", "topicTitle")
    val topicTitle: String = "",
    @JsonNames("section_id", "sectionId")
    val sectionId: String = "",
    val heading: String = "",
    val snippet: String = "",
    @Transient
    val topicSubtype: String = ""
)

/**
 * Concise FTS5 graphic table hit hint surfaced inside searchTopics when content search triggers.
 */
@Serializable
data class MatchedTableHint(
    @JsonNames("graphic_id", "graphicId")
    val graphicId: String = "",
    val title: String = "",
    @JsonNames("parent_topic_id", "parentTopicId")
    val parentTopicId: String? = null,
    @JsonNames("parent_topic_title", "parentTopicTitle")
    val parentTopicTitle: String? = null,
    val snippet: String = ""
)

/**
 * Strongly-typed result for searchTopics tool.
 */
@Serializable
data class SearchTopicsResponse(
    val query: String = "",
    val results: List<SearchResultTopicItem> = emptyList(),
    val refine_with: List<String> = emptyList(),
    val message: String = "",
    @JsonNames("match_type", "matchType")
    val matchType: String? = null,
    @JsonNames("dropped_tokens", "droppedTokens")
    val droppedTokens: List<String> = emptyList(),
    @JsonNames("matched_sections", "matchedSections")
    val matchedSections: List<MatchedSectionHint> = emptyList(),
    @JsonNames("matched_tables", "matchedTables")
    val matchedTables: List<MatchedTableHint> = emptyList(),
    val error: String? = null
)

/**
 * Outline section structural item in getTopicOverview.
 */
@Serializable
data class OutlineSectionItem(
    val id: String,
    val title: String,
    val level: Int = 1,
    val parentId: String? = null
)

/**
 * Graphic table item in getTopicOverview.
 */
@Serializable
data class OutlineGraphicItem(
    val id: String,
    val title: String,
    val isTable: Boolean = true
)

/**
 * Related topic item in getTopicOverview.
 */
@Serializable
data class RelatedTopicItem(
    val id: String,
    val title: String
)

/**
 * Strongly-typed compound bundle for getTopicOverview.
 *
 * [topicType] is the payload's declared `topicInfo.type` — `drug`, `medical`, `calc`, or
 * `narrative` — so the model can pick section names that exist for that content class.
 */
@Serializable
data class TopicOverviewResponse(
    @JsonNames("topic_id", "topicId")
    val topicId: String = "",
    @JsonNames("topic_title", "title")
    val title: String = "",
    @JsonNames("topic_type", "topicType")
    val topicType: String = "",
    @JsonNames("outline", "sections")
    val sections: List<OutlineSectionItem> = emptyList(),
    val graphics: List<OutlineGraphicItem> = emptyList(),
    @JsonNames("related_topics", "relatedTopics")
    val relatedTopics: List<RelatedTopicItem> = emptyList(),
    val markdown: String = "",
    val error: String? = null
)

/**
 * Strongly-typed result for getTopicSectionsText.
 */
@Serializable
data class TopicSectionsResponse(
    @JsonNames("topic_id", "topicId")
    val topicId: String = "",
    @JsonNames("topic_title", "topicTitle")
    val topicTitle: String = "",
    @JsonNames("section_titles", "sectionTitles")
    val sectionTitles: Map<String, String> = emptyMap(),
    val markdown: String = "",
    @JsonNames("invalid_sections", "invalidSections")
    val invalidSections: List<String>? = null,
    @JsonNames("omitted_sections", "omittedSections")
    val omittedSections: List<String>? = null,
    val error: String? = null,
    // Non-serialized retrieval hints extracted from the already-decompressed topic_asset JSON.
    @kotlinx.serialization.Transient
    val inlineTableIdsBySection: Map<String, List<String>> = emptyMap(),
    @kotlinx.serialization.Transient
    val relatedTopicHints: List<ContentDao.TopicMeta> = emptyList(),
    @kotlinx.serialization.Transient
    val relatedCalculatorIds: List<String> = emptyList()
)

/**
 * Strongly-typed result for getGraphicContent.
 */
@Serializable
data class GraphicContentResponse(
    @JsonNames("graphic_id", "graphicId")
    val graphicId: String = "",
    val title: String = "",
    val markdown: String = "",
    val error: String? = null
)

