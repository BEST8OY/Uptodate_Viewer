package com.clinref.app.domain.embeddings

import com.clinref.app.data.EmbeddingDao
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.SearchDao
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.domain.ai.PlannedQuery
import com.clinref.app.domain.ai.PlannedRetrieval
import com.clinref.app.domain.ai.QueryScope
import kotlin.time.TimeSource

data class PlannedCandidateSection(
    val key: String,
    val topicId: String,
    val topicTitle: String,
    val topicSubtype: String,
    val sectionId: String,
    val heading: String,
    val excerpt: String,
    val score: Float,
    val queryOrigin: String,
    val fullMarkdown: String,
    val ok: Boolean = true
)

data class PlannedCandidateTable(
    val key: String,
    val graphicId: String,
    val title: String,
    val parentTopicId: String,
    val excerpt: String,
    val score: Float,
    val queryOrigin: String,
    val fromM1: Boolean = false,
    val fullMarkdown: String,
    val ok: Boolean = true
)

data class PlannedQueryTelemetry(
    val query: String,
    val scope: QueryScope,
    val matchType: String,
    val maxTopicSim: Float
)

data class PlannedCandidatePool(
    val sections: List<PlannedCandidateSection>,
    val tables: List<PlannedCandidateTable>,
    val searchResponses: List<SearchTopicsResponse>,
    val mode: String,
    val totalMs: Long,
    val filteredHandouts: Int = 0,
    val filteredDrugs: Int = 0,
    val inlineTablesAdded: Int = 0,
    val relatedBoostedTopics: Int = 0,
    val linkedCalcsAdded: Int = 0,
    val perQuery: List<PlannedQueryTelemetry> = emptyList()
)

/** Output of a single local hybrid retrieval pass (used by UI SearchViewModel). */
data class LocalHybridOutcome(
    val rankedTopicIds: List<String>,
    val topicHitsById: Map<String, VectorHit>,
    val topSections: List<VectorHit>,
    val topTables: List<VectorHit>,
    val isLowConfidence: Boolean,
    val maxTopicSim: Float
)

/**
 * Shared fail-open orchestration layer wrapping [EmbeddingDao] and [QueryEmbedder].
 *
 * Uses the locked Milestone 3 defaults (`EmbeddingTask.SEARCH` single-vector reuse,
 * mixed-dim `256-d` topics/sections/`graphic_algorithm` + `768-d` tables/calcs,
 * `top-30` Tier-2 shortlist, `K_sec = 4`, `K_tbl = 2..4`, advisory `< 0.76`).
 *
 * Note: [searchUiMedia] accesses `kind = 4` (`graphic_algorithm`) and is strictly
 * for UI search (`SearchViewModel`). Never invoke it from AI tools or `ClinicalOrchestrator`.
 */
