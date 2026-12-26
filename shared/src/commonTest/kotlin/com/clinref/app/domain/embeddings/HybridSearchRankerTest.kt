package com.clinref.app.domain.embeddings

import com.clinref.app.data.SearchDao
import com.clinref.app.domain.ai.QueryScope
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
    fun collapseSubsumedPublicDropsChildrenUnderAncestor() {
        val hits = listOf(
            VectorHit(
                id = "2636#H4220371780", score = 0.854f, kind = 1, topicId = "2636",
                sectionId = "H4220371780", subtype = "medical_review", title = "Constipation",
                heading = "INITIAL MEASURES > Optimizing fiber > Strategies > Fiber supplementation"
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
        val collapsed = HybridSearchRanker.collapseSubsumedPublic(hits)
        assertEquals(listOf("2636#H808981831", "112420#H3652078498"), collapsed.map { it.id })
    }

    @Test
    fun roundRobinSectionsBalancesSubqueriesAndCapsPerTopic() {
        val q1 = listOf(
            "q1" to hit("A#1", 0.95f, topicId = "A", sectionId = "1"),
            "q1" to hit("A#2", 0.94f, topicId = "A", sectionId = "2"),
            "q1" to hit("A#3", 0.93f, topicId = "A", sectionId = "3")
        )
        val q2 = listOf(
            "q2" to hit("B#1", 0.88f, topicId = "B", sectionId = "1"),
            "q2" to hit("C#1", 0.85f, topicId = "C", sectionId = "1")
        )
        val merged = HybridSearchRanker.roundRobinSections(emptyList(), listOf(q1, q2), maxTotal = 4, maxPerTopic = 2)
        assertEquals(listOf("A#1", "B#1", "A#2", "C#1"), merged.map { it.second.id })
        assertTrue(HybridSearchRanker.isSubtypeAllowed("medical_review", QueryScope.MEDICAL))
        assertFalse(HybridSearchRanker.isSubtypeAllowed("drug_general", QueryScope.MEDICAL))
    }
}
