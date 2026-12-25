package com.clinref.app.domain.embeddings

import com.clinref.app.data.SearchDao

/**
 * Calibrated fusion weights and thresholds locked by the Milestone 3 full-corpus
 * Decision Memo (`docs/embeddinggemma-m3-decision-memo.md`).
 */
data class HybridFusionConfig(
    val wSem: Float = 1.0f,
    val wLex: Float = 0.15f,
    val pinExact: Boolean = true,
    val pinCount: Int = 2,
    val topicCandidatePool: Int = 80,
    val lexicalPool: Int = 50,
    val tier2ShortlistSize: Int = 30,
    val tier2BlendWeight: Float = 0.25f,
    val prefetchSectionK: Int = 6,
    val maxPrefetchSectionsPerTopic: Int = 3,
    val prefetchTableK: Int = 4,
    val prefetchTableMaxK: Int = 4,
    val lowConfidenceThreshold: Float = 0.76f,
    val m1TableMinSemanticScore: Float = 0.70f,
    val previewExcerptCharsPerItem: Int = 250,
    // Locked advisory intent thresholds (calibrated for cached EmbeddingTask.SEARCH 768-d vector
    // against LiteRT-LM-embedded intent_prototypes under LiteRT-LM 0.21.0; see M3 decision memo §3).
    val pregnancyThreshold: Float = 0.69f,
    val pediatricThreshold: Float = 0.70f,
    val drugMonographThreshold: Float = 0.67f,
    val diagnosticWorkupThreshold: Float = 0.68f,
    val managementThreshold: Float = 0.66f,
    val tableCriteriaThreshold: Float = 0.68f
)

/** Candidate topic entry passed to [HybridSearchRanker.fuseTopics]. */
data class LexicalTopicCandidate(
    val id: String,
    val title: String
)

/** Fused topic ranking plus confidence and diagnostics. */
data class HybridTopicRanking(
    val rankedIds: List<String>,
    val scoresById: Map<String, Float>,
    val maxSemanticSim: Float,
    val topMargin: Float,
    val isLowConfidence: Boolean
)

/**
 * Language-agnostic vector & structural triage signals computed with zero hardcoded
 * prose word lists. Stage 1 LLM always runs as the gap-filler/verifier, using these
 * advisory signals to check for missing monographs, tables, or low-confidence recall.
 */
data class LocalRetrievalTriage(
    val isLowConfidence: Boolean,
    val needsDrugMonograph: Boolean,
    val needsTableData: Boolean,
    val isPediatric: Boolean,
    val isPregnancyOrLactation: Boolean,
    val maxTopicSim: Float,
    val topMargin: Float,
    val prefetchedSectionCount: Int
)

/**
 * Pure Kotlin, deterministic hybrid search ranker combining lexical rankings with
 * EmbeddingGemma 2 mixed-dim vector hits (`256-d` topics/sections, `768-d` tables/calcs).
 */
object HybridSearchRanker {
    private val EXACT_MATCH_TYPES = setOf(
        SearchDao.SearchMatchType.EXACT,
        SearchDao.SearchMatchType.NORMALIZED
    )

