package com.clinref.app.domain.embeddings

import com.clinref.app.data.SearchDao
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HybridSearchRankerTest {
    private fun hit(
        id: String,
        score: Float,
        kind: Int = 1,
        topicId: String = id,
        sectionId: String? = null
    ) = VectorHit(
        id = id,
        score = score,
        kind = kind,
        topicId = topicId,
        sectionId = sectionId,
        subtype = "medical_review",
        title = "Title $id",
        heading = "Heading $id"
    )

    @Test
    fun exactMatchPinningPreventsCosineNeighborDisplacement() {
        val lexical = listOf(
            LexicalTopicCandidate("85642", "Apixaban: Drug information"),
            LexicalTopicCandidate("1031", "AF oral anticoagulants")
        )
        val semantic = listOf(
            hit("99999", 0.95f),
            hit("85642", 0.80f)
        )
        val res = HybridSearchRanker.fuseTopics(
            lexical = lexical,
            semanticTopics = semantic,
            matchType = SearchDao.SearchMatchType.EXACT
        )
        assertEquals(listOf("85642", "1031", "99999"), res.rankedIds)
    }

    @Test
    fun calibratedFusionPromotesStrongSemanticHitOverWeakMultiTokenLexical() {
        val lexical = listOf(
            LexicalTopicCandidate("111", "Weak match"),
            LexicalTopicCandidate("222", "Noise")
        )
        val semantic = listOf(
            hit("453", 0.90f),
            hit("111", 0.65f)
        )
        val res = HybridSearchRanker.fuseTopics(
            lexical = lexical,
            semanticTopics = semantic,
            matchType = SearchDao.SearchMatchType.MULTI_TOKEN
        )
        assertEquals("453", res.rankedIds.first())
    }

    @Test
    fun tier2BoostPromotesTopicWithStrongSectionInsideTop30() {
        val lex = listOf(LexicalTopicCandidate("100", "A"), LexicalTopicCandidate("200", "B"))
        val t1 = HybridSearchRanker.fuseTopics(
            lexical = lex,
            semanticTopics = listOf(hit("100", 0.80f), hit("200", 0.78f)),
            matchType = SearchDao.SearchMatchType.MULTI_TOKEN
        )
        val secs = listOf(
            hit("200#H1", 0.95f, topicId = "200", sectionId = "H1"),
            hit("100#H1", 0.60f, topicId = "100", sectionId = "H1")
        )
        val boosted = HybridSearchRanker.applyTier2SectionBoost(t1, lex, secs, SearchDao.SearchMatchType.MULTI_TOKEN)
        assertEquals("200", boosted.first())
    }

    @Test
    fun linkedTablesPrecedeSemanticTablesAndRespectTableCriteriaCap() {
        val sem = listOf(hit("59746", 0.88f, kind = 2), hit("60000", 0.85f, kind = 2), hit("60001", 0.82f, kind = 2))
        val normal = HybridSearchRanker.selectPrefetchTables(listOf("52349"), sem, needsTableData = false)
        assertEquals(listOf("52349", "59746"), normal)

        val tableQuery = HybridSearchRanker.selectPrefetchTables(listOf("52349"), sem, needsTableData = true)
        assertEquals(listOf("52349", "59746", "60000", "60001"), tableQuery)
    }

    @Test
    fun triageUsesPureVectorAndIntentSignalsWithZeroWordLists() {
        val high = HybridTopicRanking(listOf("1031", "1022"), mapOf("1031" to 0.95f), 0.88f, 0.08f, isLowConfidence = false)
        val low = HybridTopicRanking(listOf("1031"), mapOf("1031" to 0.70f), 0.70f, 0.01f, isLowConfidence = true)
        val intents = IntentScores(mapOf("drug_monograph" to 0.81f, "pregnancy_lactation" to 0.79f, "pediatric" to 0.70f))

        val highTriage = HybridSearchRanker.triage(high, intents, prefetchedSectionCount = 3)
        assertFalse(highTriage.isLowConfidence)
        assertTrue(highTriage.needsDrugMonograph)
        assertTrue(highTriage.isPregnancyOrLactation)
        assertFalse(highTriage.isPediatric)
        assertEquals(3, highTriage.prefetchedSectionCount)

        val lowTriage = HybridSearchRanker.triage(low, IntentScores.EMPTY, prefetchedSectionCount = 0)
        assertTrue(lowTriage.isLowConfidence)
        assertFalse(lowTriage.needsDrugMonograph)
        assertFalse(lowTriage.needsTableData)
    }
}
