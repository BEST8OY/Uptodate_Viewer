package com.clinref.app.domain

sealed interface SearchResult {
    val title: String
    data class Topic(
        override val title: String,
        val topicId: String,
        val sectionId: String? = null,
        val sectionTitle: String? = null,
        val snippet: String? = null
    ) : SearchResult

    data class Graphic(
        override val title: String,
        val graphicId: String,
        val subtype: String? = null,
        val parentTopicTitle: String? = null,
        val snippet: String? = null
    ) : SearchResult
}