    /**
     * Calibrated linear+rank fusion locked in Milestone 3:
     * `score = wSem * max(topicCos, calcCos) + wLex * (11 / (10 + lexRank))`.
     */
    fun fuseTopics(
        lexical: List<LexicalTopicCandidate>,
        semanticTopics: List<VectorHit>,
        matchType: SearchDao.SearchMatchType,
        semanticCalcs: List<VectorHit> = emptyList(),
        config: HybridFusionConfig = HybridFusionConfig()
    ): HybridTopicRanking {
        val lexSlice = lexical.take(config.lexicalPool)
        val semSlice = semanticTopics.take(config.topicCandidatePool)
        val calcSlice = semanticCalcs.take(10)

        val lexRank = HashMap<String, Int>(lexSlice.size)
        lexSlice.forEachIndexed { idx, item ->
            if (item.id.isNotBlank() && item.id !in lexRank) {
                lexRank[item.id] = idx + 1
            }
        }

        val semScoreById = HashMap<String, Float>(semSlice.size + calcSlice.size)
        semSlice.forEach { hit ->
            val prev = semScoreById[hit.topicId]
            if (prev == null || hit.score > prev) semScoreById[hit.topicId] = hit.score
        }
        // Blend native 768-d calculator cosine when stronger than 256-d topic summary cosine.
        calcSlice.forEach { hit ->
            val prev = semScoreById[hit.id]
            if (prev == null || hit.score > prev) semScoreById[hit.id] = hit.score
        }

        val sortedSem = semSlice.sortedByDescending { it.score }
        val maxSem = sortedSem.firstOrNull()?.score ?: 0f
        val secondSem = sortedSem.getOrNull(1)?.score ?: 0f
        val margin = (maxSem - secondSem).coerceAtLeast(0f)

        val pool = LinkedHashSet<String>(lexRank.size + semScoreById.size)
        lexRank.keys.forEach(pool::add)
        semScoreById.keys.forEach(pool::add)

        val totalById = HashMap<String, Float>(pool.size)
        for (id in pool) {
            val sSem = semScoreById[id] ?: 0f
            val rLex = lexRank[id]
            val sLex = if (rLex != null) (11f / (10f + rLex)) else 0f
            totalById[id] = config.wSem * sSem + config.wLex * sLex
        }

        var ranked = pool.sortedWith(
            compareByDescending<String> { totalById[it] ?: 0f }.thenBy { it }
        )

        if (config.pinExact && matchType in EXACT_MATCH_TYPES && lexSlice.isNotEmpty()) {
            val pinned = lexSlice.map { it.id }.filter { it.isNotBlank() }.distinct().take(config.pinCount)
            val pinnedSet = pinned.toSet()
            ranked = pinned + ranked.filter { it !in pinnedSet }
        }

        return HybridTopicRanking(
            rankedIds = ranked,
            scoresById = totalById,
            maxSemanticSim = maxSem,
            topMargin = margin,
            isLowConfidence = maxSem < config.lowConfidenceThreshold
        )
    }

    /**
     * Rerank the top `tier2ShortlistSize` (default `30`, 100% M3 recall) topics using
     * their best Tier 2 `kind = 1` section vector score, while preserving exact-match pins.
     */
    fun applyTier2SectionBoost(
        tier1: HybridTopicRanking,
        lexical: List<LexicalTopicCandidate>,
        sectionHits: List<VectorHit>,
        matchType: SearchDao.SearchMatchType,
        config: HybridFusionConfig = HybridFusionConfig()
    ): List<String> {
        if (sectionHits.isEmpty() || tier1.rankedIds.isEmpty()) return tier1.rankedIds
        val shortlist = tier1.rankedIds.take(config.tier2ShortlistSize)
        val shortlistSet = shortlist.toSet()
        val bestSecByTopic = HashMap<String, Float>()
        sectionHits.forEach { hit ->
            if (hit.topicId in shortlistSet) {
                val prev = bestSecByTopic[hit.topicId]
                if (prev == null || hit.score > prev) bestSecByTopic[hit.topicId] = hit.score
            }
        }
        if (bestSecByTopic.isEmpty()) return tier1.rankedIds

        val lexRank = HashMap<String, Int>()
        lexical.take(config.lexicalPool).forEachIndexed { idx, item ->
            if (item.id !in lexRank) lexRank[item.id] = idx + 1
        }
        val baseScore = tier1.scoresById
        val reranked = shortlist.sortedWith(
            compareByDescending<String> { id ->
                val t1 = baseScore[id] ?: 0f
                val sec = bestSecByTopic[id] ?: return@compareByDescending t1
                val sLex = lexRank[id]?.let { 11f / (10f + it) } ?: 0f
                val approxTopicSem = (t1 - config.wLex * sLex) / config.wSem.coerceAtLeast(1e-4f)
                val blendedSem = (1f - config.tier2BlendWeight) * approxTopicSem + config.tier2BlendWeight * sec
                config.wSem * blendedSem + config.wLex * sLex
            }.thenBy { it }
        )
        val finalShortlist = if (config.pinExact && matchType in EXACT_MATCH_TYPES && lexical.isNotEmpty()) {
            val pinned = lexical.map { it.id }.filter { it.isNotBlank() }.distinct().take(config.pinCount)
            val pinnedSet = pinned.toSet()
            pinned + reranked.filter { it !in pinnedSet }
        } else {
            reranked
        }
        val seen = finalShortlist.toSet()
        return finalShortlist + tier1.rankedIds.filter { it !in seen }
    }

