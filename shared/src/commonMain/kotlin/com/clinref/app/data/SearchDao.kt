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
        EMPTY
    }

    data class SearchQueryOutcome(
        val results: List<Map<String, String>> = emptyList(),
        val matchType: SearchMatchType = SearchMatchType.UNSET,
        val effectiveQuery: String = "",
        val droppedTokens: List<String> = emptyList()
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
    }
    fun getTopicTitle(topicId: String): String? {
        val clean = topicId.trim()
        val numericId = NUMERIC_ID_REGEX.find(clean)?.value ?: clean.removePrefix("topic-").removePrefix("Topic-")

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

        val unidexAvailable = try {
            dbManager.getUnidexDb()
            true
        } catch (_: Exception) {
            false
        }

        // 1. Try full query prefix first
        val fullResults = if (unidexAvailable) {
            getUnidexSuggestions(trimmed)
        } else {
            getQfSuggestions(trimmed)
        }
        if (fullResults.isNotEmpty()) return fullResults

        // 2. Apply replac rules (misspellings / stopwords) and gap-tolerant multi-token suggestions
        val rules = if (unidexAvailable) getReplacRules() else ReplacRules()
        val rawTokens = trimmed.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val fixedTokens = rawTokens.map { rules.misspellings[it] ?: it }
        val fixedFull = fixedTokens.joinToString(" ")
        if (unidexAvailable && fixedFull.isNotEmpty() && fixedFull != trimmed) {
            val fixedResults = getUnidexSuggestions(fixedFull)
            if (fixedResults.isNotEmpty()) return fixedResults
        }

        val tokens = fixedTokens.filter { it.isNotBlank() && it !in rules.stopwords }
        if (unidexAvailable && tokens.size >= 2) {
            val multiTokenSuggestions = findQueriesContainingTokens(tokens.take(3), includeHidden = false)
            if (multiTokenSuggestions.isNotEmpty()) return multiTokenSuggestions
        }

        if (tokens.isNotEmpty() && unidexAvailable) {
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
            val prefixResults = if (unidexAvailable) {
                getUnidexSuggestions(prefix)
            } else {
                getQfSuggestions(prefix)
            }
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

    private fun getQfSuggestions(query: String): List<String> {
        val db = dbManager.getQfDb()
        val queryLen = query.length

        val whereClause = when (queryLen) {
            1 -> "q1 = ?"
            2 -> "q2 = ?"
            3 -> "q3 = ?"
            else -> "q LIKE ?"
        }
        val param = if (queryLen <= 3) query else "$query%"

        val sql = """
            SELECT q as _id, u as word
            FROM qf
            WHERE $whereClause
            ORDER BY f DESC, q ASC
            LIMIT 30
        """

        return db.useQuery(
            sql,
            bind = { it.bindText(1, param) }
        ) { stmt -> stmt.getText(1) }
    }

    fun searchTopics(query: String, preference: String = "X"): List<Map<String, String>> =
        searchTopicsDetailed(query, preference).results

    fun searchTopicsDetailed(query: String, preference: String = "X"): SearchQueryOutcome {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) {
            return SearchQueryOutcome(matchType = SearchMatchType.EMPTY)
        }

        // 1. Direct exact match (never perturb working exact keys like "a1c")
        val primaryResults = searchUnidex(clean, preference)
        if (primaryResults.isNotEmpty()) {
            val filtered = primaryResults.filter { hasTopicAsset(it["topic_id"] ?: "") }
            if (filtered.isNotEmpty()) {
                return SearchQueryOutcome(
                    results = filtered,
                    matchType = SearchMatchType.EXACT,
                    effectiveQuery = clean
                )
            }
        }

        // 2. Replac normalization cascade: misspellings (M), stopwords (S), synonyms (=), fillers (F)
        val rules = getReplacRules()
        val rawTokens = clean.replace("-", " ").split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val fixedTokens = rawTokens.map { rules.misspellings[it] ?: it }
        val stopwordFreeTokens = fixedTokens.filter { it !in rules.stopwords }
        val fillerFreeTokens = stopwordFreeTokens.filter { it !in rules.fillers }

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
            val normResults = searchUnidex(candidate, preference)
            if (normResults.isNotEmpty()) {
                val filtered = normResults.filter { hasTopicAsset(it["topic_id"] ?: "") }
                if (filtered.isNotEmpty()) {
                    return SearchQueryOutcome(
                        results = filtered,
                        matchType = SearchMatchType.NORMALIZED,
                        effectiveQuery = candidate
                    )
                }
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
                val results = searchUnidex(cq, preference)
                if (results.isNotEmpty()) {
                    val filtered = results.filter { hasTopicAsset(it["topic_id"] ?: "") }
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

            // 3b. If 3+ tokens, try anchor + secondary token pair with gap tolerance
            if (weightedTokens.size >= 3 && weightedTokens[0].second > 0) {
                val anchor = weightedTokens[0].first
                val otherTokens = weightedTokens.drop(1).filter { it.first.length > 2 }.map { it.first }
                for (other in otherTokens) {
                    val pairQueries = findQueriesContainingTokens(listOf(anchor, other), includeHidden = false)
                    for (cq in pairQueries) {
                        val results = searchUnidex(cq, preference)
                        if (results.isNotEmpty()) {
                            val filtered = results.filter { hasTopicAsset(it["topic_id"] ?: "") }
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
            }

            // 3c. Gap-tolerant match directly on topic titles (e.g. "Pleural fluid eosinophilia")
            val titleHits = findTopicsByTitleTokens(significantTokens)
                .filter { hasTopicAsset(it["topic_id"] ?: "") }
            if (titleHits.isNotEmpty()) {
                return SearchQueryOutcome(
                    results = titleHits,
                    matchType = SearchMatchType.MULTI_TOKEN,
                    effectiveQuery = significantTokens.joinToString(" ")
                )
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
                    val results = searchUnidex(candidateQuery, preference)
                    if (results.isNotEmpty()) {
                        val filtered = results.filter { hasTopicAsset(it["topic_id"] ?: "") }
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
        }

        return SearchQueryOutcome(matchType = SearchMatchType.EMPTY, effectiveQuery = clean)
    }

    private fun searchUnidex(query: String, preference: String): List<Map<String, String>> {
        val db = dbManager.getUnidexDb()
        val sql = """
            SELECT q.qbtype, x.topic_hits as hits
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
            if (stmt.isNull(1)) null else stmt.getBlob(1)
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

    private fun hasTopicAsset(topicId: String): Boolean {
        if (topicId.isEmpty()) return false
        val numericId = NUMERIC_ID_REGEX.find(topicId.trim())?.value ?: topicId.trim().removePrefix("topic-").removePrefix("Topic-")
        return try {
            val db = dbManager.getAssetsDb()
            val exists = db.useQueryFirstOrNull(
                "SELECT 1 FROM topic_asset WHERE id = ? LIMIT 1",
                bind = { it.bindText(1, numericId) }
            ) { true }
            exists ?: false
        } catch (_: Exception) {
            false
        }
    }
}
