package com.clinref.app.domain.ai

import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import com.clinref.app.data.ContentDao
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
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
            """{"intent":"ddx","resolved_question":"What is the DDx in a pregnant patient?","facets":["immunosuppression","lung"],"queries":[{"q":"nocardia","scope":"medical"},{"q":"nocardia","scope":"medical"},{"q":"gpa","scope":"invalid"}]}""",
            fallbackQuery = "raw vignette"
        )
        assertTrue(plan.rawOk)
        assertEquals("ddx", plan.intent)
        assertEquals("What is the DDx in a pregnant patient?", plan.resolvedQuestion)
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
            FetchedSection(topicId = "1", topicTitle = "T", sectionId = "H1", sectionTitle = "S1", contentSnippet = "A".repeat(1000) + ". " + "B".repeat(1000)),
            FetchedSection(topicId = "1", topicTitle = "T", sectionId = "H2", sectionTitle = "Stub", contentSnippet = "(Content included in section [H1] above)"),
            FetchedSection(topicId = "2", topicTitle = "T2", sectionId = "H1", sectionTitle = "S2", contentSnippet = "C".repeat(3000))
        )
        val tbls = listOf(
            FetchedGraphic("67943", "DDx", markdown = "Row 1\n".repeat(200))
        )
        val (outS, outT, stats) = PlannedRetrieval.packEvidenceBudget(
            secs, tbls, maxTotalChars = 3000
        )
        assertEquals(1, stats.droppedStubs)
        assertTrue(stats.totalChars <= 3000)
        assertEquals(2, outS.size)
        assertEquals(1, outT.size)
        assertTrue(outS[0].contentSnippet.endsWith("[... truncated for evidence budget ...]"))
        assertEquals(256_000, PlannedRetrieval.DEFAULT_MAX_EVIDENCE_CHARS)
        assertEquals(Triple(16, 8, 3), PlannedRetrieval.synthesisCapsForPlan("ddx", queryCount = 2))
        assertEquals(Triple(16, 8, 3), PlannedRetrieval.synthesisCapsForPlan("interaction", queryCount = 4))
        assertEquals(Triple(12, 6, 2), PlannedRetrieval.synthesisCapsForPlan("dosing", queryCount = 2))
    }

    @Test
    fun packEvidenceBudgetWaterFillsWithoutWastingFreeSpaceOrStarvingTail() {
        // 1. Short bundle fits completely — zero truncation even past the old 12 KB cap.
        val smallBundle = listOf(
            FetchedSection(topicId = "1", topicTitle = "Drug", sectionId = "F1", sectionTitle = "Dosing", contentSnippet = "A".repeat(25_000)),
            FetchedSection(topicId = "2", topicTitle = "Topic", sectionId = "H1", sectionTitle = "Summary", contentSnippet = "B".repeat(5_000))
        )
        val (fitSecs, _, fitStats) = PlannedRetrieval.packEvidenceBudget(smallBundle, emptyList(), maxTotalChars = 56_000)
        assertEquals(0, fitStats.sectionsTrimmed)
        assertEquals(25_000, fitSecs[0].contentSnippet.length)
        assertEquals(5_000, fitSecs[1].contentSnippet.length)

        // 2. Six equal oversized sections all survive instead of dropping S6.
        val sixOversized = (1..6).map { i ->
            FetchedSection(topicId = "$i", topicTitle = "T$i", sectionId = "H1", sectionTitle = "S$i", contentSnippet = "Sentence word ".repeat(1_200))
        }
        val (sixOut, _, sixStats) = PlannedRetrieval.packEvidenceBudget(sixOversized, emptyList(), maxTotalChars = 56_000)
        assertEquals(6, sixOut.size)
        assertEquals(6, sixStats.sectionsTrimmed)
        assertTrue(sixStats.totalChars <= 56_000)

        // 3. Mixed sizes keep all short/medium sections untouched and trim only the largest outlier.
        val mixedSizes = listOf(2_000, 3_000, 4_000, 8_000, 12_000, 20_000, 22_000, 35_000).mapIndexed { idx, len ->
            FetchedSection(topicId = "$idx", topicTitle = "T$idx", sectionId = "H1", sectionTitle = "S$idx", contentSnippet = "x".repeat(len))
        }
        val (mixedOut, _, mixedStats) = PlannedRetrieval.packEvidenceBudget(mixedSizes, emptyList(), maxTotalChars = 96_000)
        assertEquals(8, mixedOut.size)
        assertEquals(1, mixedStats.sectionsTrimmed)
        for (i in 0..6) {
            assertEquals(mixedSizes[i].contentSnippet.length, mixedOut[i].contentSnippet.length)
        }
        assertTrue(mixedOut[7].contentSnippet.length <= 25_000)
        assertTrue(mixedStats.totalChars <= 96_000)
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
        val streamingManager = StreamingManager()
        val result = orchestrator.runTurn(
            question = "ddx 49yo steroids vasculitis brain lung",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = testModel,
            providerParams = null,
            streamingManager = streamingManager,
            plannerExecutor = plannerExec,
            plannerModel = testModel
        )

        assertEquals(2, plannerExec.prompts.size)
        val selectorPromptText = plannerExec.prompts[1].messages.joinToString("\n") { it.textContent() }
        assertTrue("<limits>max_sections=16, max_tables=8, max_gaps=3</limits>" in selectorPromptText)
        assertFalse("[score=" in selectorPromptText)
        assertEquals(1, synthExec.prompts.size)
        val synthPromptText = synthExec.prompts.single().messages.joinToString("\n") { it.textContent() }
        assertTrue("[Topic: GPA and MPA]" in synthPromptText)
        assertTrue("| Nocardia | Immunocompromised |" in synthPromptText)
        assertTrue("Table: DDx cavitary lung lesions [Topic: Pulmonary nodule]:" in synthPromptText)
        assertFalse("[Topic: H1]" in synthPromptText)
        assertFalse("Table: DDx cavitary lung lesions:\n6986" in synthPromptText)
        val refTopicIds = result.topicRefs.map { it.topicId }.toSet()
        assertTrue("3117" in refTopicIds)
        assertTrue("5514" in refTopicIds)
        assertFalse("6986" in refTopicIds) // table-only parent stays attached to GraphicRef, not duplicated as an article
        assertFalse("9999" in refTopicIds)
        val gpaRef = result.topicRefs.first { it.topicId == "3117" }
        assertEquals("H1", gpaRef.sectionId)
        assertEquals("GPA and MPA", gpaRef.topicTitle)
        assertEquals("CLINICAL MANIFESTATIONS", gpaRef.label)
        assertEquals(listOf("67943"), result.graphicRefs.map { it.graphicId })
        assertEquals(listOf("6986"), result.graphicRefs.map { it.topicId })
        val uiState = streamingManager.uiState.value
        assertEquals(2, uiState.topicsConsultedCount)
        val discoveredTitles = uiState.discoveredSources.map { it.title }
        assertTrue("GPA and MPA" in discoveredTitles)
        assertTrue("Nocardia infections" in discoveredTitles)
        assertTrue("DDx cavitary lung lesions" in discoveredTitles)
        assertFalse("Pulmonary nodule" in discoveredTitles)
        assertFalse("H1" in discoveredTitles)
    }

    @Test
    fun extractInlineTableIdsHandlesClassOrderAndFiltersBoilerplateAndOrphans() {
        val html = """
            <a class="graphic graphic_table graphicRef82213">table 1</a>
            <a class='graphicRef72026 graphic_table'>table 2</a>
            <a class="graphic graphic_table graphicRef57469">boilerplate</a>
            <a class="graphic graphic_picture graphicRef145615">picture 1</a>
            <a class="graphic graphic_table graphicRef999999">orphan</a>
            <a class="graphic graphic_table graphicRef82213">dup</a>
        """.trimIndent()
        val ids = MedicalDatabaseTools.extractInlineTableIds(html, setOf("82213", "72026", "57469"))
        assertEquals(listOf("82213", "72026"), ids)

        // Internal hints must never appear in serialized LLM tool JSON.
        val serialized = Json.encodeToString(
            TopicSectionsResponse(
                topicId = "6704",
                topicTitle = "Pleural fluid eosinophilia",
                sectionTitles = mapOf("H3" to "DDx"),
                markdown = "text",
                inlineTableIdsBySection = mapOf("H3" to listOf("82213")),
                relatedTopicHints = listOf(ContentDao.TopicMeta("5715", "Pulmonary eosinophilia", "medical_review")),
                relatedCalculatorIds = listOf("93393")
            )
        )
        assertFalse("inlineTableIdsBySection" in serialized)
        assertFalse("relatedTopicHints" in serialized)
        assertFalse("relatedCalculatorIds" in serialized)
    }

    @Test
    fun fanoutLexicalAppliesInlineTablesRelatedConsensusAndLinkedCalculators() {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.searchTopics("pulmonary nodule", any()) } returns SearchTopicsResponse(
            query = "pulmonary nodule",
            matchType = "fts_hybrid",
            results = listOf(
                SearchResultTopicItem(id = "6986", title = "Pulmonary nodule", type = "medical"),
                SearchResultTopicItem(id = "3117", title = "GPA and MPA", type = "medical"),
                SearchResultTopicItem(id = "4330", title = "GPA Respiratory", type = "medical")
            ),
            matchedSections = listOf(
                MatchedSectionHint(topicId = "6986", topicTitle = "Pulmonary nodule", sectionId = "H3", heading = "DDx"),
                MatchedSectionHint(topicId = "3117", topicTitle = "GPA and MPA", sectionId = "H1", heading = "Manifestations"),
                MatchedSectionHint(topicId = "4330", topicTitle = "GPA Respiratory", sectionId = "H2", heading = "Evaluation")
            ),
            matchedTables = listOf(
                MatchedTableHint(graphicId = "62644", title = "Categories of pulmonary nodules", parentTopicId = "6986")
            )
        )
        every { tools.getTopicSectionsText("6986", any()) } returns TopicSectionsResponse(
            topicId = "6986",
            topicTitle = "Pulmonary nodule",
            sectionTitles = mapOf("H3" to "DDx"),
            markdown = "=== Section: H3 ===\nBenign vs malignant etiologies.",
            inlineTableIdsBySection = mapOf("H3" to listOf("62644", "99111")),
            relatedTopicHints = listOf(
                ContentDao.TopicMeta("3117", "GPA and MPA", "medical_review"),
                ContentDao.TopicMeta("4330", "GPA Respiratory", "medical_basics")
            ),
            relatedCalculatorIds = listOf("93393")
        )
        every { tools.getTopicSectionsText("3117", any()) } returns TopicSectionsResponse(
            topicId = "3117",
            topicTitle = "GPA and MPA",
            sectionTitles = mapOf("H1" to "Manifestations"),
            markdown = "=== Section: H1 ===\nGPA lung nodules.",
            relatedTopicHints = listOf(
                ContentDao.TopicMeta("4330", "GPA Respiratory", "medical_basics")
            )
        )
        every { tools.getTopicSectionsText("4330", any()) } returns TopicSectionsResponse(
            topicId = "4330",
            topicTitle = "GPA Respiratory",
            sectionTitles = mapOf("H2" to "Evaluation"),
            markdown = "=== Section: H2 ===\nEvaluate ANCA.",
            relatedTopicHints = listOf(
                ContentDao.TopicMeta("3117", "GPA and MPA", "medical_review")
            )
        )
        every { tools.getGraphicContent("62644") } returns GraphicContentResponse(
            graphicId = "62644", title = "Categories of pulmonary nodules", markdown = "| Cause | Note |\n|---|---|"
        )
        every { tools.getGraphicContent("99111") } returns GraphicContentResponse(
            graphicId = "99111", title = "Inline DDx Table", markdown = "| Finding | Likelihood |\n|---|---|"
        )
        every { tools.getTopicOverview("93393") } returns TopicOverviewResponse(
            topicId = "93393",
            title = "Calculator: Solitary pulmonary nodule",
            topicType = "calc",
            markdown = "=== Calculator: SPN ===\nInputs: age, diameter."
        )

        val pool = SemanticRetrievalService.fanoutLexicalOnly(
            queries = listOf(PlannedQuery("pulmonary nodule", QueryScope.MEDICAL, wantTables = true)),
            tools = tools,
            intent = "ddx",
            needCalculator = true
        )

        // #3 Existing inline table boosted (+0.04) and missing inline table backfilled.
        val t62644 = pool.tables.first { it.graphicId == "62644" }
        assertTrue(t62644.score > 0.75f, "Expected inline citation boost on 62644, got ${t62644.score}")
        assertEquals(1, pool.inlineTablesAdded)
        assertTrue(pool.tables.any { it.graphicId == "99111" && it.parentTopicId == "6986" })

        // #2 Topic 3117 linked by 2 medical_review sources (6986 + 4330) gets +0.03; 4330 only got medical_basics edges so no boost.
        val s3117 = pool.sections.first { it.topicId == "3117" }
        val s4330 = pool.sections.first { it.topicId == "4330" }
        assertEquals(1, pool.relatedBoostedTopics)
        assertTrue(s3117.score > 0.77f, "Expected consensus boost on 3117, got ${s3117.score}")
        assertEquals(0.75f, s4330.score)

        // #5 Linked calculator 93393 appended when needCalculator = true.
        assertEquals(1, pool.linkedCalcsAdded)
        assertTrue(pool.sections.any { it.topicId == "93393" && it.sectionId == "FULL" })

        // And NO calculator fetched when needCalculator = false.
        val poolNoCalc = SemanticRetrievalService.fanoutLexicalOnly(
            queries = listOf(PlannedQuery("pulmonary nodule", QueryScope.MEDICAL, wantTables = true)),
            tools = tools,
            intent = "ddx",
            needCalculator = false
        )
        assertEquals(0, poolNoCalc.linkedCalcsAdded)
        assertFalse(poolNoCalc.sections.any { it.topicId == "93393" })
    }

    @Test
    fun fanoutLexicalOnlyPromotesTopCalculatorEvenWhenMatchedSectionsFull() {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.searchTopics("Cockcroft-Gault creatinine clearance", any()) } returns SearchTopicsResponse(
            query = "Cockcroft-Gault creatinine clearance",
            matchType = "multi_token",
            results = listOf(
                SearchResultTopicItem("13496", "Calculator: Creatinine clearance estimate by Cockcroft-Gault equation", "calc"),
                SearchResultTopicItem("2359", "Assessment of kidney function", "medical")
            ),
            matchedSections = (1..4).map { i ->
                MatchedSectionHint("2359", "Assessment of kidney function", "H$i", "Section $i")
            }
        )
        every { tools.getTopicOverview("13496") } returns TopicOverviewResponse(
            topicId = "13496",
            title = "Calculator: Creatinine clearance estimate by Cockcroft-Gault equation",
            topicType = "calc",
            markdown = "Estimated_creatinine_clearance = Sex * ((140 - Age) / (Serum_creatinine)) * (Weight / 72)"
        )
        every { tools.getTopicSectionsText("13496", listOf("FULL")) } returns TopicSectionsResponse(
            topicId = "13496",
            topicTitle = "Calculator: Creatinine clearance estimate by Cockcroft-Gault equation",
            sectionTitles = mapOf("FULL" to "Calculator: Cockcroft-Gault"),
            markdown = "Estimated_creatinine_clearance = Sex * ((140 - Age) / (Serum_creatinine)) * (Weight / 72)"
        )
        every { tools.getTopicSectionsText("2359", any()) } returns TopicSectionsResponse(
            topicId = "2359",
            topicTitle = "Assessment of kidney function",
            sectionTitles = (1..4).associate { "H$it" to "Section $it" },
            markdown = (1..4).joinToString("\n\n") { "=== Section: H$it ===\nBody $it." }
        )

        val pool = SemanticRetrievalService.fanoutLexicalOnly(
            queries = listOf(PlannedQuery("Cockcroft-Gault creatinine clearance", QueryScope.MEDICAL, wantTables = false)),
            tools = tools,
            intent = "dosing",
            needCalculator = true
        )
        assertTrue(pool.sections.any { it.topicId == "13496" && it.sectionId == "FULL" })

        val poolNoCalc = SemanticRetrievalService.fanoutLexicalOnly(
            queries = listOf(PlannedQuery("Cockcroft-Gault creatinine clearance", QueryScope.MEDICAL, wantTables = false)),
            tools = tools,
            intent = "dosing",
            needCalculator = false
        )
        assertFalse(poolNoCalc.sections.any { it.topicId == "13496" })
    }

    @Test
    fun followUpResolvedQuestionReachesSynthesisWithoutHistoryLeak() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.searchTopics("community-acquired pneumonia pregnancy", any()) } returns SearchTopicsResponse(
            query = "community-acquired pneumonia pregnancy",
            matchType = "exact",
            results = listOf(SearchResultTopicItem("1001", "CAP in pregnancy", "medical")),
            matchedSections = listOf(MatchedSectionHint("1001", "CAP in pregnancy", "H1", "Empiric therapy"))
        )
        every { tools.getTopicSectionsText("1001", any()) } returns TopicSectionsResponse(
            topicId = "1001",
            topicTitle = "CAP in pregnancy",
            sectionTitles = mapOf("H1" to "Empiric therapy"),
            markdown = "=== Section: H1 ===\nUse beta-lactam plus azithromycin."
        )
        val history = listOf(
            MessageEntity(id = "1", conversationId = "c", role = "user", content = "CAP treatment with penicillin allergy?", timestamp = 1L),
            MessageEntity(id = "2", conversationId = "c", role = "assistant", content = "OLD_ASSISTANT_HALLUCINATION_MARKER", timestamp = 2L)
        )
        val plannerExec = ScriptedExecutor(
            mutableListOf(
                """{"intent":"treatment","resolved_question":"What about CAP treatment in pregnancy with penicillin allergy?","facets":["pregnancy","penicillin allergy"],"queries":[{"q":"community-acquired pneumonia pregnancy","scope":"medical"}]}"""
            )
        )
        val synthExec = ScriptedExecutor(mutableListOf("**Use aztreonam-based alternatives per retrieved guidance.**"))
        val orchestrator = ClinicalOrchestrator(medicalDatabaseTools = tools, semanticRetrievalService = null)
        orchestrator.runTurn(
            question = "what about in pregnancy?",
            patientProfile = PatientProfile(),
            chatHistory = history,
            executor = synthExec,
            model = testModel,
            providerParams = null,
            streamingManager = StreamingManager(),
            plannerExecutor = plannerExec,
            plannerModel = testModel
        )
        val synthPromptText = synthExec.prompts.single().messages.joinToString("\n") { it.textContent() }
        assertTrue("<clinical_inquiry>\nwhat about in pregnancy?\n</clinical_inquiry>" in synthPromptText)
        assertTrue("<followup_context>\nWhat about CAP treatment in pregnancy with penicillin allergy?\n</followup_context>" in synthPromptText)
        assertFalse("OLD_ASSISTANT_HALLUCINATION_MARKER" in synthPromptText)
    }
}
