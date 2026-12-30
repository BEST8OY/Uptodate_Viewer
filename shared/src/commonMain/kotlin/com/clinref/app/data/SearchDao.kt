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
        val parentTopicTitle: String? = null,
        val fromAndQuery: Boolean = true
    )

    data class SearchQueryOutcome(
        val results: List<Map<String, String>> = emptyList(),
        val matchType: SearchMatchType = SearchMatchType.UNSET,
        val effectiveQuery: String = "",
        val droppedTokens: List<String> = emptyList(),
        val matchedSections: List<MatchedSectionHint> = emptyList(),
        val matchedTables: List<MatchedTableHint> = emptyList()
    )

    private data class ReplacDictionary(
        val single: Map<String, String> = emptyMap(),
        val phrases: Map<String, String> = emptyMap(),
        val maxPhraseWords: Int = 1
    ) {
        operator fun get(key: String): String? = single[key] ?: phrases[key]
        operator fun contains(key: String): Boolean = key in single || key in phrases
    }

    private data class ReplacRules(
        val stopwords: Set<String> = emptySet(),
        val misspellings: ReplacDictionary = ReplacDictionary(),
        val synonyms: ReplacDictionary = ReplacDictionary(),
        val fillers: Set<String> = emptySet()
    )

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
        val TABLE_REF_REGEX = Regex("""(?i)\b(?:table|tbl\.?)\s+(\d+[a-z]?)\b""")
        val NUMERIC_ID_REGEX = Regex("""\d+""")
        val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        val STEM_SUFFIXES = listOf(
            "ations", "ation", "ments", "ment", "ings", "ing", "ness",
            "ities", "ity", "ies", "ied", "ers", "er", "es", "ed", "ly", "e", "s"
        )
        const val FTS_MIN_AND_HITS = 5
        const val DEFAULT_SUGGESTIONS_LIMIT = 30
        const val DEFAULT_FULL_TEXT_LIMIT = 30
        const val DEFAULT_TOPIC_SECTIONS_FTS_LIMIT = 8
        const val FTS_HYBRID_POOL_LIMIT = 25
        const val FTS_EXTRA_TABLES_LIMIT = 4
        const val FTS_MAX_SECTION_HITS = 8
        const val FTS_INTERLEAVE_MIN_UNIDEX_RESULTS = 8
        const val FTS_MAX_TABLE_HITS = 4
        const val FTS_TOPIC_SCOPED_CANDIDATE_POOL = 24
        const val FTS_MAX_TERMS = 8
        const val FTS_TOPIC_SCOPED_MAX_TERMS = 6
        const val UNIDEX_MULTI_TOKEN_QUERY_LIMIT = 8
        const val UNIDEX_TITLE_FALLBACK_LIMIT = 20
        const val UNIDEX_ANCHOR_QUERY_LIMIT = 5
        const val UNIDEX_MAX_BLOB_HITS = 50
        const val DEFAULT_ENGL_EXPANSION_LIMIT = 3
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
            val singleMisspellings = HashMap<String, String>()
            val phraseMisspellings = HashMap<String, String>()
            var maxMisspellingWords = 1
            val singleSynonyms = HashMap<String, String>()
            val phraseSynonyms = HashMap<String, String>()
            var maxSynonymWords = 1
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
                        "M" -> if (replacement.isNotEmpty()) {
                            val normTokens = inword.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
                            if (normTokens.size > 1) {
                                phraseMisspellings[normTokens.joinToString(" ")] = replacement
                                if (normTokens.size > maxMisspellingWords) maxMisspellingWords = normTokens.size
                            } else {
                                singleMisspellings[inword] = replacement
                            }
                        }
                        "=" -> if (replacement.isNotEmpty()) {
                            val normTokens = inword.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
                            if (normTokens.size > 1) {
                                phraseSynonyms[normTokens.joinToString(" ")] = replacement
                                // Preserve exact hyphenated/raw key as well for direct full-query lookup
                                if (inword != normTokens.joinToString(" ")) {
                                    phraseSynonyms[inword] = replacement
                                }
                                if (normTokens.size > maxSynonymWords) maxSynonymWords = normTokens.size
                            } else {
                                singleSynonyms[inword] = replacement
                            }
                        }
                    }
                }
            }
            val rules = ReplacRules(
                stopwords = stopwords,
                misspellings = ReplacDictionary(singleMisspellings, phraseMisspellings, maxMisspellingWords),
                synonyms = ReplacDictionary(singleSynonyms, phraseSynonyms, maxSynonymWords),
                fillers = fillers
            )
            cachedReplacRules = rules
            rules
        } catch (_: Exception) {
            ReplacRules()
        }
    }

    private fun applyReplacDictionary(tokens: List<String>, dict: ReplacDictionary): List<String> {
        if (tokens.isEmpty() || (dict.single.isEmpty() && dict.phrases.isEmpty())) return tokens
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            var matched = false
            val maxLen = minOf(dict.maxPhraseWords, tokens.size - i)
            if (maxLen >= 2 && dict.phrases.isNotEmpty()) {
                for (len in maxLen downTo 2) {
                    val key = tokens.subList(i, i + len).joinToString(" ")
                    val repl = dict.phrases[key]
                    if (repl != null) {
                        repl.replace("-", " ").split(WHITESPACE_REGEX).filterTo(out) { it.isNotBlank() }
                        i += len
                        matched = true
                        break
                    }
                }
            }
            if (!matched) {
                val tok = tokens[i]
                val repl = dict.single[tok]
                if (repl != null) {
                    repl.replace("-", " ").split(WHITESPACE_REGEX).filterTo(out) { it.isNotBlank() }
                } else {
                    out.add(tok)
                }
                i++
            }
        }
        return out
    }

    private fun getTokensByClinicalWeight(tokens: List<String>): List<Pair<String, Int>> {
        val unique = tokens.distinct()
        if (unique.isEmpty()) return emptyList()
        return try {
            val db = dbManager.getUnidexDb()
            val weightMap = HashMap<String, Int>(unique.size)
            for (chunk in unique.chunked(200)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.useQuery(
                    "SELECT disp, max(weight) FROM query WHERE disp IN ($placeholders) GROUP BY disp",
                    bind = { stmt ->
                        chunk.forEachIndexed { idx, tok -> stmt.bindText(idx + 1, tok) }
                    }
                ) { stmt ->
                    weightMap[stmt.getText(0).lowercase()] = stmt.getLong(1).toInt()
                }
            }
            unique.map { tok -> tok to (weightMap[tok.lowercase()] ?: 0) }
                .sortedByDescending { it.second }
        } catch (_: Exception) {
            unique.map { it to 0 }
        }
    }

    private fun sanitizeLikeToken(token: String): String =
        token.replace("%", "").replace("_", "").trim()

    private fun findQueriesContainingTokens(
        tokens: List<String>,
        includeHidden: Boolean = false,
        limit: Int = UNIDEX_MULTI_TOKEN_QUERY_LIMIT
    ): List<String> {
        if (limit <= 0) return emptyList()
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
                ORDER BY hide IS NULL DESC, weight DESC, disp ASC LIMIT $limit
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
                LIMIT $UNIDEX_TITLE_FALLBACK_LIMIT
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
        val safeAnchor = sanitizeLikeToken(anchor).lowercase()
        if (safeAnchor.isEmpty()) return emptyList()
        return try {
            val db = dbManager.getUnidexDb()
            val (sql, bindFn) = when (safeAnchor.length) {
                1 -> "SELECT disp FROM query WHERE d1 = ? AND hide IS NULL ORDER BY weight DESC LIMIT $UNIDEX_ANCHOR_QUERY_LIMIT" to { stmt: androidx.sqlite.SQLiteStatement ->
                    stmt.bindText(1, safeAnchor)
                }
                2 -> "SELECT disp FROM query WHERE d2 = ? AND hide IS NULL ORDER BY weight DESC LIMIT $UNIDEX_ANCHOR_QUERY_LIMIT" to { stmt: androidx.sqlite.SQLiteStatement ->
                    stmt.bindText(1, safeAnchor)
                }
                else -> "SELECT disp FROM query WHERE d3 = ? AND disp LIKE ? AND hide IS NULL ORDER BY weight DESC LIMIT $UNIDEX_ANCHOR_QUERY_LIMIT" to { stmt: androidx.sqlite.SQLiteStatement ->
                    stmt.bindText(1, safeAnchor.take(3))
                    stmt.bindText(2, "$safeAnchor%")
                }
            }
            db.useQuery(sql, bind = bindFn) { stmt -> stmt.getText(0) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getSuggestions(query: String, limit: Int = DEFAULT_SUGGESTIONS_LIMIT): List<String> {
        val trimmed = query.trim().lowercase()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()

        try {
            dbManager.getUnidexDb()
        } catch (_: Exception) {
            return emptyList()
        }

        // 1. Try full query prefix first
        val fullResults = getUnidexSuggestions(trimmed, limit)
        if (fullResults.isNotEmpty()) return fullResults

        // 2. Apply replac rules (including multi-word M / = phrases) and gap-tolerant multi-token suggestions
        val rules = getReplacRules()
        val rawTokens = trimmed.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val fixedTokens = applyReplacDictionary(rawTokens, rules.misspellings)
        val fixedFull = fixedTokens.joinToString(" ")
        if (fixedFull.isNotEmpty() && fixedFull != trimmed) {
            val fixedResults = getUnidexSuggestions(fixedFull, limit)
            if (fixedResults.isNotEmpty()) return fixedResults
        }

        val tokens = fixedTokens.filter { it.isNotBlank() && it !in rules.stopwords }
        if (tokens.size >= 2) {
            val multiTokenSuggestions = findQueriesContainingTokens(
                tokens.take(3),
                includeHidden = false,
                limit = minOf(UNIDEX_MULTI_TOKEN_QUERY_LIMIT, limit)
            )
            if (multiTokenSuggestions.isNotEmpty()) return multiTokenSuggestions
        }

        if (tokens.isNotEmpty()) {
            val weightedTokens = getTokensByClinicalWeight(tokens)
            for ((token, weight) in weightedTokens) {
                if (weight > 0) {
                    val wordResults = getUnidexSuggestions(token, limit)
                    if (wordResults.isNotEmpty()) return wordResults
                }
            }
        }

        // 3. Try progressively shorter word prefixes
        val words = fixedTokens
        for (i in words.size - 1 downTo 1) {
            val prefix = words.subList(0, i).joinToString(" ")
            val prefixResults = getUnidexSuggestions(prefix, limit)
            if (prefixResults.isNotEmpty()) return prefixResults
        }

        // 4. Canonical query.engl alias suggestions when visible prefixes return empty
        val englLimit = minOf(DEFAULT_ENGL_EXPANSION_LIMIT, limit)
        val englCandidates = (
            lookupUnidexEnglStrings(trimmed, limit = englLimit) +
                if (fixedFull.isNotEmpty() && fixedFull != trimmed) {
                    lookupUnidexEnglStrings(fixedFull, limit = englLimit)
                } else {
                    emptyList()
                }
            ).distinct()
        for (engl in englCandidates) {
            val englResults = getUnidexSuggestions(engl, limit)
            if (englResults.isNotEmpty()) return englResults.take(limit)
        }
        return englCandidates.take(limit)
    }

    private fun getUnidexSuggestions(query: String, limit: Int = DEFAULT_SUGGESTIONS_LIMIT): List<String> {
        if (limit <= 0) return emptyList()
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
            LIMIT ?
        """

        return db.useQuery(
            sql,
            bind = {
                it.bindText(1, param)
                it.bindLong(2, limit.toLong())
            }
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

    private fun normalizeQueryTokens(clean: String, splitNonAlnum: Boolean = false): NormalizedQuery {
        val rules = getReplacRules()
        val rawTokens = if (splitNonAlnum) {
            clean.split(NON_ALNUM_REGEX).filter { it.isNotBlank() }
        } else {
            clean.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        }
        val fixedTokens = applyReplacDictionary(rawTokens, rules.misspellings)
        val stopwordFreeTokens = fixedTokens.filter { it !in rules.stopwords }
        val fillerFreeTokens = stopwordFreeTokens.filter { it !in rules.fillers }
        val significantFtsTokens = (fillerFreeTokens.ifEmpty { stopwordFreeTokens }).distinct()
        return NormalizedQuery(rules, fixedTokens, stopwordFreeTokens, fillerFreeTokens, significantFtsTokens)
    }

    fun searchTopicsDetailed(
        query: String,
        preference: String = "X",
        includeSnippets: Boolean = true,
        includeTables: Boolean = true
    ): SearchQueryOutcome {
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
            includeSnippets = includeSnippets,
            limit = FTS_HYBRID_POOL_LIMIT
        )
        val baseTableHits = if (includeTables) ftsOutcome.hits.filter { it.kind == 2 } else emptyList()
        val baseAndTables = baseTableHits.filter { it.fromAndQuery }
        val extraTableHits = if (!includeTables || baseAndTables.size >= 2) {
            emptyList()
        } else {
            searchFtsWithAndFallback(
                tokens = norm.significantFtsTokens,
                preference = preference,
                includeMedia = false,
                includeSnippets = includeSnippets,
                limit = FTS_EXTRA_TABLES_LIMIT,
                kindsOverride = "d.kind = 2"
            ).hits
        }
        val minOrOverlap = minOf(2, norm.significantFtsTokens.size)
        val rawDirectTables = (baseTableHits + extraTableHits).distinctBy { it.entityId }
        val andTableHits = rawDirectTables.filter { it.fromAndQuery }
        val orTableCandidates = rawDirectTables.filter { !it.fromAndQuery }
        val qualifiedOrTableHits = if (includeTables && orTableCandidates.isNotEmpty() && minOrOverlap >= 2) {
            filterTablesByMinTokenOverlap(orTableCandidates, norm.significantFtsTokens, minOrOverlap)
        } else {
            emptyList()
        }
        val directTableHits = (andTableHits + qualifiedOrTableHits).distinctBy { it.entityId }
        if (ftsOutcome.hits.isEmpty() && directTableHits.isEmpty()) {
            return unidexOutcome
        }

        val allFtsHits = (ftsOutcome.hits.filter { it.kind != 2 || (includeTables && it.fromAndQuery) } + andTableHits)
            .distinctBy { Triple(it.kind, it.entityId, it.sectionId ?: "") }
        val ftsTopicRows = extractTopicRowsFromFts(allFtsHits)
        val interleaveFts = ftsOutcome.matchedAllTokens && (
            unidexOutcome.droppedTokens.isNotEmpty() ||
                unidexOutcome.matchType == SearchMatchType.ANCHOR_FALLBACK ||
                unidexOutcome.results.size >= FTS_INTERLEAVE_MIN_UNIDEX_RESULTS
            )
        val mergedRows = mergeUniqueTopicRows(unidexOutcome.results, ftsTopicRows, interleaveFts = interleaveFts)
        val sectionCandidates = ftsOutcome.hits
            .asSequence()
            .filter { it.kind == 1 && !it.sectionId.isNullOrBlank() && it.fromAndQuery }
            .distinctBy { it.entityId to it.sectionId }
            .toList()
        val topRawHit = sectionCandidates.minByOrNull { it.rawScore }
        val topWeighted = sectionCandidates.take(FTS_MAX_SECTION_HITS - 1).toMutableList()
        if (topRawHit != null && topWeighted.none { it.entityId == topRawHit.entityId && it.sectionId == topRawHit.sectionId }) {
            topWeighted.add(topRawHit)
        }
        val matchedSections = topWeighted
            .take(FTS_MAX_SECTION_HITS)
            .map { hit ->
                MatchedSectionHint(
                    topicId = hit.entityId,
                    topicTitle = hit.topicTitle,
                    sectionId = hit.sectionId.orEmpty(),
                    heading = hit.heading,
                    snippet = hit.snippet,
                    topicSubtype = hit.topicSubtype
                )
            }
        val matchedTables = if (!includeTables) {
            emptyList()
        } else {
            val linkedTableHints = resolveLinkedTablesForSections(matchedSections)
            val andDirectHints = directTableHits
                .filter { it.fromAndQuery }
                .map { hit ->
                    MatchedTableHint(
                        graphicId = hit.entityId,
                        title = hit.topicTitle,
                        parentTopicId = hit.parentTopicId,
                        parentTopicTitle = hit.parentTopicTitle,
                        snippet = hit.snippet
                    )
                }
            val orDirectHints = directTableHits
                .filter { !it.fromAndQuery }
                .map { hit ->
                    MatchedTableHint(
                        graphicId = hit.entityId,
                        title = hit.topicTitle,
                        parentTopicId = hit.parentTopicId,
                        parentTopicTitle = hit.parentTopicTitle,
                        snippet = hit.snippet
                    )
                }
            // Priority: AND-matched tables -> linked (table N) tables from matchedSections -> qualified OR-matched tables.
            (andDirectHints + linkedTableHints + orDirectHints)
                .distinctBy { it.graphicId }
                .take(FTS_MAX_TABLE_HITS)
        }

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

        // 2. Replac normalization cascade: misspellings (M, including multi-word), stopwords (S), synonyms (=), fillers (F), and query.engl
        val normalizedCandidates = linkedSetOf<String>()
        normalizedCandidates.add(fixedTokens.joinToString(" "))
        normalizedCandidates.add(stopwordFreeTokens.joinToString(" "))
        normalizedCandidates.add(fillerFreeTokens.joinToString(" "))
        rules.synonyms[clean]?.let { normalizedCandidates.add(it) }
        val stopwordFreeStr = stopwordFreeTokens.joinToString(" ")
        rules.synonyms[stopwordFreeStr]?.let { normalizedCandidates.add(it) }
        val synonymTokens = applyReplacDictionary(stopwordFreeTokens, rules.synonyms)
        normalizedCandidates.add(synonymTokens.joinToString(" "))
        val fillerSynonymTokens = applyReplacDictionary(fillerFreeTokens, rules.synonyms)
        normalizedCandidates.add(fillerSynonymTokens.joinToString(" "))
        lookupUnidexEnglStrings(clean, limit = 2).forEach { normalizedCandidates.add(it) }
        if (stopwordFreeStr.isNotBlank() && stopwordFreeStr != clean) {
            lookupUnidexEnglStrings(stopwordFreeStr, limit = 2).forEach { normalizedCandidates.add(it) }
        }
        val baseEnglTokens = fillerFreeTokens.ifEmpty { stopwordFreeTokens }
        val englSubstitutedTokenLists = mutableListOf<List<String>>()
        if (baseEnglTokens.size >= 2) {
            for ((idx, tok) in baseEnglTokens.take(4).withIndex()) {
                val englList = lookupUnidexEnglStrings(tok, maxTermLength = 16, limit = 2)
                for (engl in englList) {
                    val replaced = baseEnglTokens.toMutableList()
                    replaced[idx] = engl
                    normalizedCandidates.add(replaced.joinToString(" "))
                    val expandedTokens = replaced.flatMap { it.replace("-", " ").split(WHITESPACE_REGEX) }
                        .filter { it.length >= 2 }
                    if (expandedTokens.size >= 2) englSubstitutedTokenLists.add(expandedTokens)
                }
            }
        }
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

            // 3c. Gap-tolerant match using query.engl-substituted tokens (e.g., "benadryl overdose" -> "diphenhydramine ...")
            for (englTokens in englSubstitutedTokenLists.take(3)) {
                val englQueries = (
                    findQueriesContainingTokens(englTokens, includeHidden = false) +
                        findQueriesContainingTokens(englTokens, includeHidden = true)
                    ).distinct()
                for (cq in englQueries) {
                    val filtered = searchUnidexValid(cq, preference)
                    if (filtered.isNotEmpty()) {
                        return SearchQueryOutcome(
                            results = filtered,
                            matchType = SearchMatchType.MULTI_TOKEN,
                            effectiveQuery = cq
                        )
                    }
                }
            }

            // 3d. Gap-tolerant match directly on topic titles (only when Audience.ALL and FTS5 is absent)
            if (preference.equals("X", ignoreCase = true) && !dbManager.hasFtsDb()) {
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
            tokens.size >= 2
    }

    fun searchFts(
        query: String,
        preference: String = "X",
        includeMedia: Boolean = true,
        includeSnippets: Boolean = true,
        highlightMatches: Boolean = false,
        limit: Int = DEFAULT_FULL_TEXT_LIMIT
    ): List<FtsSearchHit> {
        val clean = query.trim().lowercase()
        if (clean.isEmpty() || limit <= 0 || !dbManager.hasFtsDb()) return emptyList()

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

    /**
     * Topic-scoped two-tier FTS5 section search (`d.kind = 1 AND d.entity_id = ?`) using
     * body-prioritized BM25 `(0.0, 4.0, 3.0)`:
     * - Tier 1: Strict AND over active Stage-1 [searchQuery] tokens (when provided)
     * - Tier 2: Clinically weighted [question] tokens with synonym/shorthand expansion
     *   and >= 2 distinct token overlap verification when >= 2 query tokens exist.
     */
    fun searchTopicSectionsFts(
        topicId: String,
        question: String,
        searchQuery: String = "",
        limit: Int = DEFAULT_TOPIC_SECTIONS_FTS_LIMIT
    ): List<MatchedSectionHint> {
        val cleanTopicId = extractNumericId(topicId).ifBlank { topicId.trim() }
        val ftsDb = dbManager.getFtsDbOrNull() ?: return emptyList()
        if (cleanTopicId.isEmpty() || limit <= 0) return emptyList()

        val rules = getReplacRules()
        val expansionCache = HashMap<String, List<List<String>>>()
        val results = mutableListOf<MatchedSectionHint>()
        val seenSectionIds = HashSet<String>()

        fun appendHits(hits: List<MatchedSectionHint>) {
            for (hit in hits) {
                if (hit.sectionId.isNotBlank() && seenSectionIds.add(hit.sectionId)) {
                    results.add(hit)
                    if (results.size >= limit) break
                }
            }
        }

        // Tier 1: Strict AND over active Stage-1 search query inside this topic
        val cleanSearch = searchQuery.trim().lowercase()
        val tier1Hints = if (cleanSearch.isNotEmpty()) {
            val searchTokens = normalizeQueryTokens(cleanSearch).significantFtsTokens
            val andExpr = buildTopicScopedMatchExpr(searchTokens, rules = rules, expansionCache = expansionCache, useOr = false, maxTerms = FTS_TOPIC_SCOPED_MAX_TERMS)
            if (andExpr.isNotEmpty()) {
                queryTopicScopedSections(
                    ftsDb = ftsDb,
                    topicId = cleanTopicId,
                    matchExpr = andExpr,
                    limit = limit
                ).map { it.hint }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        // Tier 2: Clinically weighted question tokens (punct-clean before replac) with >= 2 overlap.
        // Tier-2 patient/question hits are prioritized ahead of generic Tier-1 hits so broad search queries never starve them.
        val cleanQuestion = question.trim().lowercase()
        if (cleanQuestion.isEmpty()) {
            appendHits(tier1Hints)
            return results
        }

        val qTokensRaw = normalizeQueryTokens(cleanQuestion, splitNonAlnum = true)
            .significantFtsTokens
            .filter { tok -> tok.length >= 2 && !tok.all { it.isDigit() } }

        if (qTokensRaw.isNotEmpty()) {
            val weighted = getTokensByClinicalWeight(qTokensRaw)
            val precomputedScores = weighted.map { (tok, w) ->
                val hasDbExpansion = tok in rules.synonyms ||
                    expandedTokenAlternatives(tok, rules, expansionCache).size > 1
                Triple(tok, if (w > 0 || hasDbExpansion) w + 1 else 0, tok.length)
            }.sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }.thenByDescending { it.third })
                .map { it.first }
                .take(FTS_TOPIC_SCOPED_MAX_TERMS)

            if (precomputedScores.isNotEmpty()) {
                val orExpr = buildTopicScopedMatchExpr(precomputedScores, rules = rules, expansionCache = expansionCache, useOr = true, maxTerms = FTS_TOPIC_SCOPED_MAX_TERMS)
                if (orExpr.isNotEmpty()) {
                    val tier1SectionIds = tier1Hints.mapNotNull { it.sectionId.takeIf(String::isNotBlank) }.toHashSet()
                    val minOverlap = minOf(2, precomputedScores.size)
                    val termGroups = precomputedScores.map { tok -> expandedTokenAlternatives(tok, rules, expansionCache) }
                    val candidates = queryTopicScopedSections(
                        ftsDb = ftsDb,
                        topicId = cleanTopicId,
                        matchExpr = orExpr,
                        limit = FTS_TOPIC_SCOPED_CANDIDATE_POOL
                    )
                    val verified = candidates
                        .mapNotNull { cand ->
                            val hay = "${cand.hint.heading} ${cand.body}".lowercase()
                            val hayTokens = hay.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }.toHashSet()
                            val hayStems = hayTokens.mapTo(HashSet(hayTokens.size)) { stemWord(it) }
                            val overlap = termGroups.count { alts ->
                                alts.any { phrase ->
                                    phrase.all { word -> tokenMatchesHaystack(word, hayTokens, hayStems) }
                                }
                            }
                            if (overlap >= minOverlap) {
                                val inTier1 = if (cand.hint.sectionId in tier1SectionIds) 1 else 0
                                Triple(cand.hint, (overlap * 2) + inTier1, cand.score)
                            } else {
                                null
                            }
                        }
                        .sortedWith(compareByDescending<Triple<MatchedSectionHint, Int, Double>> { it.second }.thenBy { it.third })
                        .map { it.first }
                    appendHits(verified)
                }
            }
        }

        if (results.size < limit && tier1Hints.isNotEmpty()) {
            appendHits(tier1Hints)
        }
        return results
    }

    private fun stemWord(word: String): String {
        if (word.length <= 3) return word
        for (suf in STEM_SUFFIXES) {
            if (word.endsWith(suf) && word.length - suf.length >= 3) {
                return word.dropLast(suf.length)
            }
        }
        return word
    }

    private fun tokenMatchesHaystack(word: String, hayTokens: Set<String>, hayStems: Set<String>): Boolean {
        if (word in hayTokens) return true
        val wStem = stemWord(word)
        if (wStem in hayStems) return true
        if (wStem.length >= 7) {
            val prefix = wStem.take(minOf(6, wStem.length))
            if (hayTokens.any { it.startsWith(prefix) && kotlin.math.abs(it.length - wStem.length) <= 4 }) return true
        }
        return false
    }

    private data class TopicScopedSectionCandidate(
        val hint: MatchedSectionHint,
        val body: String,
        val score: Double
    )

    private fun lookupUnidexEnglStrings(
        term: String,
        maxTermLength: Int = 40,
        limit: Int = DEFAULT_ENGL_EXPANSION_LIMIT
    ): List<String> {
        val clean = term.trim().lowercase()
        if (clean.length < 2 || clean.length > maxTermLength || limit <= 0) return emptyList()
        return try {
            val db = dbManager.getUnidexDb()
            db.useQuery(
                """
                SELECT lower(engl) AS e, max(weight) AS mw
                FROM query
                WHERE engl IS NOT NULL
                  AND length(engl) <= 60
                  AND lower(engl) != ?
                  AND (disp = ? OR (disp >= ? AND disp < ?))
                GROUP BY e
                ORDER BY mw DESC
                LIMIT ?
                """.trimIndent(),
                bind = { stmt ->
                    stmt.bindText(1, clean)
                    stmt.bindText(2, clean)
                    stmt.bindText(3, "$clean (")
                    stmt.bindText(4, "$clean )")
                    stmt.bindLong(5, limit.toLong())
                }
            ) { stmt -> stmt.getText(0) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun lookupUnidexEnglExpansions(token: String): List<List<String>> {
        if (token.length < 2 || token.length > 10) return emptyList()
        return lookupUnidexEnglStrings(token, maxTermLength = 10, limit = 4).mapNotNull { engl ->
            engl.split(NON_ALNUM_REGEX).filter { it.length >= 2 }.takeIf { it.isNotEmpty() }
        }
    }

    private fun expandedTokenAlternatives(
        token: String,
        rules: ReplacRules,
        cache: MutableMap<String, List<List<String>>>
    ): List<List<String>> {
        val clean = token.lowercase().trim()
        cache[clean]?.let { return it }
        val alts = mutableListOf(listOf(clean))
        rules.synonyms[clean]?.let { syn ->
            val synWords = syn.split(NON_ALNUM_REGEX).filter { it.length >= 2 }
            if (synWords.isNotEmpty()) alts.add(synWords)
        }
        alts.addAll(lookupUnidexEnglExpansions(clean))
        val distinct = alts.distinct()
        cache[clean] = distinct
        return distinct
    }

    private fun buildTopicScopedMatchExpr(
        tokens: List<String>,
        rules: ReplacRules,
        expansionCache: MutableMap<String, List<List<String>>>,
        useOr: Boolean,
        maxTerms: Int
    ): String {
        val cleanTerms = tokens.flatMap { raw ->
            raw.lowercase()
                .split(NON_ALNUM_REGEX)
                .filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }
        }.distinct().take(maxTerms)
        if (cleanTerms.isEmpty()) return ""

        val clauses = cleanTerms.map { term ->
            val alts = expandedTokenAlternatives(term, rules, expansionCache)
            if (alts.size == 1) {
                "\"${alts.first().first()}\""
            } else {
                val renderedAlts = alts.map { words ->
                    if (words.size == 1) "\"${words.first()}\""
                    else "(" + words.joinToString(" AND ") { "\"$it\"" } + ")"
                }
                "(" + renderedAlts.joinToString(" OR ") + ")"
            }
        }
        val joiner = if (useOr) " OR " else " AND "
        return clauses.joinToString(joiner)
    }

    private fun queryTopicScopedSections(
        ftsDb: SQLiteConnection,
        topicId: String,
        matchExpr: String,
        limit: Int
    ): List<TopicScopedSectionCandidate> {
        if (limit <= 0) return emptyList()
        val sql = """
            SELECT
                d.section_id,
                d.topic_title,
                d.heading,
                snippet(clinref_fts, 2, '', '', '…', 18) AS snip,
                d.body,
                bm25(clinref_fts, 0.0, 4.0, 3.0) AS score
            FROM clinref_fts
            JOIN fts_docs d ON d.id = clinref_fts.rowid
            WHERE d.kind = 1
              AND d.entity_id = ?
              AND d.section_id IS NOT NULL
              AND clinref_fts MATCH ?
            ORDER BY score ASC
            LIMIT ?
        """.trimIndent()
        return try {
            ftsDb.useQuery(
                sql,
                bind = { stmt ->
                    stmt.bindText(1, topicId)
                    stmt.bindText(2, matchExpr)
                    stmt.bindLong(3, limit.toLong())
                }
            ) { stmt ->
                TopicScopedSectionCandidate(
                    hint = MatchedSectionHint(
                        topicId = topicId,
                        topicTitle = stmt.getText(1),
                        sectionId = stmt.getText(0),
                        heading = stmt.getText(2),
                        snippet = stmt.getText(3).trim()
                    ),
                    body = stmt.getText(4),
                    score = stmt.getDouble(5)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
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
        if (limit <= 0) return FtsExecutionResult(emptyList(), matchedAllTokens = false)
        val andQuery = buildFts5MatchQuery(tokens, useOr = false)
        if (andQuery.isEmpty()) return FtsExecutionResult(emptyList(), matchedAllTokens = false)

        val andHits = executeFts5Query(andQuery, preference, includeMedia, includeSnippets, limit, kindsOverride, highlightMatches, queryTokens = tokens)
            .map { it.copy(fromAndQuery = true) }
        if (andHits.size >= FTS_MIN_AND_HITS || tokens.size <= 1) {
            return FtsExecutionResult(andHits, matchedAllTokens = andHits.isNotEmpty())
        }

        val orQuery = buildFts5MatchQuery(tokens, useOr = true)
        if (orQuery.isEmpty() || orQuery == andQuery) {
            return FtsExecutionResult(andHits, matchedAllTokens = andHits.isNotEmpty())
        }
        val orHits = executeFts5Query(orQuery, preference, includeMedia, includeSnippets, limit, kindsOverride, highlightMatches, queryTokens = tokens)
            .map { it.copy(fromAndQuery = false) }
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
        }.distinct().take(FTS_MAX_TERMS)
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
        if (limit <= 0) return emptyList()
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
        while (i < hexString.length && topicIds.size < UNIDEX_MAX_BLOB_HITS) {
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

    private fun filterTablesByMinTokenOverlap(
        candidates: List<FtsSearchHit>,
        queryTokens: List<String>,
        minOverlap: Int
    ): List<FtsSearchHit> {
        val ftsDb = dbManager.getFtsDbOrNull() ?: return emptyList()
        val cleanQueryTerms = queryTokens
            .flatMap { it.lowercase().split(NON_ALNUM_REGEX) }
            .filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }
            .distinct()
        if (cleanQueryTerms.size < minOverlap) return emptyList()
        val queryStems = cleanQueryTerms.map { it to stemWord(it) }

        val ids = candidates.map { it.entityId }.distinct()
        val bodyById = HashMap<String, String>(ids.size)
        for (chunk in ids.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            try {
                ftsDb.useQuery(
                    "SELECT entity_id, body FROM fts_docs WHERE kind = 2 AND entity_id IN ($placeholders)",
                    bind = { stmt ->
                        chunk.forEachIndexed { idx, id -> stmt.bindText(idx + 1, id) }
                    }
                ) { stmt ->
                    bodyById[stmt.getText(0)] = stmt.getText(1)
                }
            } catch (_: Exception) {
                // Best-effort lookup; fall back to title/heading/snippet below
            }
        }

        return candidates.filter { hit ->
            val hay = "${hit.topicTitle} ${hit.heading} ${bodyById[hit.entityId] ?: hit.snippet}".lowercase()
            val hayTokens = hay.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }.toHashSet()
            val hayStems = hayTokens.mapTo(HashSet(hayTokens.size)) { stemWord(it) }
            val overlap = queryStems.count { (tok, stem) -> tok in hayTokens || stem in hayStems }
            overlap >= minOverlap
        }
    }

    internal fun resolveLinkedTablesForSections(
        matchedSections: List<MatchedSectionHint>
    ): List<MatchedTableHint> {
        if (matchedSections.isEmpty()) return emptyList()
        val ftsDb = dbManager.getFtsDbOrNull() ?: return emptyList()

        val refs = LinkedHashSet<Pair<String, String>>() // (topicId, normalized "table N")
        val topicTitleById = HashMap<String, String>(matchedSections.size)
        for (sec in matchedSections) {
            val tid = sec.topicId.trim()
            if (tid.isEmpty()) continue
            if (sec.topicTitle.isNotBlank()) {
                topicTitleById.putIfAbsent(tid, sec.topicTitle)
            }
            val scanText = if (sec.sectionId.isNotBlank()) {
                try {
                    ftsDb.useQueryFirstOrNull(
                        "SELECT body FROM fts_docs WHERE kind = 1 AND entity_id = ? AND section_id = ? LIMIT 1",
                        bind = { stmt ->
                            stmt.bindText(1, tid)
                            stmt.bindText(2, sec.sectionId)
                        }
                    ) { stmt -> stmt.getText(0) } ?: sec.snippet
                } catch (_: Exception) {
                    sec.snippet
                }
            } else {
                sec.snippet
            }
            if (scanText.isBlank()) continue
            for (match in TABLE_REF_REGEX.findAll(scanText)) {
                val label = "table ${match.groupValues[1].lowercase()}"
                refs.add(tid to label)
            }
        }
        if (refs.isEmpty()) return emptyList()

        val linked = mutableListOf<MatchedTableHint>()
        val seenGraphicIds = HashSet<String>()
        for ((topicId, tableLabel) in refs) {
            try {
                ftsDb.useQuery(
                    """
                    SELECT g.graphic_id, d.topic_title, d.heading
                    FROM graphic_topics g
                    JOIN fts_docs d ON d.entity_id = g.graphic_id AND d.kind = 2
                    WHERE g.topic_id = ? AND LOWER(g.table_label) = ?
                    LIMIT 2
                    """.trimIndent(),
                    bind = { stmt ->
                        stmt.bindText(1, topicId)
                        stmt.bindText(2, tableLabel)
                    }
                ) { stmt ->
                    val gid = stmt.getText(0).trim()
                    if (gid.isEmpty() || gid in BOILERPLATE_GRAPHIC_IDS || !seenGraphicIds.add(gid)) {
                        return@useQuery
                    }
                    val title = stmt.getText(1).ifBlank { stmt.getText(2) }.ifBlank { gid }
                    linked.add(
                        MatchedTableHint(
                            graphicId = gid,
                            title = title,
                            parentTopicId = topicId,
                            parentTopicTitle = topicTitleById[topicId] ?: getTopicTitle(topicId) ?: topicId,
                            snippet = "Referenced as $tableLabel in matched section"
                        )
                    )
                }
            } catch (_: Exception) {
                // Best-effort linked-table enrichment
            }
        }
        return linked
    }
}