class SemanticRetrievalService(
    private val embeddingDao: EmbeddingDao,
    private val queryEmbedder: QueryEmbedder,
    val config: HybridFusionConfig = HybridFusionConfig()
) {
    val isTier1Ready: Boolean
        get() = queryEmbedder.isAvailable && embeddingDao.getStatus().hasTier1

    val isTier2Ready: Boolean
        get() = queryEmbedder.isAvailable && embeddingDao.getStatus().hasTier2Sections

    val isUiMediaReady: Boolean
        get() = queryEmbedder.isAvailable && embeddingDao.getStatus().hasUiMedia

    /** Embed [query] once using `EmbeddingTask.SEARCH` at native `768-d` (slice in-memory for MRL). */
    suspend fun embedSearchVector768(query: String): FloatArray? {
        if (!queryEmbedder.isAvailable || query.isBlank()) return null
        return try {
            queryEmbedder.embedQuery(
                query = query,
                task = EmbeddingTask.SEARCH,
                outputDim = queryEmbedder.nativeDim
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Run calibrated Tier 1 + Tier 2 hybrid ranking and zero-LLM triage over a precomputed `768-d` vector. */
    fun rerankTopicsAndSections(
        lexical: List<LexicalTopicCandidate>,
        matchType: SearchDao.SearchMatchType,
        queryVec768: FloatArray
    ): LocalHybridOutcome {
        val status = embeddingDao.getStatus()
        val topicDim = status.dimByKind["topic"] ?: 256
        val q256 = if (queryVec768.size > topicDim) {
            VectorMath.truncateMrl(queryVec768, topicDim)
        } else {
            queryVec768
        }

        val semTopics = embeddingDao.searchTopics(q256, limit = config.topicCandidatePool)
        val semCalcs = embeddingDao.searchCalculators(queryVec768, limit = 12)
        val semTables = embeddingDao.searchTables(queryVec768, limit = 16)

        val tier1 = HybridSearchRanker.fuseTopics(
            lexical = lexical,
            semanticTopics = semTopics,
            matchType = matchType,
            semanticCalcs = semCalcs,
            config = config
        )

        val shortlist30 = tier1.rankedIds.take(config.tier2ShortlistSize)
        val secHits = if (status.hasTier2Sections && shortlist30.isNotEmpty()) {
            embeddingDao.searchSectionsForTopics(shortlist30, q256, limit = 24)
        } else {
            emptyList()
        }

        val finalTopicIds = HybridSearchRanker.applyTier2SectionBoost(
            tier1 = tier1,
            lexical = lexical,
            sectionHits = secHits,
            matchType = matchType,
            config = config
        )

        val topicHitsById = HashMap<String, VectorHit>(semTopics.size + semCalcs.size)
        semTopics.forEach { topicHitsById.putIfAbsent(it.topicId, it) }
        semCalcs.forEach { topicHitsById.putIfAbsent(it.id, it) }

        val topSections = HybridSearchRanker.collapseSubsumedPublic(secHits).take(6)

        return LocalHybridOutcome(
            rankedTopicIds = finalTopicIds,
            topicHitsById = topicHitsById,
            topSections = topSections,
            topTables = semTables,
            isLowConfidence = tier1.isLowConfidence,
            maxTopicSim = tier1.maxSemanticSim
        )
    }

    /** Rank sections inside a single topic (for `enrichOverviewForOffMode` & reader section-jump). */
    fun rankSectionsInTopic(
        topicId: String,
        queryVec768: FloatArray,
        limit: Int = 8
    ): List<VectorHit> {
        if (topicId.isBlank() || !embeddingDao.getStatus().hasTier2Sections) return emptyList()
        return embeddingDao.searchSectionsForTopics(listOf(topicId), queryVec768, limit = limit)
    }

    /**
     * Rank **UI-only** `kind = 4` (`graphic_algorithm`) vectors.
     * Strictly for UI search; never call from AI tools or `ClinicalOrchestrator`.
     */
    fun searchUiMedia(queryVec768: FloatArray, limit: Int = 12): List<VectorHit> {
        if (!embeddingDao.getStatus().hasUiMedia) return emptyList()
        return embeddingDao.searchUiMedia(queryVec768, limit = limit)
    }

    /** Compute max-pooled `768-d` cosine similarity for specific M1 linked graphic table IDs. */
    fun scoreTablesById(tableIds: Collection<String>, queryVec768: FloatArray): Map<String, Float> =
        embeddingDao.scoreTablesById(tableIds, queryVec768)

    /** Look up DB-grounded `topic_subtype` for a topic ID without SQL I/O. */
    fun getTopicSubtype(topicId: String): String =
        embeddingDao.getTopicSubtype(topicId)

    /**
     * Execute decomposed subqueries via subtype-aware hybrid retrieval and facet-balanced merge.
     *
     * Candidates are materialized with short previews for the listwise selector and NEVER enter
     * `TurnContextAccumulator` until explicitly selected. Zero wordlists — pure DB `topic_subtype`.
     */
    suspend fun searchHybridBatch(
        queries: List<PlannedQuery>,
        tools: MedicalDatabaseTools,
        intent: String = "general",
        needCalculator: Boolean = false,
        maxCandidateSections: Int = 36,
        maxCandidateTables: Int = 16,
        maxSectionsPerTopic: Int = if (queries.size > 1) 2 else 3,
        excerptChars: Int = 560,
        allowDeferredBackfill: Boolean = true,
        strictTableCap: Boolean = false
    ): PlannedCandidatePool {
        val mark = TimeSource.Monotonic.markNow()
        val dedupedQueries = normalizeQueries(queries)
        if (dedupedQueries.isEmpty()) {
            return PlannedCandidatePool(emptyList(), emptyList(), emptyList(), "hybrid", 0L)
        }
        val status = embeddingDao.getStatus()
        val topicDim = status.dimByKind["topic"] ?: 256
        val qVecs = ArrayList<FloatArray>(dedupedQueries.size)
        val perQSec = ArrayList<List<Pair<String, VectorHit>>>(dedupedQueries.size)
        val perQTbl = ArrayList<List<Triple<String, VectorHit, Boolean>>>(dedupedQueries.size)
        val calcCands = ArrayList<Pair<String, VectorHit>>()
        val m1TableMeta = LinkedHashMap<String, M1TableMeta>()
        val searchResponses = ArrayList<SearchTopicsResponse>(dedupedQueries.size)
        val perQTel = ArrayList<PlannedQueryTelemetry>(dedupedQueries.size)
        var filteredHandouts = 0
        var filteredDrugs = 0

        for (pq in dedupedQueries) {
            val qVec = embedSearchVector768(pq.q)
                ?: return fanoutLexicalOnly(
                    queries = dedupedQueries,
                    tools = tools,
                    intent = intent,
                    needCalculator = needCalculator,
                    maxCandidateSections = maxCandidateSections,
                    maxCandidateTables = maxCandidateTables,
                    maxSectionsPerTopic = maxSectionsPerTopic,
                    excerptChars = excerptChars,
                    allowDeferredBackfill = allowDeferredBackfill,
                    strictTableCap = strictTableCap
                )
            qVecs.add(qVec)
            val qTopic = if (qVec.size > topicDim) VectorMath.truncateMrl(qVec, topicDim) else qVec

            val resp = tools.searchTopics(pq.q, 30)
            searchResponses.add(resp)
            val matchType = parseMatchType(resp.matchType.orEmpty())
            val isExactMatch = matchType == SearchDao.SearchMatchType.EXACT ||
                matchType == SearchDao.SearchMatchType.NORMALIZED

            val lexFiltered = ArrayList<LexicalTopicCandidate>(resp.results.size)
            for (item in resp.results) {
                if (item.id.isBlank()) continue
                val sub = embeddingDao.getTopicSubtype(item.id)
                if (sub.lowercase() in HybridSearchRanker.PATIENT_HANDOUT_SUBTYPES) {
                    filteredHandouts++
                    continue
                }
                if (pq.scope == QueryScope.MEDICAL && sub.lowercase() in HybridSearchRanker.DRUG_SUBTYPES) {
                    filteredDrugs++
                    continue
                }
                lexFiltered.add(LexicalTopicCandidate(item.id, item.title))
            }

            val subtypeFilter: (String) -> Boolean = { sub -> HybridSearchRanker.isSubtypeAllowed(sub, pq.scope) }
            val semTopics = embeddingDao.searchTopics(
                queryVec = qTopic,
                limit = 60,
                subtypeFilter = subtypeFilter,
                boostDrug = (pq.scope == QueryScope.DRUG)
            )
            val semCalcs = if (needCalculator) {
                embeddingDao.searchCalculators(qVec, limit = 6, subtypeFilter = subtypeFilter)
            } else {
                emptyList()
            }
            val wantTables = pq.wantTables
            val semTables = if (wantTables) {
                embeddingDao.searchTables(qVec, limit = 12, subtypeFilter = subtypeFilter)
            } else {
                emptyList()
            }

            val tier1 = HybridSearchRanker.fuseTopics(
                lexical = lexFiltered,
                semanticTopics = semTopics,
                matchType = matchType,
                semanticCalcs = if (needCalculator) semCalcs else emptyList(),
                config = config
            )
            val shortlist = tier1.rankedIds.take(20)
            val secHits = if (status.hasTier2Sections && shortlist.isNotEmpty()) {
                embeddingDao.searchSectionsForTopics(shortlist, qTopic, limit = 24, subtypeFilter = subtypeFilter)
            } else {
                emptyList()
            }

            val mergedSecs = ArrayList<VectorHit>(secHits.size + resp.matchedSections.size)
            val seenSecKeys = HashSet<Pair<String, String>>()
            secHits.forEach { hit ->
                mergedSecs.add(hit)
                val sid = hit.sectionId.orEmpty()
                if (hit.topicId.isNotBlank() && sid.isNotEmpty()) seenSecKeys.add(hit.topicId to sid)
            }
            for (ms in resp.matchedSections.take(10)) {
                if (ms.topicId.isBlank() || ms.sectionId.isBlank()) continue
                val key = ms.topicId to ms.sectionId
                if (key in seenSecKeys) continue
                val sub = embeddingDao.getTopicSubtype(ms.topicId)
                if (!HybridSearchRanker.isSubtypeAllowed(sub, pq.scope)) continue
                val baseScore = (tier1.scoresById[ms.topicId] ?: 0.72f).coerceAtMost(0.95f)
                mergedSecs.add(
                    VectorHit(
                        id = "${ms.topicId}#${ms.sectionId}",
                        score = baseScore,
                        kind = EmbeddingDao.KIND_SECTION,
                        topicId = ms.topicId,
                        sectionId = ms.sectionId,
                        subtype = sub,
                        title = ms.topicTitle,
                        heading = ms.heading
                    )
                )
                seenSecKeys.add(key)
            }
            val sortedSecs = HybridSearchRanker.collapseSubsumedPublic(
                mergedSecs.sortedWith(compareByDescending<VectorHit> { it.score }.thenBy { it.id })
            )

            if (needCalculator) {
                // Prioritize calc_* over narrative_labi in kind=3 so lab interpretations cannot bump calculators out.
                val prioritizedCalcs = semCalcs.sortedWith(
                    compareBy<VectorHit> { if (it.subtype.startsWith("calc_")) 0 else 1 }
                        .thenByDescending { it.score }
                        .thenBy { it.id }
                )
                prioritizedCalcs.take(3).forEach { chit ->
                    if (chit.score >= 0.76f) {
                        calcCands.add(
                            pq.q to chit.copy(
                                id = "${chit.id}#FULL",
                                score = chit.score + 0.05f,
                                topicId = chit.id,
                                sectionId = "FULL",
                                heading = "Full Calculator",
                                kind = EmbeddingDao.KIND_CALC
                            )
                        )
                    }
                }
            }

            perQTbl.add(semTables.map { Triple(pq.q, it, false) })
            if (wantTables) {
                for (mt in resp.matchedTables.take(8)) {
                    if (mt.graphicId.isBlank()) continue
                    val prev = m1TableMeta[mt.graphicId]
                    if (prev == null) {
                        m1TableMeta[mt.graphicId] = M1TableMeta(
                            graphicId = mt.graphicId,
                            title = mt.title.ifBlank { "Table ${mt.graphicId}" },
                            parentTopicId = mt.parentTopicId.orEmpty(),
                            queryOrigin = pq.q,
                            exact = isExactMatch
                        )
                    } else if (isExactMatch) {
                        m1TableMeta[mt.graphicId] = prev.copy(exact = true)
                    }
                }
            }

            perQSec.add(sortedSecs.map { pq.q to it })
            perQTel.add(
                PlannedQueryTelemetry(
                    query = pq.q,
                    scope = pq.scope,
                    matchType = resp.matchType.orEmpty(),
                    maxTopicSim = tier1.maxSemanticSim
                )
            )
        }

        // Score every M1 linked table against MAX cosine across ALL decomposed subqueries.
        val m1Scores = HashMap<String, Float>()
        if (m1TableMeta.isNotEmpty() && qVecs.isNotEmpty()) {
            val allM1Ids = m1TableMeta.keys.toList()
            for (qVec in qVecs) {
                val scMap = embeddingDao.scoreTablesById(allM1Ids, qVec)
                scMap.forEach { (gid, sc) ->
                    val prev = m1Scores[gid]
                    if (prev == null || sc > prev) m1Scores[gid] = sc
                }
            }
        }
        val m1Floor = 0.68f
        val m1Candidates = m1TableMeta.values.mapNotNull { meta ->
            val sc = m1Scores[meta.graphicId] ?: 0f
            if (!meta.exact && sc < m1Floor) return@mapNotNull null
            Triple(
                meta.queryOrigin,
                VectorHit(
                    id = meta.graphicId,
                    score = if (meta.exact) maxOf(sc, 0.72f) else sc,
                    kind = EmbeddingDao.KIND_TABLE,
                    topicId = meta.parentTopicId,
                    sectionId = null,
                    subtype = "graphic_table",
                    title = meta.title,
                    heading = meta.title
                ),
                true
            )
        }.sortedWith(compareByDescending<Triple<String, VectorHit, Boolean>> { it.second.score }.thenBy { it.second.id })

        val chosenSecs = HybridSearchRanker.roundRobinSections(
            priorityHits = calcCands,
            perQueryHits = perQSec,
            maxTotal = maxCandidateSections,
            maxPerTopic = maxSectionsPerTopic,
            allowDeferredBackfill = allowDeferredBackfill
        )
        val chosenTbls = HybridSearchRanker.roundRobinTables(
            priorityM1 = m1Candidates,
            perQueryTables = perQTbl,
            maxTotal = maxCandidateTables
        )
        val wantTablesByQuery = HashMap<String, Boolean>(dedupedQueries.size).apply {
            dedupedQueries.forEach { pq -> this[pq.q] = (this[pq.q] == true) || pq.wantTables }
        }
        val wantInlineTables = dedupedQueries.any { it.wantTables }
        val allowDrugs = dedupedQueries.any { it.scope != QueryScope.MEDICAL }
        val materialized = materializeCandidates(
            chosenSecs = chosenSecs,
            chosenTbls = chosenTbls,
            tools = tools,
            subtypeLookup = { tid -> embeddingDao.getTopicSubtype(tid) },
            m1ParentByGid = m1TableMeta.mapValues { it.value.parentTopicId },
            excerptChars = excerptChars,
            wantInlineTables = wantInlineTables,
            wantTablesByQuery = wantTablesByQuery,
            allowDrugs = allowDrugs,
            needCalculator = needCalculator,
            maxTotalTables = if (strictTableCap) maxCandidateTables else null
        )
        return PlannedCandidatePool(
            sections = materialized.sections,
            tables = materialized.tables,
            searchResponses = searchResponses,
            mode = "hybrid",
            totalMs = mark.elapsedNow().inWholeMilliseconds,
            filteredHandouts = filteredHandouts,
            filteredDrugs = filteredDrugs,
            inlineTablesAdded = materialized.inlineTablesAdded,
            relatedBoostedTopics = materialized.relatedBoostedTopics,
            linkedCalcsAdded = materialized.linkedCalcsAdded,
            perQuery = perQTel
        )
    }

    companion object {
        private const val SUBSUMED_MARKER = "(Content included in section ["
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val RELATED_MEDICAL_SUBTYPES = setOf("medical_review", "medical_society_guidelines")
        private val RELATED_DRUG_SUBTYPES = setOf("drug_general", "drug_pediatric")

        private data class MaterializedTopicPayload(
            val title: String,
            val sectionTitles: Map<String, String>,
            val markdown: String,
            val inlineTableIdsBySection: Map<String, List<String>> = emptyMap(),
            val relatedTopics: List<com.clinref.app.data.ContentDao.TopicMeta> = emptyList(),
            val relatedCalcIds: List<String> = emptyList()
        )

        private data class MaterializeResult(
            val sections: List<PlannedCandidateSection>,
            val tables: List<PlannedCandidateTable>,
            val inlineTablesAdded: Int = 0,
            val relatedBoostedTopics: Int = 0,
            val linkedCalcsAdded: Int = 0
        )

        private data class M1TableMeta(
            val graphicId: String,
            val title: String,
            val parentTopicId: String,
            val queryOrigin: String,
            val exact: Boolean
        )

        private fun parseMatchType(raw: String): SearchDao.SearchMatchType =
            when (raw.trim().lowercase()) {
                "exact" -> SearchDao.SearchMatchType.EXACT
                "normalized" -> SearchDao.SearchMatchType.NORMALIZED
                "fts_hybrid" -> SearchDao.SearchMatchType.FTS_HYBRID
                "multi_token" -> SearchDao.SearchMatchType.MULTI_TOKEN
                "anchor_fallback" -> SearchDao.SearchMatchType.ANCHOR_FALLBACK
                else -> SearchDao.SearchMatchType.EMPTY
            }

        private fun normalizeQueries(queries: List<PlannedQuery>): List<PlannedQuery> {
            val out = ArrayList<PlannedQuery>(queries.size)
            val seen = HashSet<Pair<String, QueryScope>>()
            for (pq in queries) {
                val clean = pq.q.trim().replace(WHITESPACE_REGEX, " ")
                if (clean.isEmpty()) continue
                val key = clean.lowercase() to pq.scope
                if (seen.add(key)) out.add(pq.copy(q = clean))
            }
            return out
        }

        private fun compactPreview(text: String, limit: Int): String {
            val clean = text.trim().replace(WHITESPACE_REGEX, " ")
            return if (clean.length <= limit) clean else clean.take((limit - 3).coerceAtLeast(0)).trimEnd() + "..."
        }

        private fun compactTablePreview(markdown: String, limit: Int): String {
            val trimmed = markdown.trim()
            val body = if (trimmed.startsWith("### Graphic Table:")) {
                trimmed.substringAfter("\n").trimStart()
            } else {
                trimmed
            }
            return compactPreview(body, limit)
        }

        private fun extractSectionBlocks(markdown: String, sectionIds: List<String>): Map<String, String> {
            if (sectionIds.isEmpty() || markdown.isBlank()) return emptyMap()
            if ("=== Section: " !in markdown) {
                return if (sectionIds.size == 1) mapOf(sectionIds[0] to markdown.trim()) else emptyMap()
            }
            val out = LinkedHashMap<String, String>(sectionIds.size)
            for (sid in sectionIds) {
                val marker = "=== Section: $sid ==="
                val start = markdown.indexOf(marker)
                if (start == -1) continue
                val textStart = start + marker.length
                val next = markdown.indexOf("=== Section: ", textStart)
                val block = (if (next != -1) markdown.substring(textStart, next) else markdown.substring(textStart)).trim()
                if (block.isNotEmpty()) out[sid] = block
            }
            return out
        }

        /** Lexical-only fallback for planned retrieval when `clinref_embeddings.db` is unavailable. */
        fun fanoutLexicalOnly(
            queries: List<PlannedQuery>,
            tools: MedicalDatabaseTools,
            intent: String = "general",
            needCalculator: Boolean = false,
            maxCandidateSections: Int = 36,
            maxCandidateTables: Int = 16,
            maxSectionsPerTopic: Int = if (queries.size > 1) 2 else 3,
            excerptChars: Int = 560,
            allowDeferredBackfill: Boolean = true,
            strictTableCap: Boolean = false
        ): PlannedCandidatePool {
            val mark = TimeSource.Monotonic.markNow()
            val deduped = normalizeQueries(queries)
            if (deduped.isEmpty()) {
                return PlannedCandidatePool(emptyList(), emptyList(), emptyList(), "lexical", 0L)
            }
            val perQSec = ArrayList<List<Pair<String, VectorHit>>>(deduped.size)
            val perQTbl = ArrayList<List<Triple<String, VectorHit, Boolean>>>(deduped.size)
            val calcCands = ArrayList<Pair<String, VectorHit>>()
            val seenCalcTids = HashSet<String>()
            val responses = ArrayList<SearchTopicsResponse>(deduped.size)
            val m1ParentByGid = LinkedHashMap<String, String>()
            val perQTel = ArrayList<PlannedQueryTelemetry>(deduped.size)

            for (pq in deduped) {
                val resp = tools.searchTopics(pq.q, 25)
                responses.add(resp)
                val qSecs = ArrayList<Pair<String, VectorHit>>()
                val seenS = HashSet<Pair<String, String>>()
                for (ms in resp.matchedSections.take(12)) {
                    if (ms.topicId.isBlank() || ms.sectionId.isBlank()) continue
                    if (ms.topicSubtype.isNotBlank() && !HybridSearchRanker.isSubtypeAllowed(ms.topicSubtype, pq.scope)) continue
                    if (!seenS.add(ms.topicId to ms.sectionId)) continue
                    qSecs.add(
                        pq.q to VectorHit(
                            id = "${ms.topicId}#${ms.sectionId}",
                            score = 0.75f,
                            kind = EmbeddingDao.KIND_SECTION,
                            topicId = ms.topicId,
                            sectionId = ms.sectionId,
                            subtype = ms.topicSubtype,
                            title = ms.topicTitle,
                            heading = ms.heading
                        )
                    )
                }
                // Always promote calculator hits from lexical top-3 when requested, even if matchedSections is full
                // (calc_professional topics live exclusively in kind=3 and never appear in kind=1 matchedSections).
                if (needCalculator) {
                    for (item in resp.results.take(3)) {
                        if (item.id.isBlank() || !seenCalcTids.add(item.id)) continue
                        val isCalc = item.type == "calc" || item.title.trimStart().startsWith("Calculator:", ignoreCase = true)
                        if (isCalc) {
                            calcCands.add(
                                pq.q to VectorHit(
                                    id = "${item.id}#FULL",
                                    score = 0.80f,
                                    kind = EmbeddingDao.KIND_CALC,
                                    topicId = item.id,
                                    sectionId = "FULL",
                                    subtype = "calc_professional",
                                    title = item.title,
                                    heading = "Full Calculator"
                                )
                            )
                        }
                    }
                }
                if (qSecs.size < 4) {
                    for (item in resp.results.take(3)) {
                        if (qSecs.size >= 6) break
                        if (pq.scope == QueryScope.MEDICAL && item.type == "drug") continue
                        val ov = tools.getTopicOverview(item.id)
                        if (!ov.error.isNullOrBlank()) continue
                        val pick = if (ov.topicType == "calc") {
                            listOf("FULL" to "Full Calculator")
                        } else {
                            ov.sections.take(2).map { it.id to it.title }
                        }
                        for ((sid, heading) in pick) {
                            if (seenS.add(item.id to sid)) {
                                qSecs.add(
                                    pq.q to VectorHit(
                                        id = "${item.id}#$sid",
                                        score = 0.65f,
                                        kind = if (sid == "FULL") EmbeddingDao.KIND_CALC else EmbeddingDao.KIND_SECTION,
                                        topicId = item.id,
                                        sectionId = sid,
                                        subtype = ov.topicType,
                                        title = ov.title.ifBlank { item.title },
                                        heading = heading
                                    )
                                )
                            }
                        }
                    }
                }
                val qTbls = ArrayList<Triple<String, VectorHit, Boolean>>()
                if (pq.wantTables) {
                    for (mt in resp.matchedTables.take(8)) {
                        if (mt.graphicId.isBlank()) continue
                        m1ParentByGid.putIfAbsent(mt.graphicId, mt.parentTopicId.orEmpty())
                        qTbls.add(
                            Triple(
                                pq.q,
                                VectorHit(
                                    id = mt.graphicId,
                                    score = 0.72f,
                                    kind = EmbeddingDao.KIND_TABLE,
                                    topicId = mt.parentTopicId.orEmpty(),
                                    sectionId = null,
                                    subtype = "graphic_table",
                                    title = mt.title,
                                    heading = mt.title
                                ),
                                true
                            )
                        )
                    }
                }
                perQSec.add(qSecs)
                perQTbl.add(qTbls)
                perQTel.add(PlannedQueryTelemetry(pq.q, pq.scope, resp.matchType.orEmpty(), 0f))
            }

            val chosenSecs = HybridSearchRanker.roundRobinSections(
                priorityHits = calcCands,
                perQueryHits = perQSec,
                maxTotal = maxCandidateSections,
                maxPerTopic = maxSectionsPerTopic,
                allowDeferredBackfill = allowDeferredBackfill
            )
            val chosenTbls = HybridSearchRanker.roundRobinTables(emptyList(), perQTbl, maxCandidateTables)
            val wantTablesByQuery = HashMap<String, Boolean>(deduped.size).apply {
                deduped.forEach { pq -> this[pq.q] = (this[pq.q] == true) || pq.wantTables }
            }
            val wantInlineTables = deduped.any { it.wantTables }
            val allowDrugs = deduped.any { it.scope != QueryScope.MEDICAL }
            val materialized = materializeCandidates(
                chosenSecs = chosenSecs,
                chosenTbls = chosenTbls,
                tools = tools,
                subtypeLookup = { "" },
                m1ParentByGid = m1ParentByGid,
                excerptChars = excerptChars,
                wantInlineTables = wantInlineTables,
                wantTablesByQuery = wantTablesByQuery,
                allowDrugs = allowDrugs,
                needCalculator = needCalculator,
                maxTotalTables = if (strictTableCap) maxCandidateTables else null
            )
            return PlannedCandidatePool(
                sections = materialized.sections,
                tables = materialized.tables,
                searchResponses = responses,
                mode = "lexical",
                totalMs = mark.elapsedNow().inWholeMilliseconds,
                inlineTablesAdded = materialized.inlineTablesAdded,
                relatedBoostedTopics = materialized.relatedBoostedTopics,
                linkedCalcsAdded = materialized.linkedCalcsAdded,
                perQuery = perQTel
            )
        }

        private fun materializeCandidates(
            chosenSecs: List<Pair<String, VectorHit>>,
            chosenTbls: List<Triple<String, VectorHit, Boolean>>,
            tools: MedicalDatabaseTools,
            subtypeLookup: (String) -> String,
            m1ParentByGid: Map<String, String>,
            excerptChars: Int,
            wantInlineTables: Boolean = true,
            wantTablesByQuery: Map<String, Boolean>? = null,
            allowDrugs: Boolean = true,
            needCalculator: Boolean = false,
            maxInlineTables: Int = PlannedRetrieval.DEFAULT_MAX_INLINE_TABLES,
            maxLinkedCalcs: Int = 2,
            maxTotalTables: Int? = null
        ): MaterializeResult {
            val sidsByTopic = LinkedHashMap<String, MutableList<String>>()
            for ((_, hit) in chosenSecs) {
                val sid = hit.sectionId?.trim().orEmpty()
                if (hit.topicId.isBlank() || sid.isEmpty()) continue
                val lst = sidsByTopic.getOrPut(hit.topicId) { mutableListOf() }
                if (sid !in lst) lst.add(sid)
            }

            val topicPayloads = HashMap<String, MaterializedTopicPayload>()
            for ((tid, sids) in sidsByTopic) {
                if (sids.size == 1 && sids[0] == "FULL") {
                    val ov = tools.getTopicOverview(tid)
                    if (ov.error.isNullOrBlank() && ov.markdown.isNotBlank()) {
                        topicPayloads[tid] = MaterializedTopicPayload(
                            title = ov.title,
                            sectionTitles = mapOf("FULL" to ov.title),
                            markdown = ov.markdown
                        )
                    }
                } else {
                    val resp = tools.getTopicSectionsText(tid, sids)
                    if (resp.error.isNullOrBlank() && resp.markdown.isNotBlank()) {
                        topicPayloads[tid] = MaterializedTopicPayload(
                            title = resp.topicTitle,
                            sectionTitles = resp.sectionTitles,
                            markdown = resp.markdown,
                            inlineTableIdsBySection = resp.inlineTableIdsBySection,
                            relatedTopics = resp.relatedTopicHints,
                            relatedCalcIds = resp.relatedCalculatorIds
                        )
                    }
                }
            }

            // Accumulate zero-rebuild hints from already-decompressed topic payloads.
            val allowedRelSubtypes = if (allowDrugs) RELATED_MEDICAL_SUBTYPES + RELATED_DRUG_SUBTYPES else RELATED_MEDICAL_SUBTYPES
            val relatedSourcesByDst = HashMap<String, MutableSet<String>>()
            val linkedCalcIds = ArrayList<String>()
            val seenCalcIds = HashSet<String>()
            for ((srcTid, payload) in topicPayloads) {
                for (rel in payload.relatedTopics) {
                    val dstTid = rel.id.trim()
                    val dstSub = rel.subtype.trim()
                    if (dstTid.isNotEmpty() && dstTid != srcTid && (dstSub.isEmpty() || dstSub in allowedRelSubtypes)) {
                        relatedSourcesByDst.getOrPut(dstTid) { HashSet() }.add(srcTid)
                    }
                }
                if (needCalculator) {
                    for (cid in payload.relatedCalcIds) {
                        if (cid.isNotBlank() && cid !in sidsByTopic && seenCalcIds.add(cid)) {
                            linkedCalcIds.add(cid)
                        }
                    }
                }
            }

            val outSecs = ArrayList<PlannedCandidateSection>(chosenSecs.size + maxLinkedCalcs)
            val inlineTblCite = LinkedHashMap<String, Triple<Float, String, String>>() // gid -> (bestScore, parentTid, qOrigin)
            val inlineTblCiters = HashMap<String, MutableSet<String>>()
            val boostedTopics = HashSet<String>()
            var sIdx = 1
            for ((qOrigin, hit) in chosenSecs) {
                val sid = hit.sectionId?.trim().orEmpty()
                val payload = topicPayloads[hit.topicId] ?: continue
                val excerpt = if (sid == "FULL") payload.markdown.trim() else {
                    extractSectionBlocks(payload.markdown, sidsByTopic[hit.topicId] ?: listOf(sid))[sid].orEmpty()
                }
                if (excerpt.isBlank() || excerpt.trimStart().startsWith(SUBSUMED_MARKER)) continue
                val ttitle = payload.title.ifBlank { hit.title.ifBlank { hit.topicId } }
                val heading = (payload.sectionTitles[sid] ?: hit.heading.ifBlank { sid }).trimStart('-', '–', '—', ' ').trim()
                val sub = hit.subtype.ifBlank { subtypeLookup(hit.topicId) }
                val consensus = relatedSourcesByDst[hit.topicId]?.size ?: 0
                val score = if (consensus >= 2) {
                    boostedTopics.add(hit.topicId)
                    (hit.score + minOf(0.06f, 0.03f * (consensus - 1))).coerceAtMost(1f)
                } else {
                    hit.score
                }
                outSecs.add(
                    PlannedCandidateSection(
                        key = "S$sIdx",
                        topicId = hit.topicId,
                        topicTitle = ttitle,
                        topicSubtype = sub,
                        sectionId = sid,
                        heading = heading,
                        excerpt = compactPreview(excerpt, excerptChars),
                        score = score,
                        queryOrigin = qOrigin,
                        fullMarkdown = excerpt,
                        ok = true
                    )
                )
                if (wantInlineTables && wantTablesByQuery?.get(qOrigin) != false) {
                    for (gid in payload.inlineTableIdsBySection[sid].orEmpty()) {
                        inlineTblCiters.getOrPut(gid) { HashSet() }.add(hit.topicId)
                        val prev = inlineTblCite[gid]
                        if (prev == null || score > prev.first) {
                            inlineTblCite[gid] = Triple(score, hit.topicId, qOrigin)
                        }
                    }
                }
                sIdx++
            }

            // #5 Append up to maxLinkedCalcs calculators explicitly referenced by retrieved topics.
            var linkedCalcsAdded = 0
            if (needCalculator && linkedCalcIds.isNotEmpty()) {
                for (cid in linkedCalcIds.take(maxLinkedCalcs)) {
                    val ov = tools.getTopicOverview(cid)
                    if (!ov.error.isNullOrBlank() || ov.markdown.isBlank()) continue
                    val cTitle = ov.title.ifBlank { cid }.trim()
                    outSecs.add(
                        PlannedCandidateSection(
                            key = "S$sIdx",
                            topicId = cid,
                            topicTitle = cTitle,
                            topicSubtype = "calc_professional",
                            sectionId = "FULL",
                            heading = cTitle,
                            excerpt = compactPreview(ov.markdown, excerptChars),
                            score = 0.78f,
                            queryOrigin = "relatedCalculator",
                            fullMarkdown = ov.markdown.trim(),
                            ok = true
                        )
                    )
                    sIdx++
                    linkedCalcsAdded++
                }
            }

            val outTbls = ArrayList<PlannedCandidateTable>(chosenTbls.size + maxInlineTables)
            val seenGids = HashSet<String>()
            var tIdx = 1
            for ((qOrigin, hit, fromM1) in chosenTbls) {
                val gid = hit.id.trim()
                val resp = tools.getGraphicContent(gid)
                if (!resp.error.isNullOrBlank() || resp.markdown.isBlank()) continue
                seenGids.add(gid)
                val title = resp.title.ifBlank { hit.title.ifBlank { "Table $gid" } }.trim()
                val parentTid = m1ParentByGid[gid]?.takeIf { it.isNotBlank() }
                    ?: inlineTblCite[gid]?.second?.takeIf { it.isNotBlank() }
                    ?: hit.topicId
                val nCiters = inlineTblCiters[gid]?.size ?: 0
                val score = if (nCiters > 0) {
                    (hit.score + minOf(0.08f, 0.04f * nCiters)).coerceAtMost(1f)
                } else {
                    hit.score
                }
                outTbls.add(
                    PlannedCandidateTable(
                        key = "T$tIdx",
                        graphicId = gid,
                        title = title,
                        parentTopicId = parentTid,
                        excerpt = compactTablePreview(resp.markdown, excerptChars),
                        score = score,
                        queryOrigin = qOrigin,
                        fromM1 = fromM1,
                        fullMarkdown = resp.markdown.trim(),
                        ok = true
                    )
                )
                tIdx++
            }

            // #3 Backfill up to maxInlineTables missing graphic_table items cited inside kept sections.
            var inlineTablesAdded = 0
            if (wantInlineTables && inlineTblCite.isNotEmpty()) {
                val missing = inlineTblCite.entries
                    .filter { it.key !in seenGids }
                    .sortedWith(compareByDescending<Map.Entry<String, Triple<Float, String, String>>> { it.value.first }.thenBy { it.key })
                for ((gid, meta) in missing) {
                    if (inlineTablesAdded >= maxInlineTables || (maxTotalTables != null && outTbls.size >= maxTotalTables)) break
                    val resp = tools.getGraphicContent(gid)
                    if (!resp.error.isNullOrBlank() || resp.markdown.isBlank()) continue
                    seenGids.add(gid)
                    val title = resp.title.ifBlank { "Table $gid" }.trim()
                    val derivedScore = (meta.first - 0.02f).coerceIn(0.65f, 0.82f)
                    outTbls.add(
                        PlannedCandidateTable(
                            key = "T$tIdx",
                            graphicId = gid,
                            title = title,
                            parentTopicId = meta.second,
                            excerpt = compactTablePreview(resp.markdown, excerptChars),
                            score = derivedScore,
                            queryOrigin = meta.third,
                            fromM1 = true,
                            fullMarkdown = resp.markdown.trim(),
                            ok = true
                        )
                    )
                    tIdx++
                    inlineTablesAdded++
                }
            }
            return MaterializeResult(
                sections = outSecs,
                tables = outTbls,
                inlineTablesAdded = inlineTablesAdded,
                relatedBoostedTopics = boostedTopics.size,
                linkedCalcsAdded = linkedCalcsAdded
            )
        }
    }
}
