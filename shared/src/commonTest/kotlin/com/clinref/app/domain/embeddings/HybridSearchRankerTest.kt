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
        val sem = listOf(
            hit("59746", 0.88f, kind = 2),
            hit("60000", 0.85f, kind = 2),
            hit("60001", 0.82f, kind = 2),
            hit("60002", 0.80f, kind = 2)
        )
        val normal = HybridSearchRanker.selectPrefetchTables(listOf("52349"), sem, needsTableData = false)
        assertEquals(listOf("52349", "59746", "60000", "60001"), normal)

        val tableQuery = HybridSearchRanker.selectPrefetchTables(listOf("52349"), sem, needsTableData = true)
        assertEquals(listOf("52349", "59746", "60000", "60001"), tableQuery)
    }

    @Test
    fun selectDiverseSectionsCapsPerTopicAndBackfillsRemainingSlots() {
        val hits = listOf(
            hit("A#1", 0.95f, topicId = "A", sectionId = "1"),
            hit("A#2", 0.94f, topicId = "A", sectionId = "2"),
            hit("A#3", 0.93f, topicId = "A", sectionId = "3"),
            hit("A#4", 0.92f, topicId = "A", sectionId = "4"),
            hit("B#1", 0.85f, topicId = "B", sectionId = "1"),
            hit("B#2", 0.84f, topicId = "B", sectionId = "2"),
            hit("C#1", 0.80f, topicId = "C", sectionId = "1")
        )
        val selected = HybridSearchRanker.selectDiverseSections(hits)
        assertEquals(6, selected.size)
        assertEquals(listOf("A#1", "A#2", "A#3", "B#1", "B#2", "C#1"), selected.map { it.id })

        // Backfills from deferred A#4 when fewer than 6 diverse sections exist.
        val singleTopic = hits.take(4)
        assertEquals(4, HybridSearchRanker.selectDiverseSections(singleTopic).size)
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

    @Test
    fun selectDiverseSectionsCollapsesSubsumedChildrenUnderAncestor() {
        val hits = listOf(
            VectorHit(
                id = "2636#H4220371780", score = 0.854f, kind = 1, topicId = "2636",
                sectionId = "H4220371780", subtype = "medical_review", title = "Constipation",
                heading = "INITIAL MEASURES > Optimizing fiber > Strategies > Fiber supplementation"
            ),
            VectorHit(
                id = "2636#H3894129084", score = 0.847f, kind = 1, topicId = "2636",
                sectionId = "H3894129084", subtype = "medical_review", title = "Constipation",
                heading = "INITIAL MEASURES > Optimizing fiber > Strategies > High-fiber foods"
            ),
            VectorHit(
                id = "2636#H808981831", score = 0.836f, kind = 1, topicId = "2636",
                sectionId = "H808981831", subtype = "medical_review", title = "Constipation",
                heading = "INITIAL MEASURES > Optimizing fiber"
            ),
            VectorHit(
                id = "112420#H3652078498", score = 0.820f, kind = 1, topicId = "112420",
                sectionId = "H3652078498", subtype = "medical_review", title = "Prenatal care",
                heading = "Prenatal care > Constipation"
            )
        )
        val selected = HybridSearchRanker.selectDiverseSections(hits)
        assertEquals(listOf("2636#H808981831", "112420#H3652078498"), selected.map { it.id })
    }

    @Test
    fun selectPrefetchTablesFiltersNoisyM1TablesAndFailsOpenWhenUnindexed() {
        val sem = listOf(
            hit("59746", 0.784f, kind = 2),
            hit("62957", 0.765f, kind = 2),
            hit("103146", 0.764f, kind = 2)
        )
        val m1Scores = mapOf(
            "52349" to 0.746f,
            "59746" to 0.784f,
            "90186" to 0.671f,
            "91103" to 0.548f
        )
        val picked = HybridSearchRanker.selectPrefetchTables(
            m1MatchedTableIds = listOf("52349", "59746", "90186", "91103", "unindexed_new"),
            semanticTables = sem,
            needsTableData = false,
            m1TableScores = m1Scores
        )
        assertEquals(listOf("52349", "59746", "unindexed_new", "62957"), picked)
    }
}
