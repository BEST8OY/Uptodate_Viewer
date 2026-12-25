package com.clinref.app.domain.embeddings

import com.clinref.app.data.EmbeddingDao
import com.clinref.app.data.SearchDao

/** Output of a single local hybrid retrieval pass over Tier 1 + Tier 2 vectors. */
data class LocalHybridOutcome(
    val rankedTopicIds: List<String>,
    val topicHitsById: Map<String, VectorHit>,
    val topSections: List<VectorHit>,
    val topTables: List<VectorHit>,
    val intents: IntentScores,
    val triage: LocalRetrievalTriage,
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
        val intents = embeddingDao.scoreIntents(queryVec768)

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

        val topSections = HybridSearchRanker.selectDiverseSections(secHits, config)
        val triage = HybridSearchRanker.triage(
            topicRanking = tier1,
            intents = intents,
            prefetchedSectionCount = topSections.size,
            config = config
        )

        return LocalHybridOutcome(
            rankedTopicIds = finalTopicIds,
            topicHitsById = topicHitsById,
            topSections = topSections,
            topTables = semTables,
            intents = intents,
            triage = triage,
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

    /** Score precomputed `task: classification` intent prototypes from cached `search` `768-d` vector. */
    fun scoreIntents(queryVec768: FloatArray): IntentScores =
        embeddingDao.scoreIntents(queryVec768)

    /** Compute max-pooled `768-d` cosine similarity for specific M1 linked graphic table IDs. */
    fun scoreTablesById(tableIds: Collection<String>, queryVec768: FloatArray): Map<String, Float> =
        embeddingDao.scoreTablesById(tableIds, queryVec768)
}
