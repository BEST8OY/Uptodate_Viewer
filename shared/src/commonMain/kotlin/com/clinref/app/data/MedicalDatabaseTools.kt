package com.clinref.app.data

import com.clinref.app.domain.ai.AiJsonUtils
import com.clinref.app.repository.AssetRepository
import com.clinref.app.repository.ContentRepository
import com.clinref.app.repository.SearchRepository
import com.clinref.app.repository.SearchRepositoryOutcome
// Maximum sections returned per getTopicSectionsText call; extras land in omittedSections
internal const val MAX_SECTIONS_PER_CALL = 20
private const val MAX_PARENT_LEAD_IN_CHARS = 2000
private const val MIN_PARENT_LEAD_IN_PROSE_CHARS = 20

// SearchTopics result budgets: OFF-mode default (12) and refine caps.
internal const val DEFAULT_SEARCH_RESULTS = 12
private const val MAX_REFINE_SUGGESTIONS = 20
private const val MAX_PROACTIVE_REFINE_SUGGESTIONS = 8

class MedicalDatabaseTools(
    private val searchRepository: SearchRepository,
    private val contentRepository: ContentRepository,
    private val assetRepository: AssetRepository
) {

    val getTopicOverviewTool by lazy { com.clinref.app.data.tools.GetTopicOverviewTool(this) }
    val searchTopicsTool by lazy { com.clinref.app.data.tools.SearchTopicsTool(this) }
    val getTopicSectionsTextTool by lazy { com.clinref.app.data.tools.GetTopicSectionsTextTool(this) }
    val getGraphicContentTool by lazy { com.clinref.app.data.tools.GetGraphicContentTool(this) }

    fun asToolList(): List<ai.koog.agents.core.tools.Tool<*, *>> = listOf(
        getTopicOverviewTool,
        searchTopicsTool,
        getTopicSectionsTextTool,
        getGraphicContentTool
    )

    fun getTopicTitle(topicId: String): String? = contentRepository.getTopicTitle(topicId)
    fun getSectionTitle(topicId: String, sectionId: String): String? = contentRepository.getSectionTitle(topicId, sectionId)


    companion object {
        private val A_TAG_REGEX = Regex(
            """<a\s+[^>]*href=['"]([^'"]*)['"][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val SECTION_REGEX = Regex(
            """section(?:&quot;|"):\s*(?:&quot;|")([a-zA-Z0-9_-]+)(?:&quot;|")""",
            setOf(RegexOption.IGNORE_CASE)
        )
        private val STRIP_TAGS_REGEX = Regex("<[^>]*>")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val NON_TEXT_BLOCKS_REGEX = Regex(
            "<(script|style|noscript|iframe)\\b[^>]*>.*?</\\1>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val SDI_LOOKUP_TABLES_REGEX = Regex(
            """<(?:td|div|p)\b[^>]*(?:id=["']sdi\d+["']|class=["'][^"']*sdiTable[^"']*["'])[^>]*>.*?</(?:td|div|p)>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val GRAPHIC_ID_REGEX = Regex(
            """(?<![a-zA-Z])(?:id|graphicId)(?:&quot;|"):\s*(?:&quot;|")([a-zA-Z0-9_-]+)(?:&quot;|")""",
            setOf(RegexOption.IGNORE_CASE)
        )
        private val GRAPHIC_ACTION_REGEX = Regex(
            """appAction\(([^)]*)\)""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        private val LEGACY_HYPHEN_REGEX = Regex(
            """<span[^>]*class="legacyTopicViewHyphen"[^>]*>.*?</span>""",
            setOf(RegexOption.IGNORE_CASE)
        )
        private val LEADING_BULLET_OR_DASH_REGEX = Regex(
            """^[-–—•●\s]+"""
        )
        private val CITATION_BRACKETS_REGEX = Regex(
            """\[\s*\d+(?:\s*[-,–—]\s*\d+)*\s*\]"""
        )

        // Precompiled heading replacement regexes
        private val SPAN_HEADING_REGEX = Regex("""<span\s+[^>]*class=["']h([1-6])["'][^>]*>(.*?)</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val HEADING_END_MARK_REGEX = Regex("""<span\s+[^>]*class=["']headingEndMark["'][^>]*>.*?</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val FALLBACK_H1_REGEX = Regex("""</?h1\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val FALLBACK_H2_REGEX = Regex("""</?h2\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val FALLBACK_H3_6_REGEX = Regex("""</?h[3-6]\b[^>]*>""", RegexOption.IGNORE_CASE)

        // Precompiled block element regexes
        private val DT_REGEX = Regex("""<dt\b[^>]*>(.*?)</dt>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val DD_REGEX = Regex("""<dd\b[^>]*>(.*?)</dd>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val BULLET_INDENT_REGEX = Regex("""<p\b[^>]*class=["']bulletIndent\d*["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val GLYPH_REGEX = Regex("""<span\s+[^>]*class=["']glyph["'][^>]*>.*?</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val UL_OL_START_REGEX = Regex("<[uo]l\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val UL_OL_END_REGEX = Regex("</[uo]l>", RegexOption.IGNORE_CASE)
        private val LI_START_REGEX = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val LI_END_REGEX = Regex("</li>", RegexOption.IGNORE_CASE)
        private val P_REGEX = Regex("</?p\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
        private val DIV_REGEX = Regex("</?div\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val ADJACENT_BOLD_REGEX = Regex("</(?:strong|b)>\\s*<(?:strong|b)\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val STRONG_B_REGEX = Regex("</?(?:strong|b)\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val EM_I_REGEX = Regex("</?(?:em|i)\\b[^>]*>", RegexOption.IGNORE_CASE)

        // Precompiled table conversion regexes
        private val TABLE_TAG_SCAN_REGEX = Regex("""<table\b[^>]*>|</table>""", RegexOption.IGNORE_CASE)
        private val TABLE_OPEN_END_REGEX = Regex("""<table\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val TR_REGEX = Regex("""<tr\b[^>]*>(.*?)</tr>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val CELL_FULL_REGEX = Regex("""<(th|td)\b([^>]*)>(.*?)</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val COLSPAN_REGEX = Regex("""\bcolspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        private val ROWSPAN_REGEX = Regex("""\browspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
        private val SUP_TAG_REGEX = Regex("""<sup\b[^>]*>(.*?)</sup>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val SUP_EXP_CONTENT_REGEX = Regex("""^[+\-−]?\d+[+\-−]?$|^[+\-−]$""")
        private val SUP_PREV_BASE_REGEX = Regex("""(?:^|[^a-zA-Z0-9])(?:10|m|cm|mm|km|nm|µm|μm|um|kg|g|mg|s|sec|min|hr|l|dl|ml|mol|mmol|ca|mg|na|k|fe|zn|cu|cl|hco|po|so|no)$""", RegexOption.IGNORE_CASE)
        private val NEWLINE_REGEX = Regex("""[\r\n]+""")
        private val RAW_GRAPHIC_PREFIX_REGEX = Regex("(?i)^(?:graphic[-_]?(?:table[-_]?)?|table[-_]?)")
        private val CLASS_ATTR_REGEX = Regex("""\bclass\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        private val GRAPHIC_TABLE_TOKEN_REGEX = Regex("""\bgraphic_table\b""", RegexOption.IGNORE_CASE)
        private val GRAPHIC_REF_ID_REGEX = Regex("""\bgraphicRef(\d+)\b""", RegexOption.IGNORE_CASE)

        internal fun extractInlineTableIds(sectionHtml: String, allowedTableIds: Set<String>): List<String> {
            if (sectionHtml.isEmpty() || allowedTableIds.isEmpty()) return emptyList()
            val out = ArrayList<String>()
            val seen = HashSet<String>()
            for (classMatch in CLASS_ATTR_REGEX.findAll(sectionHtml)) {
                val classVal = classMatch.groupValues[1]
                if (!GRAPHIC_TABLE_TOKEN_REGEX.containsMatchIn(classVal)) continue
                for (refMatch in GRAPHIC_REF_ID_REGEX.findAll(classVal)) {
                    val gid = refMatch.groupValues[1]
                    if (gid.isNotEmpty() && gid in allowedTableIds && gid !in BOILERPLATE_GRAPHIC_IDS && seen.add(gid)) {
                        out.add(gid)
                    }
                }
            }
            return out
        }

        private val TAG_EVENT_REGEX = Regex(
            """(<ul\b[^>]*>|</ul\b>|<li\b[^>]*>|<a\s+[^>]*href=['"][^'"]*['"][^>]*>.*?</a>)""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val HEADING_LEVEL_SNIPPET_REGEX = Regex("""class=["']h([1-6])["']|aria-level=["'](\d+)["']""", RegexOption.IGNORE_CASE)
        private val REFERENCE_HEADER_REGEX = Regex("""<\w+\s+[^>]*(?:id=["']references["'])[^>]*>""", setOf(RegexOption.IGNORE_CASE))
        private val HEX_ENTITY_REGEX = Regex("""&#[xX]([0-9a-fA-F]+);""")
        private val DECIMAL_ENTITY_REGEX = Regex("""&#(\d+);""")
        private val NAMED_ENTITY_REGEX = Regex("&[a-zA-Z0-9#]+;")

        private val ENTITY_LOOKUP = mapOf(
            "&nbsp;" to " ", "&#160;" to " ",
            "&amp;" to "&", "&#38;" to "&",
            "&lt;" to "<", "&#60;" to "<",
            "&gt;" to ">", "&#62;" to ">",
            "&quot;" to "\"", "&#34;" to "\"",
            "&#39;" to "'", "&apos;" to "'",
            "&mdash;" to "—", "&#8212;" to "—",
            "&ndash;" to "–", "&#8211;" to "–",
            "&ge;" to "≥", "&#8805;" to "≥",
            "&le;" to "≤", "&#8804;" to "≤",
            "&plusmn;" to "±", "&#177;" to "±",
            "&micro;" to "µ", "&#181;" to "µ",
            "&deg;" to "°", "&#176;" to "°",
            "&bull;" to "•", "&#8226;" to "•",
            "&#9679;" to "●",
            "&lsquo;" to "‘", "&#8216;" to "‘",
            "&rsquo;" to "’", "&#8217;" to "’",
            "&ldquo;" to "“", "&#8220;" to "“",
            "&rdquo;" to "”", "&#8221;" to "”",
            "&para;" to "¶", "&#182;" to "¶",
            "&sect;" to "§", "&#167;" to "§",
            "&trade;" to "™", "&#8482;" to "™",
            "&copy;" to "©", "&#169;" to "©",
            "&reg;" to "®", "&#174;" to "®",
            "&times;" to "×", "&#215;" to "×",
            "&divide;" to "÷", "&#247;" to "÷",
            "&Delta;" to "Δ", "&delta;" to "δ",
            "&alpha;" to "α", "&beta;" to "β", "&gamma;" to "γ"
        )

        fun inferTopicType(title: String): String {
            val clean = title.trim().lowercase()
            return when {
                clean.contains("drug information") -> "drug"
                clean.startsWith("calculator:") || clean.contains("calculator") -> "calc"
                clean.startsWith("lab interpretation:") -> "narrative"
                else -> "medical"
            }
        }

        private const val MAX_OUTLINE_CACHE_ENTRIES = 250
    }

    private val outlineCache = java.util.concurrent.ConcurrentHashMap<String, List<ParsedSection>>()

    private fun getParsedSections(topicId: String, outlineHtml: String): List<ParsedSection> {
        if (outlineCache.size > MAX_OUTLINE_CACHE_ENTRIES) {
            outlineCache.clear()
        }
        return outlineCache.getOrPut(topicId) { parseOutlineSections(outlineHtml) }
    }

    private fun resolveSearchOutcome(
        query: String,
        includeSnippets: Boolean = true,
        includeTables: Boolean = true
    ): SearchRepositoryOutcome {
        val detailed = if (includeSnippets && includeTables) {
            searchRepository.searchTopicsWithMeta(query)
        } else {
            searchRepository.searchTopicsWithMeta(
                query = query,
                audience = com.clinref.app.domain.Audience.ALL,
                includeSnippets = includeSnippets,
                includeTables = includeTables
            )
        }
        val isUnstubbedMockOutcome = detailed.results.isEmpty() && detailed.effectiveQuery.isBlank()
        return if (isUnstubbedMockOutcome || detailed.matchType == SearchDao.SearchMatchType.UNSET) {
            val legacy = searchRepository.searchTopics(query)
            SearchRepositoryOutcome(
                results = legacy,
                matchType = if (legacy.isNotEmpty()) SearchDao.SearchMatchType.EXACT else SearchDao.SearchMatchType.EMPTY,
                effectiveQuery = query
            )
        } else {
            detailed
        }
    }

    fun searchTopics(query: String): SearchTopicsResponse =
        searchTopics(query, DEFAULT_SEARCH_RESULTS)

    fun searchTopicSectionsFts(
        topicId: String,
        question: String,
        searchQuery: String = "",
        limit: Int = 8
    ): List<MatchedSectionHint> = try {
        searchRepository.searchTopicSectionsFts(
            topicId = topicId,
            question = question,
            searchQuery = searchQuery,
            limit = limit
        )
    } catch (_: Exception) {
        emptyList()
    }

    fun searchTopics(query: String, maxResults: Int): SearchTopicsResponse =
        searchTopics(
            query = query,
            maxResults = maxResults,
            includeRefineSuggestions = true,
            includeSnippets = true,
            includeTables = true
        )

    fun searchTopics(
        query: String,
        maxResults: Int,
        includeRefineSuggestions: Boolean,
        includeSnippets: Boolean,
        includeTables: Boolean
    ): SearchTopicsResponse {
        val cleanQuery = query.trim()
        val effectiveLimit = maxResults.coerceAtLeast(1)
        if (cleanQuery.isEmpty()) {
            return SearchTopicsResponse()
        }

        val outcome = resolveSearchOutcome(
            query = cleanQuery,
            includeSnippets = includeSnippets,
            includeTables = includeTables
        )

        val results = formatSearchResults(outcome.results).take(effectiveLimit)
        if (results.isNotEmpty()) {
            if (outcome.matchType == SearchDao.SearchMatchType.ANCHOR_FALLBACK) {
                val anchorSuggestions = if (includeRefineSuggestions) {
                    buildRefineSuggestions(
                        query = cleanQuery,
                        effectiveQuery = outcome.effectiveQuery,
                        droppedTokens = outcome.droppedTokens,
                        limit = MAX_REFINE_SUGGESTIONS
                    )
                } else {
                    emptyList()
                }
                val droppedNote = outcome.droppedTokens.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ")
                    ?.let { " (unmatched terms: $it)" }
                    .orEmpty()
                return SearchTopicsResponse(
                    query = cleanQuery,
                    results = results,
                    refine_with = anchorSuggestions,
                    message = "Partial anchor match on '${outcome.effectiveQuery}'$droppedNote. Check 'refine_with' or run separate searchTopics calls for unmatched entities.",
                    matchType = "anchor_fallback",
                    droppedTokens = outcome.droppedTokens,
                    matchedSections = outcome.matchedSections,
                    matchedTables = outcome.matchedTables
                )
            }

            val wordCount = cleanQuery.split(WHITESPACE_REGEX).count { it.isNotBlank() }
            val shouldOfferProactiveRefines = includeRefineSuggestions && (
                wordCount <= 2 ||
                    results.size >= DEFAULT_SEARCH_RESULTS ||
                    outcome.matchType == SearchDao.SearchMatchType.MULTI_TOKEN
                )
            val proactiveRefines = if (shouldOfferProactiveRefines) {
                buildRefineSuggestions(
                    query = cleanQuery,
                    effectiveQuery = outcome.effectiveQuery,
                    droppedTokens = outcome.droppedTokens,
                    limit = MAX_PROACTIVE_REFINE_SUGGESTIONS
                )
            } else {
                emptyList()
            }

            return SearchTopicsResponse(
                query = cleanQuery,
                results = results,
                refine_with = proactiveRefines,
                message = "Success",
                matchType = outcome.matchType.name.lowercase(),
                droppedTokens = outcome.droppedTokens,
                matchedSections = outcome.matchedSections,
                matchedTables = outcome.matchedTables
            )
        }

        // No direct hit: surface refine_with suggestions from the typeahead vocabulary without blind auto-redirects.
        val suggestions = if (includeRefineSuggestions) {
            searchRepository.getSuggestions(cleanQuery).distinct().take(MAX_REFINE_SUGGESTIONS)
        } else {
            emptyList()
        }

        return SearchTopicsResponse(
            query = cleanQuery,
            results = emptyList(),
            refine_with = suggestions,
            message = if (suggestions.isEmpty()) {
                "No topic match and no suggestions available for '$cleanQuery'."
            } else {
                "No results for '$cleanQuery'. Retry with one of the 'refine_with' terms."
            },
            matchType = "empty"
        )
    }

    private fun buildRefineSuggestions(
        query: String,
        effectiveQuery: String,
        droppedTokens: List<String>,
        limit: Int
    ): List<String> {
        val raw = mutableListOf<String>()
        raw.addAll(searchRepository.getSuggestions(query, limit))
        for (token in droppedTokens) {
            raw.addAll(searchRepository.getSuggestions(token, 5))
        }
        return raw
            .map { it.trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.equals(query, ignoreCase = true) &&
                    !it.equals(effectiveQuery, ignoreCase = true)
            }
            .distinct()
            .take(limit)
    }

    private fun formatSearchResults(searchResults: List<com.clinref.app.domain.SearchResult>): List<SearchResultTopicItem> {
        return searchResults.map { result ->
            when (result) {
                is com.clinref.app.domain.SearchResult.Topic -> {
                    SearchResultTopicItem(
                        id = result.topicId,
                        title = result.title,
                        type = inferTopicType(result.title)
                    )
                }
                is com.clinref.app.domain.SearchResult.Graphic -> {
                    SearchResultTopicItem(
                        id = result.graphicId,
                        title = result.title,
                        type = "table"
                    )
                }
            }
        }
    }

    /**
     * Compound outline bundle. Section ids come from the outline HTML; the graphic and
     * related-topic inventories come from the payload's structured JSON, which is the only
     * place a graphic's `subtype` (table vs. picture vs. algorithm) is recorded.
     */
    fun getTopicOverview(topicId: String): TopicOverviewResponse {
        val cleanTopicId = topicId.trim()
        val content = contentRepository.getTopicContent(cleanTopicId)
            ?: return TopicOverviewResponse(topicId = cleanTopicId, error = "Topic not found: $cleanTopicId")

        val title = contentTitle(content, cleanTopicId)
        val topicType = content.topicType.ifEmpty { "medical" }

        if (topicType == "calc") {
            val calcMarkdown = htmlToMarkdown(content.bodyHtml) { tid ->
                contentRepository.getTopicTitle(tid) ?: tid
            }
            return TopicOverviewResponse(
                topicId = cleanTopicId,
                title = title,
                topicType = "calc",
                sections = listOf(OutlineSectionItem(id = "FULL", title = "Calculator Tool Content", level = 1)),
                markdown = "=== Calculator: $title ===\n$calcMarkdown"
            )
        }

        val parsedSections = getParsedSections(cleanTopicId, content.outlineHtml)
        return TopicOverviewResponse(
            topicId = cleanTopicId,
            title = title,
            topicType = topicType,
            sections = parsedSections.map {
                OutlineSectionItem(id = it.id, title = it.title, level = it.level, parentId = it.parentId)
            },
            graphics = content.graphics.filter { it.isTable }.map { OutlineGraphicItem(id = it.id, title = it.title) },
            relatedTopics = content.relatedTopics.map { RelatedTopicItem(id = it.id, title = it.title) },
            markdown = ""
        )
    }

    private fun contentTitle(content: ContentRepository.TopicContent, topicId: String): String =
        AiJsonUtils.cleanHtmlText(content.title.ifEmpty { contentRepository.getTopicTitle(topicId) ?: topicId })

    fun getTopicSectionsText(topicId: String, sectionIds: List<String>): TopicSectionsResponse {
        val cleanTopicId = topicId.trim()
        val content = contentRepository.getTopicContent(cleanTopicId)
            ?: return TopicSectionsResponse(topicId = cleanTopicId, topicTitle = "", markdown = "", error = "Topic not found: $cleanTopicId")

        val topicTitle = contentTitle(content, cleanTopicId)

        // Build section ID -> title map from parsed outline
        val sections = getParsedSections(cleanTopicId, content.outlineHtml)
        val idToTitle = sections.associate { it.id to it.title }

        val cleanUpper = sectionIds.map { it.trim().uppercase() }
        val isCalc = content.topicType == "calc"
        val allowedTableIds = content.graphics.filter { it.isTable }.map { it.id }.toSet()
        val relatedTopicHints = content.relatedTopics
        val relatedCalcIds = content.relatedCalculators.map { it.id }
        if (idToTitle.isEmpty() || isCalc || cleanUpper.contains("FULL") || cleanUpper.contains("ALL")) {
            val markdown = htmlToMarkdown(content.bodyHtml)
            val header = if (isCalc) "=== Calculator: $topicTitle ===" else "=== Section: FULL ==="
            val fullText = "$header\n$markdown"
            val inlineFull = extractInlineTableIds(content.bodyHtml, allowedTableIds)
            return TopicSectionsResponse(
                topicId = cleanTopicId,
                topicTitle = topicTitle,
                sectionTitles = mapOf("FULL" to topicTitle),
                markdown = fullText,
                inlineTableIdsBySection = if (inlineFull.isNotEmpty()) mapOf("FULL" to inlineFull) else emptyMap(),
                relatedTopicHints = relatedTopicHints,
                relatedCalculatorIds = relatedCalcIds
            )
        }

        if (sectionIds.isEmpty()) {
            return TopicSectionsResponse(
                topicId = cleanTopicId,
                topicTitle = topicTitle,
                sectionTitles = emptyMap(),
                markdown = "",
                error = "sectionIds cannot be empty. Specify 1 to $MAX_SECTIONS_PER_CALL section IDs from getTopicOverview."
            )
        }

        val targetRequests = sectionIds

        // Validate & smart-resolve section IDs (supports exact ID, case-insensitive ID, or matching section title)
        val validIds = mutableListOf<String>()
        val invalidIds = mutableListOf<String>()
        for (req in targetRequests) {
            val clean = req.trim()
            if (clean.isEmpty()) continue

            when {
                clean in idToTitle -> {
                    if (clean !in validIds) validIds.add(clean)
                }
                else -> {
                    // Try case-insensitive ID match
                    val matchedById = idToTitle.keys.firstOrNull { it.equals(clean, ignoreCase = true) }
                    // Try title match (strip leading bullet/dash prefixes both sides — LLMs echo bullets that
                    // parseOutlineTitle already stripped from the outline; includes • and ● bullets)
                    val matchedByTitle = idToTitle.entries.firstOrNull { (_, title) ->
                        title.equals(clean, ignoreCase = true) ||
                        title.trim()
                            .replace(LEADING_BULLET_OR_DASH_REGEX, "")
                            .equals(
                                clean.trim().replace(LEADING_BULLET_OR_DASH_REGEX, ""),
                                ignoreCase = true
                            )
                    }?.key

                    val resolvedId = matchedById ?: matchedByTitle
                    if (resolvedId != null) {
                        if (resolvedId !in validIds) validIds.add(resolvedId)
                    } else {
                        invalidIds.add(clean)
                    }
                }
            }
        }

        if (validIds.isEmpty() && invalidIds.isNotEmpty()) {
            return TopicSectionsResponse(
                topicId = cleanTopicId,
                topicTitle = topicTitle,
                sectionTitles = emptyMap(),
                markdown = "",
                invalidSections = invalidIds
            )
        }

        val outlineOrderMap = sections.mapIndexed { idx, s -> s.id.uppercase() to idx }.toMap()
        val sortedValidIds = validIds.sortedBy { outlineOrderMap[it.uppercase()] ?: Int.MAX_VALUE }
        val subsumedMap = findSubsumedSections(sortedValidIds, sections)

        val sectionsById = sections.associateBy { it.id }
        val sectionsMd = mutableListOf<String>()
        val sectionTitles = mutableMapOf<String, String>()
        val inlineTableIdsBySection = LinkedHashMap<String, List<String>>()
        val omittedSections = mutableListOf<String>()
        val successfullyExtractedIds = mutableSetOf<String>()
        val emittedLeadInIds = mutableSetOf<String>()
        var extractedContentCount = 0

        for (sectionId in sortedValidIds) {
            val title = idToTitle[sectionId] ?: ""
            val subsumedBy = subsumedMap[sectionId]

            if (subsumedBy != null && subsumedBy in successfullyExtractedIds) {
                // Subsumed subsection: lightweight pointer stub; does not consume an unextracted content slot.
                val secEntry = "=== Section: $sectionId ===\n(Content included in section [$subsumedBy] above)"
                sectionsMd.add(secEntry)
                sectionTitles[sectionId] = title
            } else {
                // Non-subsumed content section: check extraction budget
                if (extractedContentCount >= MAX_SECTIONS_PER_CALL) {
                    omittedSections.add(sectionId)
                    continue
                }

                val sectionHtml = extractSectionHtml(content.bodyHtml, sections, sectionId)
                val secMarkdown = if (sectionHtml != null) {
                    successfullyExtractedIds.add(sectionId)
                    extractedContentCount++
                    val secInlineTables = extractInlineTableIds(sectionHtml, allowedTableIds)
                    if (secInlineTables.isNotEmpty()) {
                        inlineTableIdsBySection[sectionId] = secInlineTables
                    }
                    val bodyMd = htmlToMarkdown(sectionHtml)
                    val leadInBlock = extractParentLeadInBlock(
                        bodyHtml = content.bodyHtml,
                        outlineSections = sections,
                        sectionsById = sectionsById,
                        sectionId = sectionId,
                        successfullyExtractedIds = successfullyExtractedIds,
                        emittedLeadInIds = emittedLeadInIds
                    )
                    if (leadInBlock.isNotEmpty()) {
                        "$leadInBlock\n\n$bodyMd"
                    } else {
                        bodyMd
                    }
                } else {
                    "Section not found."
                }
                val secEntry = "=== Section: $sectionId ===\n$secMarkdown"
                sectionsMd.add(secEntry)
                sectionTitles[sectionId] = title
            }
        }

        return TopicSectionsResponse(
            topicId = cleanTopicId,
            topicTitle = topicTitle,
            sectionTitles = sectionTitles,
            markdown = sectionsMd.joinToString("\n\n"),
            invalidSections = invalidIds.ifEmpty { null },
            omittedSections = omittedSections.ifEmpty { null },
            inlineTableIdsBySection = inlineTableIdsBySection,
            relatedTopicHints = relatedTopicHints,
            relatedCalculatorIds = relatedCalcIds
        )
    }

    fun getGraphicContent(graphicId: String): GraphicContentResponse {
        val cleanId = graphicId.trim()
        val rawGraphicId = cleanId.replace(RAW_GRAPHIC_PREFIX_REGEX, "")

        val graphicData = assetRepository.getGraphic(rawGraphicId)
            ?: (if (rawGraphicId != cleanId) assetRepository.getGraphic(cleanId) else null)
            ?: return GraphicContentResponse(graphicId = cleanId, error = "Graphic $cleanId not found")

        if (graphicData.subtype.isNotEmpty() && !graphicData.isTable) {
            return GraphicContentResponse(
                graphicId = cleanId,
                error = "Graphic $cleanId is of type '${graphicData.subtype}', not a table. Only table content is retrievable."
            )
        }

        val imageHtml = graphicData.imageHtml
        if (imageHtml.isBlank()) {
            return GraphicContentResponse(graphicId = cleanId, error = "Graphic $cleanId has empty content")
        }

        val markdown = htmlToMarkdown(imageHtml)
        val title = graphicData.title.ifEmpty { rawGraphicId }
        val fullMarkdown = "### Graphic Table: $title\n\n$markdown"
        return GraphicContentResponse(
            graphicId = cleanId,
            title = title,
            markdown = fullMarkdown
        )
    }

    internal data class ParsedSection(
        val id: String,
        val title: String,
        val level: Int = 1,
        val parentId: String? = null
    )

    /**
     * Determines which requested sections are structurally subsumed by an ancestor section
     * that is already being emitted in full.
     *
     * In UpToDate articles, extracting an ancestor section (e.g. level 1) includes all of its
     * child subsections (level > 1) up to the next sibling/ancestor. If both an ancestor and
     * its descendants are requested, extracting each descendant separately causes massive
     * duplication in LLM context.
     *
     * Returns a map of `descendantSectionId -> ancestorSectionId`.
     */
    internal fun findSubsumedSections(
        sortedValidIds: List<String>,
        outlineSections: List<ParsedSection>
    ): Map<String, String> {
        if (outlineSections.isEmpty() || sortedValidIds.size <= 1) return emptyMap()

        val outlineIndexMap = outlineSections.mapIndexed { idx, s -> s.id.uppercase() to idx }.toMap()
        val subsumedMap = mutableMapOf<String, String>()
        val emittedAncestors = mutableListOf<Triple<String, Int, Int>>()

        for (sid in sortedValidIds) {
            val sidUpper = sid.uppercase()
            val secIndex = outlineIndexMap[sidUpper] ?: continue
            val secLevel = outlineSections[secIndex].level

            var subsumedBy: String? = null
            for ((ancId, ancIndex, ancLevel) in emittedAncestors) {
                if (ancIndex < secIndex) {
                    var isAllDeeper = true
                    for (k in (ancIndex + 1)..secIndex) {
                        if (outlineSections[k].level <= ancLevel) {
                            isAllDeeper = false
                            break
                        }
                    }
                    if (isAllDeeper) {
                        subsumedBy = ancId
                        break
                    }
                }
            }

            if (subsumedBy != null) {
                subsumedMap[sid] = subsumedBy
            } else {
                emittedAncestors.add(Triple(sid, secIndex, secLevel))
            }
        }

        return subsumedMap
    }

    /**
     * Section entries of `outlineHtml`, depth-first, deduplicated. Graphics and related
     * topics are read from the payload JSON instead — the outline hrefs carry no subtype,
     * so an outline-derived graphic inventory cannot tell a table from a photograph.
     */
    private fun parseOutlineSections(outlineHtml: String): List<ParsedSection> {
        if (outlineHtml.isBlank()) return emptyList()

        var depth = 0
        var inSrButton = false
        val rawEntries = mutableListOf<Pair<ParsedSection, Boolean>>()

        for (m in TAG_EVENT_REGEX.findAll(outlineHtml)) {
            val token = m.groupValues[1]
            val lower = token.lowercase()
            when {
                lower.startsWith("<ul") -> depth++
                lower.startsWith("</ul") -> depth = maxOf(0, depth - 1)
                lower.startsWith("<li") -> inSrButton = token.contains("sr-button", ignoreCase = true)
                lower.startsWith("<a") -> {
                    val aMatch = A_TAG_REGEX.matchEntire(token) ?: continue
                    val sectionMatch = SECTION_REGEX.find(aMatch.groupValues[1]) ?: continue
                    val cleanTitle = cleanOutlineTitle(aMatch.groupValues[2])
                    if (cleanTitle.isEmpty()) continue

                    val sid = sectionMatch.groupValues[1]
                    val level = maxOf(1, depth)
                    rawEntries.add(ParsedSection(id = sid, title = cleanTitle, level = level) to inSrButton)
                }
            }
        }

        // A section rendered both in-flow and as an sr-button shortcut keeps the in-flow entry.
        // Assign parentId only after deduplicating so sr-button shortcuts cannot corrupt parent links,
        // and prune deeper levels whenever a shallower section starts.
        val nonSrIds = rawEntries.filter { !it.second }.map { it.first.id }.toSet()
        val sections = mutableListOf<ParsedSection>()
        val seenSectionIds = mutableSetOf<String>()
        val parents = mutableMapOf<Int, String>()
        for ((sec, isSr) in rawEntries) {
            if (isSr && sec.id in nonSrIds) continue
            if (!seenSectionIds.add(sec.id)) continue
            val parentId = if (sec.level > 1) parents[sec.level - 1] else null
            parents.keys.removeAll { it >= sec.level }
            parents[sec.level] = sec.id
            sections.add(sec.copy(parentId = parentId))
        }
        return sections
    }

    private fun cleanOutlineTitle(html: String): String {
        return AiJsonUtils.cleanHtmlText(
            html.replace(LEGACY_HYPHEN_REGEX, "")
                .replace(STRIP_TAGS_REGEX, "")
                .replace(LEADING_BULLET_OR_DASH_REGEX, "")
        )
    }

    private fun extractParentLeadInBlock(
        bodyHtml: String,
        outlineSections: List<ParsedSection>,
        sectionsById: Map<String, ParsedSection>,
        sectionId: String,
        successfullyExtractedIds: Set<String>,
        emittedLeadInIds: MutableSet<String>
    ): String {
        val current = sectionsById[sectionId] ?: return ""
        if (current.level < 2) return ""

        // Walk ALL ancestors top-down from level 1 (e.g. level 4 -> level 1, level 2, level 3)
        val ancestors = mutableListOf<ParsedSection>()
        val visited = HashSet<String>()
        var pid = current.parentId
        while (!pid.isNullOrBlank() && visited.add(pid)) {
            val anc = sectionsById[pid] ?: break
            ancestors.add(anc)
            if (anc.level <= 1) break
            pid = anc.parentId
        }
        if (ancestors.isEmpty()) return ""
        ancestors.reverse()

        val blocks = mutableListOf<String>()
        val emptyPathTitles = mutableListOf<String>()
        fun flushEmptyPath() {
            if (emptyPathTitles.isNotEmpty()) {
                blocks.add("[Parent section: ${emptyPathTitles.joinToString(" > ")}]")
                emptyPathTitles.clear()
            }
        }

        for (anc in ancestors) {
            if (anc.id.isBlank() || anc.id in successfullyExtractedIds || !emittedLeadInIds.add(anc.id)) continue
            val title = anc.title.trim()
            val leadHtml = extractSectionHtml(bodyHtml, outlineSections, anc.id, leadInOnly = true)
            val cleaned = if (leadHtml != null) {
                stripHeadingPrefix(htmlToMarkdown(leadHtml).trim(), title)
            } else {
                ""
            }
            if (cleaned.count { it.isLetterOrDigit() } < MIN_PARENT_LEAD_IN_PROSE_CHARS) {
                if (title.isNotEmpty()) emptyPathTitles.add(title)
                continue
            }
            flushEmptyPath()
            val bounded = if (cleaned.length > MAX_PARENT_LEAD_IN_CHARS) {
                val slice = cleaned.take(MAX_PARENT_LEAD_IN_CHARS)
                val lastSpace = slice.lastIndexOf(' ')
                (if (lastSpace > MAX_PARENT_LEAD_IN_CHARS / 2) slice.substring(0, lastSpace) else slice).trimEnd() + "…"
            } else {
                cleaned
            }
            blocks.add("[Parent context — $title]:\n$bounded")
        }
        flushEmptyPath()
        return blocks.joinToString("\n\n")
    }

    private fun stripHeadingPrefix(markdown: String, title: String): String {
        var text = markdown.trim()
        if (text.startsWith("#")) {
            text = text.replaceFirst(Regex("""^#{1,6}\s*"""), "").trimStart()
        }
        val cleanTitle = title.trim()
        if (cleanTitle.isNotEmpty() && text.startsWith(cleanTitle, ignoreCase = true)) {
            text = text.substring(cleanTitle.length).trimStart { it == ' ' || it == ':' || it == '-' || it == '—' || it == '–' || it == '\n' || it == '\r' }
        }
        return text.trim()
    }

    private fun extractSectionHtml(
        bodyHtml: String,
        outlineSections: List<ParsedSection>,
        sectionId: String,
        leadInOnly: Boolean = false
    ): String? {
        val escapedId = Regex.escape(sectionId)
        val startTagRegex = Regex("""<\w+\s+[^>]*id=["']${escapedId}["'][^>]*>""", setOf(RegexOption.IGNORE_CASE))
        val startMatch = startTagRegex.find(bodyHtml) ?: return null
        val startIdx = startMatch.range.first

        val currentIndex = outlineSections.indexOfFirst { it.id.equals(sectionId, ignoreCase = true) }
        val targetLevel = if (currentIndex != -1) outlineSections[currentIndex].level else {
            // Determine level from heading tag in bodyHtml: <span class="hX" role="heading">
            val snippet = bodyHtml.substring(startIdx, minOf(startIdx + 300, bodyHtml.length))
            val hlMatch = HEADING_LEVEL_SNIPPET_REGEX.find(snippet)
            if (hlMatch?.groupValues?.get(1)?.isNotEmpty() == true) {
                hlMatch.groupValues[1].toIntOrNull() ?: 1
            } else if (hlMatch?.groupValues?.get(2)?.isNotEmpty() == true) {
                maxOf(1, (hlMatch.groupValues[2].toIntOrNull() ?: 2) - 1)
            } else 1
        }

        // Slicing logic: Scan subsequent sections until the next section of level <= targetLevel
        // (or until the very first subsequent outline section when leadInOnly == true).
        var nextMatchIdx = -1
        if (currentIndex != -1 && currentIndex < outlineSections.size - 1) {
            for (nextIdx in (currentIndex + 1) until outlineSections.size) {
                val nextSec = outlineSections[nextIdx]
                if (leadInOnly || nextSec.level <= targetLevel) {
                    val nextEscapedId = Regex.escape(nextSec.id)
                    val nextStartTagRegex = Regex("""<\w+\s+[^>]*id=["']${nextEscapedId}["'][^>]*>""", setOf(RegexOption.IGNORE_CASE))
                    val nextMatch = nextStartTagRegex.find(bodyHtml, startIndex = startMatch.range.last + 1)
                    if (nextMatch != null) {
                        nextMatchIdx = nextMatch.range.first
                        break
                    }
                }
            }
        }

        return if (nextMatchIdx != -1) {
            bodyHtml.substring(startIdx, nextMatchIdx)
        } else {
            val referencesMatch = REFERENCE_HEADER_REGEX.find(bodyHtml, startIndex = startMatch.range.last + 1)
            if (referencesMatch != null) {
                bodyHtml.substring(startIdx, referencesMatch.range.first)
            } else {
                bodyHtml.substring(startIdx)
            }
        }
    }

    private fun htmlToMarkdown(html: String, titleLookup: (String) -> String = { it }): String {
        var s = html

        // Strip non-text scripts and stylesheets
        s = NON_TEXT_BLOCKS_REGEX.replace(s, "")

        // Strip huge client-side lookup tables in calculators (e.g., zip code arrays)
        s = SDI_LOOKUP_TABLES_REGEX.replace(s, "")

        // Convert UpToDate heading anchors to natural markdown heading levels (h1 -> #, h2 -> ##, ...)
        s = SPAN_HEADING_REGEX.replace(s) { match ->
            val level = match.groupValues[1].toIntOrNull()?.coerceIn(1, 6) ?: 1
            "\n\n${"#".repeat(level)} ${match.groupValues[2]}\n\n"
        }
        s = s.replace(HEADING_END_MARK_REGEX, " ")

        // Standard headings fallback
        s = s.replace(FALLBACK_H1_REGEX, "\n\n# ")
        s = s.replace(FALLBACK_H2_REGEX, "\n\n## ")
        s = s.replace(FALLBACK_H3_6_REGEX, "\n\n### ")

        // Definition lists (<dt>, <dd>)
        s = s.replace(DT_REGEX, "\n- **$1**: ")
        s = s.replace(DD_REGEX, "$1\n")

        // Bullet indentations
        s = s.replace(BULLET_INDENT_REGEX, "\n- ")
        s = s.replace(GLYPH_REGEX, " ")

        // Convert links to plain text (strip link wrappers, preserve clean anchor text for LLM usage)
        s = A_TAG_REGEX.replace(s) { match ->
            val href = match.groupValues[1]
            val rawText = match.groupValues[2].replace(STRIP_TAGS_REGEX, "").trim()
            if (rawText.isEmpty()) {
                val actionMatch = GRAPHIC_ACTION_REGEX.find(href)
                if (actionMatch != null) {
                    val jsonStr = actionMatch.groupValues[1]
                        .replace("&quot;", "\"").replace("&#39;", "'")
                    val idMatch = GRAPHIC_ID_REGEX.find(jsonStr)
                    val topicId = idMatch?.groupValues?.get(1)
                    if (topicId != null) {
                        return@replace titleLookup(topicId)
                    }
                }
                return@replace ""
            }

            rawText
        }

        // Tables
        s = convertHtmlTablesToMarkdown(s)

        // Block elements
        s = s.replace(UL_OL_START_REGEX, "\n")
        s = s.replace(UL_OL_END_REGEX, "\n")
        s = s.replace(LI_START_REGEX, "\n- ")
        s = s.replace(LI_END_REGEX, "")
        s = s.replace(P_REGEX, "\n\n")
        s = s.replace(BR_REGEX, "\n")
        s = s.replace(DIV_REGEX, "\n")

        s = ADJACENT_BOLD_REGEX.replace(s) { match ->
            val raw = match.value
            val wsStart = raw.indexOf('>') + 1
            val wsEnd = raw.lastIndexOf('<')
            if (wsStart >= wsEnd) {
                ""
            } else {
                val prev = s.getOrNull(match.range.first - 1)
                val next = s.getOrNull(match.range.last + 1)
                when {
                    prev == null || next == null -> ""
                    prev.isWhitespace() || next.isWhitespace() -> ""
                    prev in "([/" || (prev == '.' && next.isDigit()) || next in ":,;.)]%" -> ""
                    else -> " "
                }
            }
        }
        s = s.replace(STRONG_B_REGEX, "**")
        s = s.replace(EM_I_REGEX, "*")

        // Preserve scientific/unit/ion superscripts (10^9, m^2, Ca^2+) before stripping tags;
        // leave ordinals (5th), footnotes, and <sub> inline (PaCO2, Cmax).
        s = preserveExponentSuperscripts(s)

        s = s.replace(STRIP_TAGS_REGEX, "")

        // Strip footnote citation references like [1], [1,2], [1-3]
        s = s.replace(CITATION_BRACKETS_REGEX, "")

        // Decode HTML entities
        s = decodeHtmlEntities(s)

        // Normalize blank lines
        val lines = s.split("\n").map { it.trim() }
        val cleanedLines = mutableListOf<String>()
        for (line in lines) {
            if (line.isNotEmpty()) {
                cleanedLines.add(line)
            } else if (cleanedLines.isNotEmpty() && cleanedLines.last().isNotEmpty()) {
                cleanedLines.add("")
            }
        }
        return cleanedLines.joinToString("\n").trim()
    }

    private fun preserveExponentSuperscripts(html: String): String {
        if (!html.contains("<sup", ignoreCase = true)) return html
        val out = StringBuilder(html.length + 32)
        var cursor = 0
        for (m in SUP_TAG_REGEX.findAll(html)) {
            if (m.range.first > cursor) out.append(html, cursor, m.range.first)
            val innerRaw = m.groupValues[1]
            val innerPlain = STRIP_TAGS_REGEX.replace(innerRaw, "").trim()
            val shouldPrefixCaret = innerPlain.isNotEmpty() &&
                SUP_EXP_CONTENT_REGEX.matches(innerPlain) &&
                (
                    innerPlain.endsWith("+") || innerPlain.endsWith("-") || innerPlain.endsWith("−") ||
                        innerPlain.startsWith("-") || innerPlain.startsWith("−") || innerPlain.startsWith("+") ||
                        SUP_PREV_BASE_REGEX.containsMatchIn(
                            STRIP_TAGS_REGEX.replace(
                                html.substring(maxOf(0, m.range.first - 24), m.range.first),
                                ""
                            ).trimEnd()
                        )
                    )
            if (shouldPrefixCaret) {
                out.append('^').append(innerPlain)
            } else {
                out.append(innerRaw)
            }
            cursor = m.range.last + 1
        }
        if (cursor < html.length) out.append(html, cursor, html.length)
        return out.toString()
    }

    private fun convertHtmlTablesToMarkdown(html: String): String {
        if (!html.contains("<table", ignoreCase = true)) return html
        val out = StringBuilder(html.length)
        var cursor = 0
        while (cursor < html.length) {
            val openMatch = TABLE_OPEN_END_REGEX.find(html, cursor) ?: break
            out.append(html, cursor, openMatch.range.first)
            var depth = 1
            var scanPos = openMatch.range.last + 1
            var closeStart = -1
            var closeEnd = -1
            while (depth > 0) {
                val nextTag = TABLE_TAG_SCAN_REGEX.find(html, scanPos) ?: break
                if (nextTag.value.startsWith("</", ignoreCase = true)) {
                    depth--
                    if (depth == 0) {
                        closeStart = nextTag.range.first
                        closeEnd = nextTag.range.last + 1
                    }
                } else {
                    depth++
                }
                scanPos = nextTag.range.last + 1
            }
            if (closeStart == -1) {
                // Unclosed <table>: keep tail intact.
                out.append(html, openMatch.range.first, html.length)
                return out.toString()
            }
            val innerHtml = html.substring(openMatch.range.last + 1, closeStart)
            out.append(renderMarkdownTable(innerHtml, html.substring(openMatch.range.first, closeEnd)))
            cursor = closeEnd
        }
        if (cursor < html.length) out.append(html, cursor, html.length)
        return out.toString()
    }

    private fun flattenNestedTablesInline(cellHtml: String): String {
        if (!cellHtml.contains("<table", ignoreCase = true)) return cellHtml
        val out = StringBuilder(cellHtml.length)
        var cursor = 0
        while (cursor < cellHtml.length) {
            val openMatch = TABLE_OPEN_END_REGEX.find(cellHtml, cursor) ?: break
            out.append(cellHtml, cursor, openMatch.range.first)
            var depth = 1
            var scanPos = openMatch.range.last + 1
            var closeStart = -1
            var closeEnd = -1
            while (depth > 0) {
                val nextTag = TABLE_TAG_SCAN_REGEX.find(cellHtml, scanPos) ?: break
                if (nextTag.value.startsWith("</", ignoreCase = true)) {
                    depth--
                    if (depth == 0) {
                        closeStart = nextTag.range.first
                        closeEnd = nextTag.range.last + 1
                    }
                } else {
                    depth++
                }
                scanPos = nextTag.range.last + 1
            }
            if (closeStart == -1) {
                out.append(cellHtml, openMatch.range.first, cellHtml.length)
                return out.toString()
            }
            val inner = cellHtml.substring(openMatch.range.last + 1, closeStart)
            val rowTexts = extractTopLevelRows(inner).map { row ->
                row.map { (text, _, _) -> text }.filter { it.isNotEmpty() }.joinToString(" | ")
            }.filter { it.isNotEmpty() }
            out.append(" ").append(rowTexts.joinToString("; ")).append(" ")
            cursor = closeEnd
        }
        if (cursor < cellHtml.length) out.append(cellHtml, cursor, cellHtml.length)
        return out.toString()
    }

    /** Extract rows belonging strictly to this table (masking nested `<table>...</table>` ranges). */
    private fun extractTopLevelRows(tableInnerHtml: String): List<List<Triple<String, Int, Int>>> {
        val masked = if (tableInnerHtml.contains("<table", ignoreCase = true)) {
            val sb = StringBuilder(tableInnerHtml.length)
            var cursor = 0
            while (cursor < tableInnerHtml.length) {
                val openMatch = TABLE_OPEN_END_REGEX.find(tableInnerHtml, cursor) ?: break
                sb.append(tableInnerHtml, cursor, openMatch.range.first)
                val placeholderStart = openMatch.range.first
                var depth = 1
                var scanPos = openMatch.range.last + 1
                var closeEnd = tableInnerHtml.length
                while (depth > 0) {
                    val nextTag = TABLE_TAG_SCAN_REGEX.find(tableInnerHtml, scanPos) ?: break
                    if (nextTag.value.startsWith("</", ignoreCase = true)) {
                        depth--
                        if (depth == 0) closeEnd = nextTag.range.last + 1
                    } else {
                        depth++
                    }
                    scanPos = nextTag.range.last + 1
                }
                val nested = tableInnerHtml.substring(placeholderStart, closeEnd)
                sb.append(flattenNestedTablesInline(nested))
                cursor = closeEnd
            }
            if (cursor < tableInnerHtml.length) sb.append(tableInnerHtml, cursor, tableInnerHtml.length)
            sb.toString()
        } else {
            tableInnerHtml
        }

        val rows = ArrayList<List<Triple<String, Int, Int>>>()
        for (trMatch in TR_REGEX.findAll(masked)) {
            val cells = ArrayList<Triple<String, Int, Int>>()
            for (cellMatch in CELL_FULL_REGEX.findAll(trMatch.groupValues[1])) {
                val attrs = cellMatch.groupValues[2]
                val colspan = (COLSPAN_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 1).coerceIn(1, 20)
                val rowspan = (ROWSPAN_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 1).coerceIn(1, 50)
                var cellText = preserveExponentSuperscripts(cellMatch.groupValues[3])
                cellText = STRIP_TAGS_REGEX.replace(cellText, "")
                cellText = decodeHtmlEntities(cellText)
                cellText = cellText.replace(NEWLINE_REGEX, " ")
                cellText = cellText.replace(WHITESPACE_REGEX, " ")
                cellText = cellText.replace("|", "\\|").trim()
                cells.add(Triple(cellText, colspan, rowspan))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return rows
    }

    private fun renderMarkdownTable(tableInnerHtml: String, rawFallback: String): String {
        val rawRows = extractTopLevelRows(tableInnerHtml)
        if (rawRows.isEmpty()) return rawFallback

        val expandedRows = ArrayList<List<String>>(rawRows.size)
        val activeRowspans = HashMap<Int, Pair<String, Int>>() // colIdx -> (text, remainingRows)

        for (rawRow in rawRows) {
            val rowOut = ArrayList<String>()
            var col = 0
            var cellIdx = 0
            while (cellIdx < rawRow.size || activeRowspans.containsKey(col)) {
                val carried = activeRowspans[col]
                if (carried != null) {
                    rowOut.add(carried.first)
                    val rem = carried.second - 1
                    if (rem <= 0) activeRowspans.remove(col) else activeRowspans[col] = carried.first to rem
                    col++
                    continue
                }
                val (text, colspan, rowspan) = rawRow[cellIdx++]
                repeat(colspan) { spanOffset ->
                    val cellVal = if (spanOffset == 0) text else ""
                    rowOut.add(cellVal)
                    if (rowspan > 1) {
                        activeRowspans[col] = cellVal to (rowspan - 1)
                    }
                    col++
                }
            }
            // Drain any trailing active rowspans past the last explicit cell.
            val maxPendingCol = activeRowspans.keys.maxOrNull() ?: -1
            while (col <= maxPendingCol) {
                val carried = activeRowspans[col]
                if (carried != null) {
                    rowOut.add(carried.first)
                    val rem = carried.second - 1
                    if (rem <= 0) activeRowspans.remove(col) else activeRowspans[col] = carried.first to rem
                } else {
                    rowOut.add("")
                }
                col++
            }
            if (rowOut.isNotEmpty()) expandedRows.add(rowOut)
        }
        if (expandedRows.isEmpty()) return rawFallback

        val maxCols = expandedRows.maxOf { it.size }
        val sb = StringBuilder("\n\n")

        val header = expandedRows.first()
        sb.append("| ").append(header.padTo(maxCols, "").joinToString(" | ")).append(" |\n")

        val sep = List(maxCols) { "---" }
        sb.append("| ").append(sep.joinToString(" | ")).append(" |\n")

        for (row in expandedRows.drop(1)) {
            sb.append("| ").append(row.padTo(maxCols, "").joinToString(" | ")).append(" |\n")
        }
        sb.append("\n")
        return sb.toString()
    }

    private fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text

        var s = NAMED_ENTITY_REGEX.replace(text) { m ->
            ENTITY_LOOKUP[m.value] ?: m.value
        }

        if (s.contains("&#x", ignoreCase = true)) {
            s = HEX_ENTITY_REGEX.replace(s) { m ->
                m.groupValues[1].toIntOrNull(16)?.let { code ->
                    if (code in 32..65535) code.toChar().toString() else ""
                } ?: m.value
            }
        }

        if (s.contains("&#")) {
            s = DECIMAL_ENTITY_REGEX.replace(s) { m ->
                m.groupValues[1].toIntOrNull()?.let { code ->
                    if (code in 32..65535) code.toChar().toString() else ""
                } ?: m.value
            }
        }

        return s
    }

    private fun <T> List<T>.padTo(size: Int, default: T): List<T> {
        if (this.size >= size) return this
        return this + List(size - this.size) { default }
    }
}
