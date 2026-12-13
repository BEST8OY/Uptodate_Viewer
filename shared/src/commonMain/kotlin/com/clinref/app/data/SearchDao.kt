package com.clinref.app.data

import androidx.sqlite.SQLiteConnection
import com.clinref.app.domain.ai.AiJsonUtils
import com.clinref.shared.db.useQuery
import com.clinref.shared.db.useQueryFirstOrNull

class SearchDao(
    private val dbManager: DatabaseManager
) {
    enum class SearchMatchType {
        UNSET,
        EXACT,
        NORMALIZED,
        MULTI_TOKEN,
        ANCHOR_FALLBACK,
        FTS_HYBRID,
        EMPTY
    }

    data class FtsSearchHit(
        val kind: Int,
        val entityId: String,
        val sectionId: String?,
        val topicSubtype: String,
        val topicTitle: String,
        val heading: String,
        val score: Double,
        val rawScore: Double = score,
        val snippet: String = "",
        val parentTopicId: String? = null,
        val parentTopicTitle: String? = null
    )

    data class SearchQueryOutcome(
        val results: List<Map<String, String>> = emptyList(),
        val matchType: SearchMatchType = SearchMatchType.UNSET,
        val effectiveQuery: String = "",
        val droppedTokens: List<String> = emptyList(),
        val matchedSections: List<MatchedSectionHint> = emptyList(),
        val matchedTables: List<MatchedTableHint> = emptyList()
    )

    private data class ReplacRules(
        val stopwords: Set<String> = emptySet(),
        val misspellings: Map<String, String> = emptyMap(),
        val synonyms: Map<String, String> = emptyMap(),
        val fillers: Set<String> = emptySet()
    )

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
        val NUMERIC_ID_REGEX = Regex("""\d+""")
        val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        val TABLE_INTENT_TOKENS = setOf(
            "table", "tables", "food", "foods", "fiber", "score", "scores",
            "criteria", "staging", "classification", "comparison", "chart", "regimen", "regimens"
        )
        const val FTS_MIN_AND_HITS = 5
    }

    fun hasFtsDatabase(): Boolean = dbManager.hasFtsDb()
    fun getTopicTitle(topicId: String): String? {
        val numericId = extractNumericId(topicId)

        return try {
            val db = dbManager.getUnidexDb()
            db.useQueryFirstOrNull(
                "SELECT title FROM topic WHERE topic_id = ? LIMIT 1",
                bind = { it.bindText(1, numericId) }
            ) { stmt ->
                stmt.getText(0).let { AiJsonUtils.cleanHtmlText(it) }.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    @Volatile
    private var cachedReplacRules: ReplacRules? = null

    private fun getReplacRules(): ReplacRules {
        cachedReplacRules?.let { return it }
        return try {
            val db = dbManager.getUnidexDb()
            val stopwords = HashSet<String>()
            val misspellings = HashMap<String, String>()
            val synonyms = HashMap<String, String>()
            val fillers = HashSet<String>()
            db.useQuery(
                "SELECT rtype, inword, replacmnt FROM replac"
            ) { stmt ->
                val rtype = stmt.getText(0).trim()
                val inword = stmt.getText(1).lowercase().trim()
                val replacement = stmt.getText(2).lowercase().trim()
                if (inword.isNotEmpty()) {
                    when (rtype) {
                        "S" -> stopwords.add(inword)
                        "F" -> fillers.add(inword)
                        "M" -> if (replacement.isNotEmpty()) misspellings[inword] = replacement
                        "=" -> if (replacement.isNotEmpty()) synonyms[inword] = replacement
                    }
                }
            }
            val rules = ReplacRules(stopwords, misspellings, synonyms, fillers)
            cachedReplacRules = rules
            rules
        } catch (_: Exception) {
            ReplacRules()
        }
    }

    private fun getTokensByClinicalWeight(tokens: List<String>): List<Pair<String, Int>> {
        return try {
            val db = dbManager.getUnidexDb()
            tokens.map { token ->
                val weight = try {
                    db.useQueryFirstOrNull(
                        "SELECT max(weight) FROM query WHERE disp = ?",
                        bind = { it.bindText(1, token) }
                    ) { stmt -> stmt.getLong(0).toInt() } ?: 0
                } catch (_: Exception) { 0 }
                token to weight
            }.sortedByDescending { it.second }
        } catch (_: Exception) {
            tokens.map { it to 0 }
        }
    }

    private fun sanitizeLikeToken(token: String): String =
        token.replace("%", "").replace("_", "").trim()

    private fun findQueriesContainingTokens(tokens: List<String>, includeHidden: Boolean = false): List<String> {
        val safeTokens = tokens.map(::sanitizeLikeToken).filter { it.length >= 2 }.distinct().take(4)
        if (safeTokens.isEmpty()) return emptyList()
        val likeClauses = safeTokens.joinToString(" AND ") { "disp LIKE ?" }
        val hideClause = if (includeHidden) "" else "AND hide IS NULL "
        return try {
            val db = dbManager.getUnidexDb()
            db.useQuery(
                """
                SELECT disp FROM query
                WHERE $likeClauses $hideClause
                ORDER BY hide IS NULL DESC, weight DESC, disp ASC LIMIT 8
                """,
                bind = { stmt ->
                    safeTokens.forEachIndexed { index, tok ->
                        stmt.bindText(index + 1, "%$tok%")
                    }
                }
            ) { stmt -> stmt.getText(0) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun findTopicsByTitleTokens(tokens: List<String>): List<Map<String, String>> {
        val safeTokens = tokens.map(::sanitizeLikeToken).filter { it.length >= 3 }.distinct().take(4)
        if (safeTokens.size < 2) return emptyList()
        val likeClauses = safeTokens.joinToString(" AND ") { "title LIKE ?" }
        return try {
            val db = dbManager.getUnidexDb()
            db.useQuery(
                """
                SELECT topic_id, title FROM topic
                WHERE $likeClauses
                LIMIT 20
                """,
                bind = { stmt ->
                    safeTokens.forEachIndexed { index, tok ->
                        stmt.bindText(index + 1, "%$tok%")
                    }
                }
            ) { stmt ->
                mapOf(
                    "topic_id" to stmt.getText(0),
                    "title" to stmt.getText(1)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun findQueriesByAnchor(anchor: String): List<String> {
        val safeAnchor = sanitizeLikeToken(anchor)
        if (safeAnchor.isEmpty()) return emptyList()
        return try {
            val db = dbManager.getUnidexDb()
            db.useQuery(
                """
                SELECT disp FROM query 
                WHERE disp LIKE ? AND hide IS NULL 
                ORDER BY weight DESC LIMIT 5
                """,
                bind = { it.bindText(1, "$safeAnchor%") }
            ) { stmt -> stmt.getText(0) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getSuggestions(query: String): List<String> {
        val trimmed = query.trim().lowercase()
        if (trimmed.isEmpty()) return emptyList()

        try {
            dbManager.getUnidexDb()
        } catch (_: Exception) {
            return emptyList()
        }

        // 1. Try full query prefix first
        val fullResults = getUnidexSuggestions(trimmed)
        if (fullResults.isNotEmpty()) return fullResults

        // 2. Apply replac rules (misspellings / stopwords) and gap-tolerant multi-token suggestions
        val rules = getReplacRules()
        val rawTokens = trimmed.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val fixedTokens = rawTokens.map { rules.misspellings[it] ?: it }
        val fixedFull = fixedTokens.joinToString(" ")
        if (fixedFull.isNotEmpty() && fixedFull != trimmed) {
            val fixedResults = getUnidexSuggestions(fixedFull)
            if (fixedResults.isNotEmpty()) return fixedResults
        }

        val tokens = fixedTokens.filter { it.isNotBlank() && it !in rules.stopwords }
        if (tokens.size >= 2) {
            val multiTokenSuggestions = findQueriesContainingTokens(tokens.take(3), includeHidden = false)
            if (multiTokenSuggestions.isNotEmpty()) return multiTokenSuggestions
        }

        if (tokens.isNotEmpty()) {
            val weightedTokens = getTokensByClinicalWeight(tokens)
            for ((token, weight) in weightedTokens) {
                if (weight > 0) {
                    val wordResults = getUnidexSuggestions(token)
                    if (wordResults.isNotEmpty()) return wordResults
                }
            }
        }

        // 3. Try progressively shorter word prefixes
        val words = fixedTokens
        for (i in words.size - 1 downTo 1) {
            val prefix = words.subList(0, i).joinToString(" ")
            val prefixResults = getUnidexSuggestions(prefix)
            if (prefixResults.isNotEmpty()) return prefixResults
        }

        return emptyList()
    }

    private fun getUnidexSuggestions(query: String): List<String> {
        val db = dbManager.getUnidexDb()
        val queryLen = query.length

        val (whereClause, param) = when (queryLen) {
            1 -> "d1 = ?" to query
            2 -> "d2 = ?" to query
            3 -> "d3 = ?" to query
            else -> "disp LIKE ?" to "$query%"
        }

        val sql = """
            SELECT disp as word, weight
            FROM query
            WHERE hide IS NULL AND $whereClause
            ORDER BY weight DESC, disp ASC
            LIMIT 30
        """

        return db.useQuery(
            sql,
            bind = { it.bindText(1, param) }
        ) { stmt -> stmt.getText(0) }
    }

    fun searchTopics(query: String, preference: String = "X"): List<Map<String, String>> =
        searchTopicsDetailed(query, preference).results

    private data class NormalizedQuery(
        val rules: ReplacRules,
        val fixedTokens: List<String>,
        val stopwordFreeTokens: List<String>,
        val fillerFreeTokens: List<String>,
        val significantFtsTokens: List<String>
    )

    private fun normalizeQueryTokens(clean: String): NormalizedQuery {
        val rules = getReplacRules()
        val rawTokens = clean.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val fixedTokens = rawTokens.map { rules.misspellings[it] ?: it }
        val stopwordFreeTokens = fixedTokens.filter { it !in rules.stopwords }
        val fillerFreeTokens = stopwordFreeTokens.filter { it !in rules.fillers }
        val significantFtsTokens = (fillerFreeTokens.ifEmpty { stopwordFreeTokens }).distinct()
        return NormalizedQuery(rules, fixedTokens, stopwordFreeTokens, fillerFreeTokens, significantFtsTokens)
    }

    fun searchTopicsDetailed(query: String, preference: String = "X"): SearchQueryOutcome {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) {
            return SearchQueryOutcome(matchType = SearchMatchType.EMPTY)
        }

        val norm = normalizeQueryTokens(clean)
        val unidexOutcome = searchUnidexCascade(
            clean = clean,
            preference = preference,
            rules = norm.rules,
            fixedTokens = norm.fixedTokens,
            stopwordFreeTokens = norm.stopwordFreeTokens,
            fillerFreeTokens = norm.fillerFreeTokens
        )

        if (!shouldTriggerFts(unidexOutcome.matchType, norm.significantFtsTokens)) {
            return unidexOutcome
        }

        val ftsOutcome = searchFtsWithAndFallback(
            tokens = norm.significantFtsTokens,
            preference = preference,
            includeMedia = false,
            includeSnippets = true,
            limit = 25
        )
        val baseTableHits = ftsOutcome.hits.filter { it.kind == 2 }
        val tableHits = if (baseTableHits.size >= 2) {
            baseTableHits
        } else {
            val extraTables = searchFtsWithAndFallback(
                tokens = norm.significantFtsTokens,
                preference = preference,
                includeMedia = false,
                includeSnippets = true,
                limit = 4,
                kindsOverride = "d.kind = 2"
            ).hits
            (baseTableHits + extraTables).distinctBy { it.entityId }
        }
        if (ftsOutcome.hits.isEmpty() && tableHits.isEmpty()) {
            return unidexOutcome
        }

        val allFtsHits = (ftsOutcome.hits + tableHits)
            .distinctBy { Triple(it.kind, it.entityId, it.sectionId ?: "") }
        val ftsTopicRows = extractTopicRowsFromFts(allFtsHits)
        val interleaveFts = ftsOutcome.matchedAllTokens && (
            unidexOutcome.droppedTokens.isNotEmpty() ||
                unidexOutcome.matchType == SearchMatchType.ANCHOR_FALLBACK ||
                unidexOutcome.results.size >= 8
            )
        val mergedRows = mergeUniqueTopicRows(unidexOutcome.results, ftsTopicRows, interleaveFts = interleaveFts)
        val sectionCandidates = ftsOutcome.hits
            .asSequence()
            .filter { it.kind == 1 && !it.sectionId.isNullOrBlank() }
            .distinctBy { it.entityId to it.sectionId }
            .toList()
        val topRawHit = sectionCandidates.minByOrNull { it.rawScore }
        val topWeighted = sectionCandidates.take(7).toMutableList()
        if (topRawHit != null && topWeighted.none { it.entityId == topRawHit.entityId && it.sectionId == topRawHit.sectionId }) {
            topWeighted.add(topRawHit)
        }
        val matchedSections = topWeighted
            .take(8)
            .map { hit ->
                MatchedSectionHint(
                    topicId = hit.entityId,
                    topicTitle = hit.topicTitle,
                    sectionId = hit.sectionId.orEmpty(),
                    heading = hit.heading,
                    snippet = hit.snippet
                )
            }
        val matchedTables = tableHits
            .asSequence()
            .distinctBy { it.entityId }
            .take(4)
            .map { hit ->
                MatchedTableHint(
                    graphicId = hit.entityId,
                    title = hit.topicTitle,
                    parentTopicId = hit.parentTopicId,
                    parentTopicTitle = hit.parentTopicTitle,
                    snippet = hit.snippet
                )
            }
            .toList()

        val finalMatchType = when {
            unidexOutcome.matchType == SearchMatchType.EMPTY && mergedRows.isNotEmpty() -> SearchMatchType.FTS_HYBRID
            else -> unidexOutcome.matchType
        }
        val finalDropped = unidexOutcome.droppedTokens

        return SearchQueryOutcome(
            results = mergedRows,
            matchType = finalMatchType,
            effectiveQuery = unidexOutcome.effectiveQuery.ifBlank { clean },
            droppedTokens = finalDropped,
            matchedSections = matchedSections,
            matchedTables = matchedTables
        )
    }

    private fun searchUnidexCascade(
        clean: String,
        preference: String,
        rules: ReplacRules,
        fixedTokens: List<String>,
        stopwordFreeTokens: List<String>,
        fillerFreeTokens: List<String>
    ): SearchQueryOutcome {
        // 1. Direct exact match (never perturb working exact keys like "a1c")
        val primaryFiltered = searchUnidexValid(clean, preference)
        if (primaryFiltered.isNotEmpty()) {
            return SearchQueryOutcome(
                results = primaryFiltered,
                matchType = SearchMatchType.EXACT,
                effectiveQuery = clean
            )
        }

        // 2. Replac normalization cascade: misspellings (M), stopwords (S), synonyms (=), fillers (F)
        val normalizedCandidates = linkedSetOf<String>()
        normalizedCandidates.add(fixedTokens.joinToString(" "))
        normalizedCandidates.add(stopwordFreeTokens.joinToString(" "))
        normalizedCandidates.add(fillerFreeTokens.joinToString(" "))
        rules.synonyms[clean]?.let { normalizedCandidates.add(it) }
        val stopwordFreeStr = stopwordFreeTokens.joinToString(" ")
        rules.synonyms[stopwordFreeStr]?.let { normalizedCandidates.add(it) }
        val tokenSynonymTokens = stopwordFreeTokens.map { rules.synonyms[it] ?: it }
        normalizedCandidates.add(tokenSynonymTokens.joinToString(" "))
        normalizedCandidates.remove("")
        normalizedCandidates.remove(clean)

        for (candidate in normalizedCandidates) {
            val filtered = searchUnidexValid(candidate, preference)
            if (filtered.isNotEmpty()) {
                return SearchQueryOutcome(
                    results = filtered,
                    matchType = SearchMatchType.NORMALIZED,
                    effectiveQuery = candidate
                )
            }
        }

        // 3. Gap-tolerant multi-token matching BEFORE single-token anchor fallback
        val tokens = fillerFreeTokens.ifEmpty { stopwordFreeTokens }
        if (tokens.size >= 2) {
            val weightedTokens = getTokensByClinicalWeight(tokens)
            val significantTokens = weightedTokens.map { it.first }.filter { it.length >= 2 }

            // 3a. All significant tokens in curated unidex.query (supports gaps like "pleural fluid eosinophilia")
            val allTokenQueries = (
                findQueriesContainingTokens(significantTokens, includeHidden = false) +
                    findQueriesContainingTokens(significantTokens, includeHidden = true)
                ).distinct()
            for (cq in allTokenQueries) {
                val filtered = searchUnidexValid(cq, preference)
                if (filtered.isNotEmpty()) {
                    val dropped = significantTokens.filter { tok -> !cq.contains(tok, ignoreCase = true) }
                    return SearchQueryOutcome(
                        results = filtered,
                        matchType = SearchMatchType.MULTI_TOKEN,
                        effectiveQuery = cq,
                        droppedTokens = dropped
                    )
                }
            }

            // 3b. If 3+ tokens, try anchor + secondary token pair with gap tolerance
            if (weightedTokens.size >= 3 && weightedTokens[0].second > 0) {
                val anchor = weightedTokens[0].first
                val otherTokens = weightedTokens.drop(1).filter { it.first.length > 2 }.map { it.first }
                for (other in otherTokens) {
                    val pairQueries = findQueriesContainingTokens(listOf(anchor, other), includeHidden = false)
                    for (cq in pairQueries) {
                        val filtered = searchUnidexValid(cq, preference)
                        if (filtered.isNotEmpty()) {
                            val dropped = significantTokens.filter { tok -> !cq.contains(tok, ignoreCase = true) }
                            return SearchQueryOutcome(
                                results = filtered,
                                matchType = SearchMatchType.MULTI_TOKEN,
                                effectiveQuery = cq,
                                droppedTokens = dropped
                            )
                        }
                    }
                }
            }

            // 3c. Gap-tolerant match directly on topic titles (only when Audience.ALL is active; topic table has no pref)
            if (preference.equals("X", ignoreCase = true)) {
                val titleHits = filterExistingTopicAssets(findTopicsByTitleTokens(significantTokens))
                if (titleHits.isNotEmpty()) {
                    return SearchQueryOutcome(
                        results = titleHits,
                        matchType = SearchMatchType.MULTI_TOKEN,
                        effectiveQuery = significantTokens.joinToString(" ")
                    )
                }
            }
        }

        // 4. Single-token clinical-weight anchor fallback (explicitly marks dropped tokens)
        if (tokens.isNotEmpty()) {
            val weightedTokens = getTokensByClinicalWeight(tokens)
            if (weightedTokens.isNotEmpty() && weightedTokens[0].second > 0) {
                val anchor = weightedTokens[0].first
                val droppedTokens = weightedTokens.drop(1)
                    .map { it.first }
                    .filter { it.length >= 2 && it != anchor }
                val anchorQueries = findQueriesByAnchor(anchor)
                for (candidateQuery in anchorQueries) {
                    val filtered = searchUnidexValid(candidateQuery, preference)
                    if (filtered.isNotEmpty()) {
                        return SearchQueryOutcome(
                            results = filtered,
                            matchType = SearchMatchType.ANCHOR_FALLBACK,
                            effectiveQuery = candidateQuery,
                            droppedTokens = droppedTokens
                        )
                    }
                }
            }
        }

        return SearchQueryOutcome(matchType = SearchMatchType.EMPTY, effectiveQuery = clean)
    }

    private data class FtsExecutionResult(
        val hits: List<FtsSearchHit>,
        val matchedAllTokens: Boolean
    )

    private fun shouldTriggerFts(matchType: SearchMatchType, tokens: List<String>): Boolean {
        if (!dbManager.hasFtsDb() || tokens.isEmpty()) return false
        return matchType == SearchMatchType.EMPTY ||
            matchType == SearchMatchType.ANCHOR_FALLBACK ||
            tokens.size >= 2 ||
            tokens.any { it in TABLE_INTENT_TOKENS }
    }

    fun searchFts(
        query: String,
        preference: String = "X",
        includeMedia: Boolean = true,
        includeSnippets: Boolean = true,
        highlightMatches: Boolean = false,
        limit: Int = 30
    ): List<FtsSearchHit> {
        val clean = query.trim().lowercase()
        if (clean.isEmpty() || !dbManager.hasFtsDb()) return emptyList()

        val tokens = normalizeQueryTokens(clean).significantFtsTokens
        return searchFtsWithAndFallback(
            tokens = tokens,
            preference = preference,
            includeMedia = includeMedia,
            includeSnippets = includeSnippets,
            highlightMatches = highlightMatches,
            limit = limit
        ).hits
    }

    fun getTopicsForGraphic(graphicId: String): List<Map<String, String>> {
        val ftsDb = dbManager.getFtsDbOrNull() ?: return emptyList()
        val cleanId = graphicId.trim().removePrefix("Graphic-").removePrefix("graphic-")
        if (cleanId.isEmpty()) return emptyList()

        val topicIds = try {
            ftsDb.useQuery(
                "SELECT topic_id FROM graphic_topics WHERE graphic_id = ?",
                bind = { it.bindText(1, cleanId) }
            ) { stmt -> stmt.getText(0) }
        } catch (_: Exception) {
            emptyList()
        }
        if (topicIds.isEmpty()) return emptyList()

        val resolved = topicIds.map { tid ->
            mapOf(
                "topic_id" to tid,
                "title" to (getTopicTitle(tid) ?: tid)
            )
        }
        return filterExistingTopicAssets(resolved)
    }

    private fun searchFtsWithAndFallback(
        tokens: List<String>,
        preference: String,
        includeMedia: Boolean,
        includeSnippets: Boolean,
        limit: Int,
        kindsOverride: String? = null,
        highlightMatches: Boolean = false
    ): FtsExecutionResult {
        val andQuery = buildFts5MatchQuery(tokens, useOr = false)
        if (andQuery.isEmpty()) return FtsExecutionResult(emptyList(), matchedAllTokens = false)

        val andHits = executeFts5Query(andQuery, preference, includeMedia, includeSnippets, limit, kindsOverride, highlightMatches, queryTokens = tokens)
        if (andHits.size >= FTS_MIN_AND_HITS || tokens.size <= 1) {
            return FtsExecutionResult(andHits, matchedAllTokens = andHits.isNotEmpty())
        }

        val orQuery = buildFts5MatchQuery(tokens, useOr = true)
        if (orQuery.isEmpty() || orQuery == andQuery) {
            return FtsExecutionResult(andHits, matchedAllTokens = andHits.isNotEmpty())
        }
        val orHits = executeFts5Query(orQuery, preference, includeMedia, includeSnippets, limit, kindsOverride, highlightMatches, queryTokens = tokens)
        val merged = (andHits + orHits)
            .distinctBy { Triple(it.kind, it.entityId, it.sectionId ?: "") }
            .take(limit)
        return FtsExecutionResult(merged, matchedAllTokens = andHits.isNotEmpty())
    }

    internal fun buildFts5MatchQuery(tokens: List<String>, useOr: Boolean): String {
        val cleanTerms = tokens.flatMap { raw ->
            raw.lowercase()
                .split(NON_ALNUM_REGEX)
                .filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }
        }.distinct().take(8)
        if (cleanTerms.isEmpty()) return ""
        val joiner = if (useOr) " OR " else " AND "
        return cleanTerms.joinToString(joiner) { term -> "\"$term\"" }
    }

    private fun executeFts5Query(
        matchExpr: String,
        preference: String,
        includeMedia: Boolean,
        includeSnippets: Boolean,
        limit: Int,
        kindsOverride: String? = null,
        highlightMatches: Boolean = false,
        queryTokens: List<String> = emptyList()
    ): List<FtsSearchHit> {
        val ftsDb = dbManager.getFtsDbOrNull() ?: return emptyList()
        val kindsClause = kindsOverride ?: if (includeMedia) "d.kind IN (1, 2, 3, 4)" else "d.kind IN (1, 2, 3)"
        val audienceClause = when (preference.uppercase()) {
            "I" -> "AND d.topic_subtype IN ('medical_patient', 'medical_basics', 'drug_patient', 'calc_patient', 'graphic_table', 'graphic_figure', 'graphic_picture')"
            "A" -> "AND d.topic_subtype NOT IN ('medical_patient', 'medical_basics', 'drug_patient', 'calc_patient', 'drug_pediatric')"
            "P" -> "AND d.topic_subtype NOT IN ('medical_patient', 'medical_basics', 'drug_patient', 'calc_patient')"
            else -> ""
        }
        val snippetSelect = when {
            includeSnippets && highlightMatches -> "snippet(clinref_fts, 2, char(1), char(2), '…', 18) AS snip"
            includeSnippets -> "snippet(clinref_fts, 2, '', '', '…', 18) AS snip"
            else -> "'' AS snip"
        }

        val sql = """
            SELECT
                d.kind,
                d.entity_id,
                d.section_id,
                d.topic_subtype,
                d.topic_title,
                d.heading,
                bm25(clinref_fts, 10.0, 6.0, 1.0) * (
                    CASE d.topic_subtype
                        WHEN 'medical_review' THEN 1.15
                        WHEN 'medical_society_guidelines' THEN 1.15
                        WHEN 'calc_professional' THEN 1.15
                        WHEN 'drug_general' THEN 1.10
                        WHEN 'graphic_table' THEN 1.10
                        WHEN 'drug_pediatric' THEN 1.05
                        WHEN 'medical_basics' THEN 0.90
                        WHEN 'medical_patient' THEN 0.85
                        ELSE 1.0
                    END
                ) AS weighted_score,
                $snippetSelect,
                bm25(clinref_fts, 10.0, 6.0, 1.0) AS raw_score
            FROM clinref_fts
            JOIN fts_docs d ON d.id = clinref_fts.rowid
            WHERE $kindsClause $audienceClause AND clinref_fts MATCH ?
            ORDER BY weighted_score ASC
            LIMIT ?
        """.trimIndent()

        val rawHits = try {
            ftsDb.useQuery(
                sql,
                bind = { stmt ->
                    stmt.bindText(1, matchExpr)
                    stmt.bindLong(2, limit.toLong())
                }
            ) { stmt ->
                FtsSearchHit(
                    kind = stmt.getLong(0).toInt(),
                    entityId = stmt.getText(1),
                    sectionId = if (stmt.isNull(2)) null else stmt.getText(2),
                    topicSubtype = stmt.getText(3),
                    topicTitle = stmt.getText(4),
                    heading = stmt.getText(5),
                    score = stmt.getDouble(6),
                    rawScore = stmt.getDouble(8),
                    snippet = stmt.getText(7).trim()
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }

        if (rawHits.isEmpty()) return emptyList()
        val graphicIds = rawHits.filter { it.kind == 2 || it.kind == 4 }.map { it.entityId }.distinct()
        val parentMap = resolvePrimaryParentsForGraphics(ftsDb, graphicIds, queryTokens)

        return rawHits.map { hit ->
            if (hit.kind == 2 || hit.kind == 4) {
                val parent = parentMap[hit.entityId]
                hit.copy(parentTopicId = parent?.first, parentTopicTitle = parent?.second)
            } else {
                hit
            }
        }
    }

    private fun resolvePrimaryParentsForGraphics(
        ftsDb: SQLiteConnection,
        graphicIds: List<String>,
        queryTokens: List<String> = emptyList()
    ): Map<String, Pair<String, String>> {
        if (graphicIds.isEmpty()) return emptyMap()
        val cleanTokens = queryTokens
            .flatMap { it.lowercase().split(NON_ALNUM_REGEX) }
            .filter { it.length >= 3 }
            .distinct()
        val candidatesByGraphic = HashMap<String, MutableList<Pair<String, Int>>>(graphicIds.size)
        for (chunk in graphicIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            try {
                ftsDb.useQuery(
                    """
                    SELECT graphic_id, topic_id, CASE topic_subtype
                        WHEN 'medical_review' THEN 0
                        WHEN 'medical_society_guidelines' THEN 1
                        WHEN 'drug_general' THEN 2
                        WHEN 'medical_patient' THEN 3
                        WHEN 'medical_basics' THEN 4
                        ELSE 5
                    END AS subtype_rank
                    FROM graphic_topics
                    WHERE graphic_id IN ($placeholders)
                    ORDER BY subtype_rank ASC
                    """.trimIndent(),
                    bind = { stmt ->
                        chunk.forEachIndexed { idx, gid -> stmt.bindText(idx + 1, gid) }
                    }
                ) { stmt ->
                    val gid = stmt.getText(0)
                    val tid = stmt.getText(1)
                    val subtypeRank = stmt.getLong(2).toInt()
                    candidatesByGraphic.getOrPut(gid) { mutableListOf() }.add(tid to subtypeRank)
                }
            } catch (_: Exception) {
                // Best-effort parent attribution
            }
        }
        val titleCache = HashMap<String, String>()
        val result = HashMap<String, Pair<String, String>>(candidatesByGraphic.size)
        for ((gid, candidates) in candidatesByGraphic) {
            if (candidates.isEmpty()) continue
            if (cleanTokens.isEmpty() || candidates.size == 1) {
                val tid = candidates.first().first
                val title = titleCache.getOrPut(tid) { getTopicTitle(tid) ?: tid }
                result[gid] = tid to title
                continue
            }
            var bestTid = candidates.first().first
            var bestTitle = ""
            var bestMatches = -1
            var bestSubtypeRank = Int.MAX_VALUE
            for ((tid, subtypeRank) in candidates) {
                val title = titleCache.getOrPut(tid) { getTopicTitle(tid) ?: tid }
                val lowerTitle = title.lowercase()
                val matches = cleanTokens.count { tok -> lowerTitle.contains(tok) }
                if (matches > bestMatches || (matches == bestMatches && subtypeRank < bestSubtypeRank)) {
                    bestTid = tid
                    bestTitle = title
                    bestMatches = matches
                    bestSubtypeRank = subtypeRank
                }
            }
            result[gid] = bestTid to bestTitle
        }
        return result
    }

    private fun extractTopicRowsFromFts(hits: List<FtsSearchHit>): List<Map<String, String>> {
        val candidates = LinkedHashMap<String, Map<String, String>>()
        for (hit in hits) {
            when (hit.kind) {
                1, 3 -> if (!candidates.containsKey(hit.entityId)) {
                    candidates[hit.entityId] = mapOf(
                        "topic_id" to hit.entityId,
                        "title" to hit.topicTitle
                    )
                }
                2 -> {
                    val parentId = hit.parentTopicId ?: continue
                    if (!candidates.containsKey(parentId)) {
                        candidates[parentId] = mapOf(
                            "topic_id" to parentId,
                            "title" to (hit.parentTopicTitle ?: getTopicTitle(parentId) ?: parentId)
                        )
                    }
                }
            }
        }
        return filterExistingTopicAssets(candidates.values.toList())
    }

    private fun mergeUniqueTopicRows(
        primary: List<Map<String, String>>,
        secondary: List<Map<String, String>>,
        interleaveFts: Boolean = false
    ): List<Map<String, String>> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val orderedSource = if (interleaveFts) {
            primary.take(2) + secondary.take(2) + primary.drop(2) + secondary.drop(2)
        } else {
            primary + secondary
        }
        val seen = HashSet<String>(primary.size + secondary.size)
        val merged = ArrayList<Map<String, String>>(primary.size + secondary.size)
        for (row in orderedSource) {
            val id = row["topic_id"] ?: continue
            if (seen.add(id)) merged.add(row)
        }
        return merged
    }

    private fun searchUnidexValid(query: String, preference: String): List<Map<String, String>> =
        filterExistingTopicAssets(searchUnidex(query, preference))

    private fun searchUnidex(query: String, preference: String): List<Map<String, String>> {
        val db = dbManager.getUnidexDb()
        val sql = """
            SELECT x.topic_hits
            FROM query q, query_topic x
            WHERE q.disp = ? AND x.nqid = q.nqid AND x.pref = ?
        """

        val hitsBlob = db.useQueryFirstOrNull(
            sql,
            bind = {
                it.bindText(1, query)
                it.bindText(2, preference)
            }
        ) { stmt ->
            if (stmt.isNull(0)) null else stmt.getBlob(0)
        }

        return if (hitsBlob != null) {
            parseHitsBlob(db, hitsBlob)
        } else {
            emptyList()
        }
    }

    private fun parseHitsBlob(db: SQLiteConnection, hitsBlob: ByteArray): List<Map<String, String>> {
        val hexString = hitsBlob.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase() }
        val topicIds = mutableListOf<String>()
        val orderingCase = mutableListOf<String>()

        var i = 4
        var rank = 0
        while (i < hexString.length) {
            val chunk = hexString.substring(i, minOf(i + 8, hexString.length))
            if (chunk.length < 8) break
            try {
                val topicId = chunk.toLong(16).toString()
                topicIds.add(topicId)
                orderingCase.add("WHEN $topicId THEN $rank")
                rank++
            } catch (_: NumberFormatException) { }
            i += 8
        }

        if (topicIds.isEmpty()) return emptyList()

        val idsStr = topicIds.joinToString(",")
        val caseStr = orderingCase.joinToString(" ")

        val sql = """
            SELECT topic_id, title
            FROM topic
            WHERE topic_id IN ($idsStr)
            ORDER BY CASE topic_id $caseStr END
        """

        return db.useQuery(sql) { stmt ->
            mapOf(
                "topic_id" to stmt.getText(0),
                "title" to stmt.getText(1)
            )
        }
    }

    private fun extractNumericId(topicId: String): String {
        val trimmed = topicId.trim()
        return NUMERIC_ID_REGEX.find(trimmed)?.value ?: trimmed.removePrefix("topic-").removePrefix("Topic-")
    }

    private fun filterExistingTopicAssets(rows: List<Map<String, String>>): List<Map<String, String>> {
        if (rows.isEmpty()) return emptyList()
        val numericIds = rows.mapNotNull { row ->
            val rawId = row["topic_id"].orEmpty()
            if (rawId.isEmpty()) null else extractNumericId(rawId).takeIf { it.isNotEmpty() }
        }.distinct()
        if (numericIds.isEmpty()) return emptyList()

        val existingIds = HashSet<String>(numericIds.size)
        try {
            val db = dbManager.getAssetsDb()
            for (chunk in numericIds.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.useQuery(
                    "SELECT id FROM topic_asset WHERE id IN ($placeholders)",
                    bind = { stmt ->
                        chunk.forEachIndexed { idx, id -> stmt.bindText(idx + 1, id) }
                    }
                ) { stmt ->
                    existingIds.add(stmt.getText(0))
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        return rows.filter { row ->
            val rawId = row["topic_id"].orEmpty()
            rawId.isNotEmpty() && extractNumericId(rawId) in existingIds
        }
    }
}
