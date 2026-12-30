package com.clinref.app.domain.embeddings

import com.clinref.app.data.SearchDao
import com.clinref.app.domain.ai.QueryScope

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
    val lowConfidenceThreshold: Float = 0.76f
)

/** Candidate topic entry passed to [HybridSearchRanker.fuseTopics]. */
data class LexicalTopicCandidate(
    val id: String,
    val title: String
)

/** Fused topic ranking plus confidence diagnostic. */
data class HybridTopicRanking(
    val rankedIds: List<String>,
    val scoresById: Map<String, Float>,
    val maxSemanticSim: Float,
    val isLowConfidence: Boolean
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

    // Pure UpToDate DB metadata constants (zero English user-query wordlists).
    val PATIENT_HANDOUT_SUBTYPES: Set<String> = setOf(
        "medical_basics",
        "medical_patient",
        "drug_patient",
        "calc_patient"
    )
    val DRUG_SUBTYPES: Set<String> = setOf(
        "drug_general",
        "drug_pediatric",
        "drug_international",
        "drug_patient"
    )

    fun isSubtypeAllowed(subtype: String, scope: QueryScope, allowHandouts: Boolean = false): Boolean {
        val sub = subtype.trim().lowercase()
        if (!allowHandouts && sub in PATIENT_HANDOUT_SUBTYPES) return false
        if (scope == QueryScope.MEDICAL && sub in DRUG_SUBTYPES) return false
        return true
    }

    fun isNonPatientDrugSubtype(subtype: String): Boolean {
        val sub = subtype.trim().lowercase()
        return sub in DRUG_SUBTYPES && sub !in PATIENT_HANDOUT_SUBTYPES
    }

    fun collapseSubsumedPublic(sectionHits: List<VectorHit>): List<VectorHit> =
        collapseSubsumedCandidates(sectionHits)

    fun roundRobinSections(
        priorityHits: List<Pair<String, VectorHit>>,
        perQueryHits: List<List<Pair<String, VectorHit>>>,
        maxTotal: Int,
        maxPerTopic: Int,
        allowDeferredBackfill: Boolean = true
    ): List<Pair<String, VectorHit>> {
        val selected = ArrayList<Pair<String, VectorHit>>(maxTotal)
        val seenKeys = HashSet<Pair<String, String>>()
        val countByTopic = HashMap<String, Int>()
        val deferred = ArrayList<Pair<String, VectorHit>>()
        val capPerTopic = maxPerTopic.coerceAtLeast(1)

        fun tryAdd(qOrigin: String, hit: VectorHit) {
            if (selected.size >= maxTotal) return
            val sid = hit.sectionId?.trim().orEmpty()
            if (hit.topicId.isBlank() || sid.isEmpty()) return
            val key = hit.topicId to sid
            if (key in seenKeys) return
            val used = countByTopic[hit.topicId] ?: 0
            if (used < capPerTopic) {
                selected.add(qOrigin to hit)
                seenKeys.add(key)
                countByTopic[hit.topicId] = used + 1
            } else {
                deferred.add(qOrigin to hit)
            }
        }

        priorityHits.forEach { (q, h) -> tryAdd(q, h) }
        val maxLen = perQueryHits.maxOfOrNull { it.size } ?: 0
        for (depth in 0 until maxLen) {
            if (selected.size >= maxTotal) break
            for (lst in perQueryHits) {
                if (selected.size >= maxTotal) break
                if (depth < lst.size) tryAdd(lst[depth].first, lst[depth].second)
            }
        }
        if (allowDeferredBackfill) {
            for ((q, h) in deferred) {
                if (selected.size >= maxTotal) break
                val key = h.topicId to h.sectionId?.trim().orEmpty()
                if (seenKeys.add(key)) selected.add(q to h)
            }
        }
        return selected
    }

    const val M1_TABLE_SCORE_BOOST = 0.03f

    /**
     * Merge M1-verified tables with round-robin semantic `768-d` hits using a score-sorted
     * merge (`M1 + 0.03f` boost) instead of blind M1-first slot reservation.
     * Benchmarked on 14 table queries: R@1 `0.643 -> 0.786`, R@3 `0.714 -> 0.929`, MRR@10 `0.733 -> 0.854`.
     */
    fun roundRobinTables(
        priorityM1: List<Triple<String, VectorHit, Boolean>>,
        perQueryTables: List<List<Triple<String, VectorHit, Boolean>>>,
        maxTotal: Int
    ): List<Triple<String, VectorHit, Boolean>> {
        if (maxTotal <= 0) return emptyList()
        val bestByGid = LinkedHashMap<String, Pair<Float, Triple<String, VectorHit, Boolean>>>()

        fun consider(item: Triple<String, VectorHit, Boolean>, boost: Float) {
            val gid = item.second.id.trim()
            if (gid.isEmpty()) return
            val effScore = (item.second.score + boost).coerceAtMost(1.0f)
            val prev = bestByGid[gid]
            if (prev == null || effScore > prev.first || (effScore == prev.first && item.third && !prev.second.third)) {
                bestByGid[gid] = effScore to item
            }
        }

        // Preserve facet balance by collecting round-robin semantic candidates up to a generous pool.
        val semCap = maxTotal * 2
        var semAdded = 0
        val maxLen = perQueryTables.maxOfOrNull { it.size } ?: 0
        for (depth in 0 until maxLen) {
            if (semAdded >= semCap) break
            for (lst in perQueryTables) {
                if (semAdded >= semCap) break
                if (depth < lst.size) {
                    val item = lst[depth]
                    if (item.second.id.trim().isNotEmpty()) {
                        consider(item, boost = 0f)
                        semAdded++
                    }
                }
            }
        }
        for (item in priorityM1) {
            consider(item, boost = M1_TABLE_SCORE_BOOST)
        }

        return bestByGid.values
            .sortedWith(
                compareByDescending<Pair<Float, Triple<String, VectorHit, Boolean>>> { it.first }
                    .thenBy { if (it.second.third) 0 else 1 }
                    .thenBy { it.second.second.id }
            )
            .take(maxTotal)
            .map { it.second }
    }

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

        val maxSem = semSlice.maxOfOrNull { it.score } ?: 0f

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

        val ranked = applyExactPins(
            ranked = pool.sortedWith(compareByDescending<String> { totalById[it] ?: 0f }.thenBy { it }),
            lexical = lexSlice,
            matchType = matchType,
            config = config
        )

        return HybridTopicRanking(
            rankedIds = ranked,
            scoresById = totalById,
            maxSemanticSim = maxSem,
            isLowConfidence = maxSem < config.lowConfidenceThreshold
        )
    }

    private fun applyExactPins(
        ranked: List<String>,
        lexical: List<LexicalTopicCandidate>,
        matchType: SearchDao.SearchMatchType,
        config: HybridFusionConfig
    ): List<String> {
        if (!config.pinExact || matchType !in EXACT_MATCH_TYPES || lexical.isEmpty()) return ranked
        val pinned = lexical.map { it.id }.filter { it.isNotBlank() }.distinct().take(config.pinCount)
        val pinnedSet = pinned.toSet()
        return pinned + ranked.filter { it !in pinnedSet }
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
        val finalShortlist = applyExactPins(reranked, lexical, matchType, config)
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
}
