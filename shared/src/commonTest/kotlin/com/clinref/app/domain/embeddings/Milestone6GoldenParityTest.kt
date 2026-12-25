package com.clinref.app.domain.embeddings

import com.clinref.app.data.SearchDao
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Frozen Milestone 3 parity fixtures replayed deterministically in `commonTest`
 * (zero `.litertlm` model or SQLite index required in CI).
 */
class Milestone6GoldenParityTest {
    private fun vec(id: String, score: Float, kind: Int = 1, topicId: String = id, sectionId: String? = null) =
        VectorHit(id, score, kind, topicId, sectionId, 0, "medical_review", "Title $id", "Heading $id")

    @Test
    fun pregnancyConstipationPrefetchPrioritizesLinkedTable52349OverSemanticTables() {
        val selected = HybridSearchRanker.selectPrefetchTables(
            m1MatchedTableIds = listOf("52349"),
            semanticTables = listOf(vec("59746", 0.90f, kind = 2), vec("60001", 0.85f, kind = 2)),
            needsTableData = false
        )
        assertEquals(listOf("52349", "59746", "60001"), selected)
    }

    @Test
    fun pregnancyNutrientsAndSpanishQueriesRecoverBuriedTargetsWithCalibratedWeights() {
        val lex = listOf(LexicalTopicCandidate("100", "Unrelated"), LexicalTopicCandidate("200", "Noise"))
        val sem = listOf(vec("453", 0.86f), vec("423", 0.84f), vec("100", 0.62f))
        val fused = HybridSearchRanker.fuseTopics(lex, sem, SearchDao.SearchMatchType.MULTI_TOKEN)
        assertEquals(listOf("453", "423"), fused.rankedIds.take(2))
        assertFalse(fused.isLowConfidence)

        val spanish = HybridSearchRanker.fuseTopics(emptyList(), listOf(vec("1031", 0.83f)), SearchDao.SearchMatchType.EMPTY)
        assertEquals("1031", spanish.rankedIds.first())
        assertFalse(spanish.isLowConfidence)
    }

    @Test
    fun advisoryAbstentionThresholdMatchesM3Calibration076() {
        val neg = HybridSearchRanker.fuseTopics(
            lexical = listOf(LexicalTopicCandidate("999", "Spurious FTS hit")),
            semanticTopics = listOf(vec("999", 0.692f)), // M3 near-domain negative median
            matchType = SearchDao.SearchMatchType.MULTI_TOKEN
        )
        assertTrue(neg.isLowConfidence)
        assertEquals(0.76f, HybridFusionConfig().lowConfidenceThreshold)
    }

    @Test
    fun lockedM3DefaultsRemainIntact() {
        val cfg = HybridFusionConfig()
        assertEquals(1.0f, cfg.wSem)
        assertEquals(0.15f, cfg.wLex)
        assertTrue(cfg.pinExact)
        assertEquals(2, cfg.pinCount)
        assertEquals(30, cfg.tier2ShortlistSize)
        assertEquals(6, cfg.prefetchSectionK)
        assertEquals(3, cfg.maxPrefetchSectionsPerTopic)
        assertEquals(4, cfg.prefetchTableK)
        assertEquals(4, cfg.prefetchTableMaxK)
    }
}