    /**
     * Drop child sections whose ancestor (`Parent > Child`) is already present in the candidate
     * list for the same topic so prefetch slots are never wasted on `(Content included in section
     * [...] above)` subsumption stubs.
     */
    private fun collapseSubsumedCandidates(sectionHits: List<VectorHit>): List<VectorHit> {
        if (sectionHits.size <= 1) return sectionHits
        val byTopic = HashMap<String, MutableList<VectorHit>>()
        for (hit in sectionHits) {
            if (hit.topicId.isNotBlank() && hit.heading.isNotBlank()) {
                byTopic.getOrPut(hit.topicId) { ArrayList() }.add(hit)
            }
        }
        return sectionHits.filter { hit ->
            val siblings = byTopic[hit.topicId]
            val childHeading = hit.heading.trim()
            if (siblings == null || childHeading.isEmpty()) return@filter true
            siblings.none { other ->
                other !== hit &&
                    other.heading.isNotBlank() &&
                    childHeading.startsWith("${other.heading.trim()} > ")
            }
        }
    }

    /**
     * Select up to `config.prefetchSectionK` (default `6`) highest-scoring non-subsumed Tier 2
     * sections with a per-topic diversity cap (`config.maxPrefetchSectionsPerTopic`, default `3`)
     * so a single long review never crowds out a complementary drug monograph or guideline topic.
     * Backfills from deferred hits if fewer than `prefetchSectionK` diverse sections exist.
     */
    fun selectDiverseSections(
        sectionHits: List<VectorHit>,
        config: HybridFusionConfig = HybridFusionConfig()
    ): List<VectorHit> {
        val cap = config.prefetchSectionK
        if (cap <= 0 || sectionHits.isEmpty()) return emptyList()
        val dedupedHits = collapseSubsumedCandidates(sectionHits)
        val perTopicCap = config.maxPrefetchSectionsPerTopic.coerceAtLeast(1)
        val countByTopic = HashMap<String, Int>()
        val selected = ArrayList<VectorHit>(minOf(cap, dedupedHits.size))
        val deferred = ArrayList<VectorHit>()

        for (hit in dedupedHits) {
            if (selected.size >= cap) break
            val used = countByTopic[hit.topicId] ?: 0
            if (used < perTopicCap) {
                selected.add(hit)
                countByTopic[hit.topicId] = used + 1
            } else {
                deferred.add(hit)
            }
        }
        if (selected.size < cap && deferred.isNotEmpty()) {
            for (hit in deferred) {
                if (selected.size >= cap) break
                selected.add(hit)
            }
        }
        return selected
    }

    /**
     * Merge lexical/linked `(table N)` graphic IDs ahead of semantic `768-d` table hits.
     *
     * Locked M3 finding: M1 linked tables (e.g., `52349` for constipation in pregnancy) MUST
     * precede pure semantic candidates in the prefetch slot. When [m1TableScores] is supplied,
     * M1 tables whose known `768-d` cosine falls below `config.m1TableMinSemanticScore` are
     * filtered out so generic multi-token matches cannot crowd out relevant tables. Unindexed
     * M1 table IDs fail open.
     */
    fun selectPrefetchTables(
        m1MatchedTableIds: List<String>,
        semanticTables: List<VectorHit>,
        needsTableData: Boolean,
        config: HybridFusionConfig = HybridFusionConfig(),
        m1TableScores: Map<String, Float>? = null
    ): List<String> {
        val cap = if (needsTableData) config.prefetchTableMaxK else config.prefetchTableK
        if (cap <= 0) return emptyList()
        val out = LinkedHashSet<String>(cap)
        m1MatchedTableIds.forEach { gid ->
            if (gid.isBlank() || out.size >= cap) return@forEach
            val score = m1TableScores?.get(gid)
            if (score != null && score < config.m1TableMinSemanticScore) return@forEach
            out.add(gid)
        }
        semanticTables.forEach { hit ->
            if (hit.id.isNotBlank() && out.size < cap) out.add(hit.id)
        }
        return out.toList()
    }

    /** Compute language-agnostic advisory triage signals from vector scores and prototype intents. */
    fun triage(
        topicRanking: HybridTopicRanking,
        intents: IntentScores,
        prefetchedSectionCount: Int,
        config: HybridFusionConfig = HybridFusionConfig()
    ): LocalRetrievalTriage = LocalRetrievalTriage(
        isLowConfidence = topicRanking.isLowConfidence,
        needsDrugMonograph = intents.scoreOf("drug_monograph") >= config.drugMonographThreshold,
        needsTableData = intents.scoreOf("table_criteria") >= config.tableCriteriaThreshold,
        isPediatric = intents.scoreOf("pediatric") >= config.pediatricThreshold,
        isPregnancyOrLactation = intents.scoreOf("pregnancy_lactation") >= config.pregnancyThreshold,
        maxTopicSim = topicRanking.maxSemanticSim,
        topMargin = topicRanking.topMargin,
        prefetchedSectionCount = prefetchedSectionCount
    )
}
