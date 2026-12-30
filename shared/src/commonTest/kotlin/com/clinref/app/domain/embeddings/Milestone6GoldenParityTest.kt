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
    fun roundRobinTablesUsesScoreSortedMergeWithM1Boost003() {
        // 2026-12-30 audit benchmark (n=14 tables): score-sorted merge with M1 +0.03f boost
        // beats blind M1-first (R@1 0.786 vs 0.643, R@3 0.929 vs 0.714, MRR@10 0.854 vs 0.733).
        val m1 = listOf(Triple("constipation pregnancy", vec("52349", 0.75f, kind = 2), true))
        val sem = listOf(
            listOf(
                Triple("constipation pregnancy", vec("59746", 0.90f, kind = 2), false),
                Triple("constipation pregnancy", vec("60001", 0.77f, kind = 2), false)
            )
        )
        val selected = HybridSearchRanker.roundRobinTables(m1, sem, maxTotal = 4)
        // Strong 0.90 semantic stays #1; linked M1 52349 (0.75+0.03=0.78) edges past nearby 0.77 semantic.
        assertEquals(listOf("59746", "52349", "60001"), selected.map { it.second.id })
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
        assertEquals(0.76f, cfg.lowConfidenceThreshold)
    }
}
