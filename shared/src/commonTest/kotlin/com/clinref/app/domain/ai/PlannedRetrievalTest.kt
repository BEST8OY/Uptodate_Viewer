package com.clinref.app.domain.ai

import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import com.clinref.app.data.GraphicContentResponse
import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.OutlineGraphicItem
import com.clinref.app.data.OutlineSectionItem
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicOverviewResponse
import com.clinref.app.data.TopicSectionsResponse
import com.clinref.app.data.local.entity.MessageEntity
import com.clinref.app.domain.embeddings.HybridSearchRanker
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlannedRetrievalTest {

    private val testModel = LLModel(
        provider = LLMProvider.Google,
        id = "test-model",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Temperature),
        contextLength = 128_000L,
        maxOutputTokens = 4_096L
    )

    private class ScriptedExecutor(
        private val replies: MutableList<String>
    ) : PromptExecutor() {
        val prompts = mutableListOf<Prompt>()

        override suspend fun execute(
            prompt: Prompt,
            model: LLModel,
            tools: List<ai.koog.agents.core.tools.ToolDescriptor>
        ): Message.Assistant {
            prompts.add(prompt)
            val text = if (replies.isNotEmpty()) replies.removeAt(0) else ""
            return Message.Assistant(content = text, metaInfo = ResponseMetaInfo.Empty)
        }

        override fun executeStreaming(
            prompt: Prompt,
            model: LLModel,
            tools: List<ai.koog.agents.core.tools.ToolDescriptor>
        ): Flow<StreamFrame> = flow {
            prompts.add(prompt)
            val text = if (replies.isNotEmpty()) replies.removeAt(0) else ""
            emit(StreamFrame.TextDelta(text))
            emit(StreamFrame.End(finishReason = "stop", metaInfo = ResponseMetaInfo.Empty))
        }

        override suspend fun moderate(
            prompt: Prompt,
            model: LLModel
        ): ai.koog.prompt.dsl.ModerationResult = error("unused")

        override fun close() = Unit
    }

    @Test
    fun parseJsonObjectStripsThoughtsAndFences() {
        val raw = "<thought>internal</thought>\n```json\n{\"intent\":\"ddx\",\"queries\":[{\"q\":\"nocardia\",\"scope\":\"medical\"}]}\n```"
        val obj = PlannedRetrieval.parseJsonObject(raw)
        assertNotNull(obj)
        assertEquals("ddx", obj["intent"]?.toString()?.trim('"'))
    }

    @Test
    fun parseRetrievalPlanValidAndFallback() {
        val plan = PlannedRetrieval.parseRetrievalPlan(
            """{"intent":"ddx","facets":["immunosuppression","lung"],"queries":[{"q":"nocardia","scope":"medical"},{"q":"nocardia","scope":"medical"},{"q":"gpa","scope":"invalid"}]}""",
            fallbackQuery = "raw vignette"
        )
        assertTrue(plan.rawOk)
        assertEquals("ddx", plan.intent)
        assertEquals(2, plan.queries.size)
        assertEquals(QueryScope.MEDICAL, plan.queries[1].scope)

        val fb = PlannedRetrieval.parseRetrievalPlan("not json", fallbackQuery = "raw vignette")
        assertFalse(fb.rawOk)
        assertEquals(listOf(PlannedQuery("raw vignette", QueryScope.BOTH, true)), fb.queries)
    }

    @Test
    fun parseSelectionDecisionDropsHallucinatedKeys() {
        val dec = PlannedRetrieval.parseSelectionDecision(
            """{"keep_sections":["S2","S999","S2","S1"],"keep_tables":["T1","T404"],"gap_queries":[{"q":"aspergillus"},{"q":"sarcoidosis"},{"q":"extra"}]}""",
            validSectionKeys = setOf("S1", "S2"),
            validTableKeys = setOf("T1"),
            maxGaps = 2
        )
        assertTrue(dec.rawOk)
        assertEquals(listOf("S2", "S1"), dec.keepSections)
        assertEquals(listOf("T1"), dec.keepTables)
        assertEquals(2, dec.gapQueries.size)
    }

    @Test
    fun subtypeFilteringSuppressesHandoutsAndRespectsScope() {
        assertTrue(HybridSearchRanker.isSubtypeAllowed("medical_review", QueryScope.MEDICAL))
        assertFalse(HybridSearchRanker.isSubtypeAllowed("medical_basics", QueryScope.MEDICAL))
        assertFalse(HybridSearchRanker.isSubtypeAllowed("medical_patient", QueryScope.BOTH))
        assertFalse(HybridSearchRanker.isSubtypeAllowed("drug_patient", QueryScope.DRUG))
        assertFalse(HybridSearchRanker.isSubtypeAllowed("drug_general", QueryScope.MEDICAL))
        assertTrue(HybridSearchRanker.isSubtypeAllowed("drug_general", QueryScope.DRUG))
        assertTrue(HybridSearchRanker.isSubtypeAllowed("drug_general", QueryScope.BOTH))
    }

    @Test
    fun formatRecentHistoryClipsAndExcludesCurrent() {
        val history = listOf(
            MessageEntity(id = "1", conversationId = "c", role = "user", content = "first question", timestamp = 1L),
            MessageEntity(id = "2", conversationId = "c", role = "assistant", content = "A".repeat(500), timestamp = 2L),
            MessageEntity(id = "3", conversationId = "c", role = "user", content = "what about renal dose?", timestamp = 3L)
        )
        val formatted = PlannedRetrieval.formatRecentHistory(history, currentQuestion = "what about renal dose?", maxTurns = 4)
        assertTrue("Clinician: first question" in formatted)
        assertTrue("..." in formatted)
        assertFalse("renal dose" in formatted)
    }

    @Test
    fun packEvidenceBudgetCapsTotalAndDropsStubs() {
        val secs = listOf(
            FetchedSection("1", "H1", "T", "S1", "A".repeat(1000) + ". " + "B".repeat(1000)),
            FetchedSection("1", "H2", "T", "Stub", "(Content included in section [H1] above)"),
            FetchedSection("2", "H1", "T2", "S2", "C".repeat(3000))
        )
        val tbls = listOf(
            FetchedGraphic("67943", "DDx", markdown = "Row 1\n".repeat(200))
        )
        val (outS, outT, stats) = PlannedRetrieval.packEvidenceBudget(
            secs, tbls, maxTotalChars = 3000, maxSectionChars = 1200, maxTableChars = 1000
        )
        assertEquals(1, stats.droppedStubs)
        assertTrue(stats.totalChars <= 3000)
        assertTrue(outS.isNotEmpty())
        assertEquals(1, outT.size)
        assertTrue(outS[0].contentSnippet.endsWith("[... truncated for evidence budget ...]"))
        assertEquals(72_000, PlannedRetrieval.maxEvidenceCharsForIntent("ddx", 56_000))
        assertEquals(56_000, PlannedRetrieval.maxEvidenceCharsForIntent("dosing", 56_000))
    }

    @Test
    fun plannedOrchestratorRunsLexicalPlanSelectGapFillAndSyncsRefs() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.searchTopics("granulomatosis with polyangiitis", any()) } returns SearchTopicsResponse(
            query = "granulomatosis with polyangiitis",
            matchType = "exact",
            results = listOf(
                SearchResultTopicItem(id = "3117", title = "GPA and MPA", type = "medical"),
                SearchResultTopicItem(id = "9999", title = "Noise Topic", type = "medical")
            ),
            matchedSections = listOf(
                MatchedSectionHint(topicId = "3117", topicTitle = "GPA and MPA", sectionId = "H1", heading = "CLINICAL MANIFESTATIONS"),
                MatchedSectionHint(topicId = "9999", topicTitle = "Noise Topic", sectionId = "H2", heading = "NOISE")
            ),
            matchedTables = listOf(
                MatchedTableHint(graphicId = "67943", title = "DDx cavitary lung lesions", parentTopicId = "6986")
            )
        )
        every { tools.searchTopics("nocardia", any()) } returns SearchTopicsResponse(
            query = "nocardia",
            matchType = "exact",
            results = listOf(SearchResultTopicItem(id = "5514", title = "Nocardia infections", type = "medical")),
            matchedSections = listOf(
                MatchedSectionHint(topicId = "5514", topicTitle = "Nocardia infections", sectionId = "H1", heading = "Pulmonary")
            )
        )
        every { tools.getTopicSectionsText("3117", any()) } returns TopicSectionsResponse(
            topicId = "3117",
            topicTitle = "GPA and MPA",
            sectionTitles = mapOf("H1" to "CLINICAL MANIFESTATIONS"),
            markdown = "=== Section: H1 ===\nGPA causes lung nodules."
        )
        every { tools.getTopicSectionsText("9999", any()) } returns TopicSectionsResponse(
            topicId = "9999",
            topicTitle = "Noise Topic",
            sectionTitles = mapOf("H2" to "NOISE"),
            markdown = "=== Section: H2 ===\nIrrelevant noise."
        )
        every { tools.getTopicSectionsText("5514", any()) } returns TopicSectionsResponse(
            topicId = "5514",
            topicTitle = "Nocardia infections",
            sectionTitles = mapOf("H1" to "Pulmonary"),
            markdown = "=== Section: H1 ===\nNocardia causes lung nodules and brain abscesses."
        )
        every { tools.getGraphicContent("67943") } returns GraphicContentResponse(
            graphicId = "67943",
            title = "DDx cavitary lung lesions",
            markdown = "| Cause | Note |\n|---|---|\n| Nocardia | Immunocompromised |"
        )
        every { tools.getTopicOverview(any()) } returns TopicOverviewResponse(
            topicId = "3117",
            title = "GPA and MPA",
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "H1", title = "CLINICAL MANIFESTATIONS")),
            graphics = listOf(OutlineGraphicItem(id = "67943", title = "DDx cavitary lung lesions"))
        )
        every { tools.getTopicTitle(any()) } returns "Pulmonary nodule"

        val plannerExec = ScriptedExecutor(
            mutableListOf(
                """{"intent":"ddx","facets":["vasculitis","lung masses","brain lesions"],"queries":[{"q":"granulomatosis with polyangiitis","scope":"medical","want_tables":true}]}""",
                """{"keep_sections":["S1"],"keep_tables":["T1"],"gap_queries":[{"q":"nocardia","scope":"medical","want_tables":false}]}"""
            )
        )
        val synthExec = ScriptedExecutor(
            mutableListOf("**Opportunistic infection and GPA are leading considerations.**")
        )
        val orchestrator = ClinicalOrchestrator(medicalDatabaseTools = tools, semanticRetrievalService = null)
        val result = orchestrator.runTurn(
            question = "ddx 49yo steroids vasculitis brain lung",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = testModel,
            providerParams = null,
            streamingManager = StreamingManager(),
            plannerExecutor = plannerExec,
            plannerModel = testModel
        )

        assertEquals(2, plannerExec.prompts.size)
        assertEquals(1, synthExec.prompts.size)
        val refTopicIds = result.topicRefs.map { it.topicId }.toSet()
        assertTrue("3117" in refTopicIds)
        assertTrue("5514" in refTopicIds)
        assertFalse("9999" in refTopicIds)
        assertEquals(listOf("67943"), result.graphicRefs.map { it.graphicId })
    }
}
