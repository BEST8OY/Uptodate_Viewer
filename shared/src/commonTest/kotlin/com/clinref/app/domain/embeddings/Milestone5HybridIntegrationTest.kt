package com.clinref.app.domain.embeddings

import com.clinref.app.data.EmbeddingDao
import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.OutlineSectionItem
import com.clinref.app.data.SearchDao
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicOverviewResponse
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
import com.clinref.app.domain.ai.DecisionGates
import com.clinref.app.repository.SearchRepository
import com.clinref.app.repository.SearchRepositoryOutcome
import com.clinref.app.ui.search.SearchViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Milestone5HybridIntegrationTest {

    @Test
    fun enrichOverviewForOffModeAddsRecommendedSectionIds() {
        val overview = TopicOverviewResponse(
            topicId = "16659",
            title = "Taking medicines during pregnancy",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "H6761904", title = "What can I take to treat constipation?", level = 1),
                OutlineSectionItem(id = "H999", title = "References", level = 1)
            )
        )
        val raw = Json.encodeToString(TopicOverviewResponse.serializer(), overview)
        val enriched = DecisionGates.enrichOverviewForOffMode(
            toolJson = raw,
            overview = overview,
            matchedSections = emptyList(),
            recommendedSectionIds = listOf("H6761904"),
            recommendedGraphicIds = listOf("52349")
        )
        val obj = Json.parseToJsonElement(enriched).jsonObject
        val recSecs = obj["recommendedSectionIds"]!!.jsonArray.map { it.jsonPrimitive.content }
        val recGfxs = obj["recommendedGraphicIds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("H6761904"), recSecs)
        assertEquals(listOf("52349"), recGfxs)
        // Boilerplate References stripped cleanly.
        assertEquals(1, obj["sections"]!!.jsonArray.size)
    }

    @Test
    fun searchViewModelFullTextIncludesUiOnlyAlgorithmsWithoutAffectingTopicsMode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val searchRepo = mockk<SearchRepository>()
            every { searchRepo.hasFtsDatabase() } returns true
            every { searchRepo.searchFullText("meningitis flowchart", Audience.ALL, any()) } returns emptyList()

            val fakeVec = FloatArray(768) { if (it == 0) 1f else 0f }
            val service = mockk<SemanticRetrievalService>()
            every { service.isTier1Ready } returns true
            every { service.isUiMediaReady } returns true
            every { service.config } returns HybridFusionConfig()
            coEvery { service.embedSearchVector768("meningitis flowchart") } returns fakeVec
            every { service.searchUiMedia(fakeVec, any()) } returns listOf(
                VectorHit("50114", 0.91f, 4, "50114", null, 0, "graphic_algorithm", "Bacterial meningitis algorithm", "")
            )
            every {
                service.rerankTopicsAndSections(emptyList(), SearchDao.SearchMatchType.EMPTY, fakeVec)
            } returns LocalHybridOutcome(
                rankedTopicIds = listOf("1290"),
                topicHitsById = mapOf("1290" to VectorHit("1290", 0.85f, 1, "1290", null, 0, "medical_review", "Bacterial meningitis", "")),
                topSections = emptyList(),
                topTables = emptyList(),
                intents = IntentScores.EMPTY,
                triage = LocalRetrievalTriage(
                    isLowConfidence = false,
                    needsDrugMonograph = false,
                    needsTableData = false,
                    isPediatric = false,
                    isPregnancyOrLactation = false,
                    maxTopicSim = 0.85f,
                    topMargin = 0.05f,
                    prefetchedSectionCount = 0
                ),
                maxTopicSim = 0.85f
            )

            val vm = SearchViewModel(
                searchRepository = searchRepo,
                ioDispatcher = dispatcher,
                semanticRetrievalService = service
            )
            vm.onSearchModeChanged(SearchViewModel.SearchMode.FULL_TEXT)
            vm.search("meningitis flowchart")
            advanceUntilIdle()

            val results = vm.searchResults.value
            assertTrue(results.any { it is SearchResult.Graphic && it.graphicId == "50114" })
            assertTrue(results.any { it is SearchResult.Topic && it.topicId == "1290" })
            assertEquals("Showing semantic matches", vm.searchNotice.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun semanticRetrievalServiceNeverCallsUiMediaDuringTopicRanking() {
        val dao = mockk<EmbeddingDao>()
        val embedder = mockk<QueryEmbedder>()
        every { embedder.isAvailable } returns true
        every { dao.getStatus() } returns EmbeddingPackStatus(
            isAvailable = true,
            tier = "full",
            dimByKind = mapOf("1" to 256, "2" to 768, "3" to 768, "4" to 256, "topic" to 256),
            modelId = "embeddinggemma-2-text-270m",
            isStale = false,
            topicCount = 1,
            docCount = 1,
            mediaCount = 1,
            sectionCount = 1
        )
        every { dao.searchTopics(any(), any()) } returns emptyList()
        every { dao.searchCalculators(any(), any()) } returns emptyList()
        every { dao.searchTables(any(), any()) } returns emptyList()
        every { dao.scoreIntents(any()) } returns IntentScores.EMPTY
        every { dao.searchSectionsForTopics(any(), any(), any()) } returns emptyList()

        val service = SemanticRetrievalService(dao, embedder)
        service.rerankTopicsAndSections(
            lexical = listOf(LexicalTopicCandidate("16659", "Taking medicines during pregnancy")),
            matchType = SearchDao.SearchMatchType.MULTI_TOKEN,
            queryVec768 = FloatArray(768) { if (it == 0) 1f else 0f }
        )
        verify(exactly = 0) { dao.searchUiMedia(any(), any()) }
    }

    @Test
    fun preRunLocalPrefetchRunsBeforeStage1AndIncludesAllSectionExcerptsInManifest() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.getTopicTitle("16659") } returns "Taking medicines during pregnancy"
        every { tools.getSectionTitle("16659", "H1") } returns "Constipation"
        every { tools.getSectionTitle("16659", "H2") } returns "Fiber intake"
        every { tools.searchTopics("constipation in pregnancy") } returns SearchTopicsResponse(
            query = "constipation in pregnancy",
            results = listOf(SearchResultTopicItem("16659", "Taking medicines during pregnancy")),
            matchType = "multi_token",
            matchedTables = listOf(MatchedTableHint(graphicId = "52349", title = "Amount of fiber in different foods"))
        )
        every { tools.getTopicSectionsText("16659", listOf("H1", "H2")) } returns com.clinref.app.data.TopicSectionsResponse(
            topicId = "16659",
            topicTitle = "Taking medicines during pregnancy",
            sectionTitles = mapOf("H1" to "Constipation", "H2" to "Fiber intake"),
            markdown = "### Constipation\n" + "First section detail ".repeat(40) + "\n\n### Fiber intake\nSecond section UNIQUE_MARKER_XYZ"
        )
        every { tools.getGraphicContent("52349") } returns com.clinref.app.data.GraphicContentResponse(
            graphicId = "52349",
            title = "Amount of fiber in different foods",
            markdown = "Psyllium | 1 tbsp | 7 g fiber"
        )

        val fakeVec = FloatArray(768) { if (it == 0) 1f else 0f }
        val service = mockk<SemanticRetrievalService>()
        every { service.isTier1Ready } returns true
        every { service.isTier2Ready } returns true
        every { service.config } returns HybridFusionConfig()
        every { service.scoreTablesById(any(), any()) } returns mapOf("52349" to 0.746f)
        coEvery { service.embedSearchVector768("constipation in pregnancy") } returns fakeVec
        every { service.rerankTopicsAndSections(any(), any(), fakeVec) } returns LocalHybridOutcome(
            rankedTopicIds = listOf("16659"),
            topicHitsById = mapOf("16659" to VectorHit("16659", 0.88f, 1, "16659", null, 0, "medical_basics", "Taking medicines during pregnancy", "")),
            topSections = listOf(
                VectorHit("16659#H1", 0.90f, 1, "16659", "H1", 0, "medical_basics", "Taking medicines during pregnancy", "Constipation"),
                VectorHit("16659#H2", 0.87f, 1, "16659", "H2", 0, "medical_basics", "Taking medicines during pregnancy", "Fiber intake")
            ),
            topTables = emptyList(),
            intents = IntentScores.EMPTY,
            triage = LocalRetrievalTriage(
                isLowConfidence = false,
                needsDrugMonograph = false,
                needsTableData = false,
                isPediatric = false,
                isPregnancyOrLactation = true,
                maxTopicSim = 0.88f,
                topMargin = 0.06f,
                prefetchedSectionCount = 2
            ),
            maxTopicSim = 0.88f
        )

        val capturedPrompts = mutableListOf<ai.koog.prompt.Prompt>()
        val fakeExecutor = object : ai.koog.prompt.executor.model.PromptExecutor() {
            override suspend fun execute(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel,
                tools: List<ai.koog.agents.core.tools.ToolDescriptor>
            ): ai.koog.prompt.message.Message.Assistant {
                capturedPrompts.add(prompt)
                return ai.koog.prompt.message.Message.Assistant(
                    content = "Evidence retrieved.",
                    metaInfo = ai.koog.prompt.message.ResponseMetaInfo(ai.koog.utils.time.KoogClock.System.now())
                )
            }

            override fun executeStreaming(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel,
                tools: List<ai.koog.agents.core.tools.ToolDescriptor>
            ): kotlinx.coroutines.flow.Flow<ai.koog.prompt.streaming.StreamFrame> =
                kotlinx.coroutines.flow.flowOf(
                    ai.koog.prompt.streaming.StreamFrame.TextDelta("**Psyllium and dietary fiber are safe first-line options.**")
                )

            override suspend fun moderate(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel
            ): ai.koog.prompt.dsl.ModerationResult =
                ai.koog.prompt.dsl.ModerationResult(isHarmful = false, categories = emptyMap())

            override fun close() = Unit
        }

        val orchestrator = com.clinref.app.domain.ai.ClinicalOrchestrator(
            medicalDatabaseTools = tools,
            semanticRetrievalService = service
        )
        val model = ai.koog.prompt.llm.LLModel(
            provider = ai.koog.prompt.llm.LLMProvider.OpenAI,
            id = "test-model"
        )
        val result = orchestrator.runTurn(
            question = "constipation in pregnancy",
            patientProfile = com.clinref.app.domain.ai.PatientProfile(),
            chatHistory = emptyList(),
            executor = fakeExecutor,
            model = model,
            providerParams = null,
            streamingManager = com.clinref.app.domain.ai.StreamingManager()
        )
        // Exactly 1 Stage 1 confirmation call (2 LLM calls total including Stage 2)!
        assertEquals(1, capturedPrompts.size)
        val stage1PromptText = capturedPrompts.first().messages.joinToString("\n") { it.toString() }
        assertTrue(stage1PromptText.contains("<local_prefetch_manifest>"))
        assertTrue(stage1PromptText.contains("sectionId=H1"))
        assertTrue(stage1PromptText.contains("sectionId=H2"))
        // Per-section excerpt preserves H2 even when H1 is long!
        assertTrue(stage1PromptText.contains("UNIQUE_MARKER_XYZ"))
        assertTrue(stage1PromptText.contains("graphicId=52349"))
        assertTrue(result.topicRefs.isNotEmpty() || result.graphicRefs.isNotEmpty())
        assertTrue(result.content.contains("Psyllium"))
    }

    @Test
    fun preRunLocalPrefetchSplitsSectionDelimitersAndDropsSubsumptionStubsFromManifest() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        every { tools.getTopicTitle("2636") } returns "Management of chronic constipation"
        every { tools.searchTopics("fiber constipation") } returns SearchTopicsResponse(
            query = "fiber constipation",
            results = listOf(SearchResultTopicItem("2636", "Management of chronic constipation")),
            matchType = "multi_token"
        )
        every { tools.getTopicSectionsText("2636", listOf("H1", "H2", "H3")) } returns com.clinref.app.data.TopicSectionsResponse(
            topicId = "2636",
            topicTitle = "Management of chronic constipation",
            sectionTitles = mapOf("H1" to "Optimizing fiber", "H2" to "Subsumed child", "H3" to "Second distinct"),
            markdown = "=== Section: H1 ===\n" +
                "Parent fiber prose. ".repeat(30) +
                "\n\n=== Section: H2 ===\n(Content included in section [H1] above)\n\n" +
                "=== Section: H3 ===\nDISTINCT_SECOND_MARKER_ABC"
        )

        val fakeVec = FloatArray(768) { if (it == 0) 1f else 0f }
        val service = mockk<SemanticRetrievalService>()
        every { service.isTier1Ready } returns true
        every { service.isTier2Ready } returns true
        every { service.config } returns HybridFusionConfig()
        every { service.scoreTablesById(any(), any()) } returns emptyMap()
        coEvery { service.embedSearchVector768("fiber constipation") } returns fakeVec
        every { service.rerankTopicsAndSections(any(), any(), fakeVec) } returns LocalHybridOutcome(
            rankedTopicIds = listOf("2636"),
            topicHitsById = mapOf("2636" to VectorHit("2636", 0.85f, 1, "2636", null, 0, "medical_review", "Management of chronic constipation", "")),
            topSections = listOf(
                VectorHit("2636#H1", 0.88f, 1, "2636", "H1", 0, "medical_review", "Management of chronic constipation", "Optimizing fiber"),
                VectorHit("2636#H2", 0.86f, 1, "2636", "H2", 0, "medical_review", "Management of chronic constipation", "Subsumed child"),
                VectorHit("2636#H3", 0.84f, 1, "2636", "H3", 0, "medical_review", "Management of chronic constipation", "Second distinct")
            ),
            topTables = emptyList(),
            intents = IntentScores.EMPTY,
            triage = LocalRetrievalTriage(
                isLowConfidence = false,
                needsDrugMonograph = false,
                needsTableData = false,
                isPediatric = false,
                isPregnancyOrLactation = false,
                maxTopicSim = 0.85f,
                topMargin = 0.04f,
                prefetchedSectionCount = 3
            ),
            maxTopicSim = 0.85f
        )

        val capturedPrompts = mutableListOf<ai.koog.prompt.Prompt>()
        val capturedStage2Prompts = mutableListOf<ai.koog.prompt.Prompt>()
        val fakeExecutor = object : ai.koog.prompt.executor.model.PromptExecutor() {
            override suspend fun execute(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel,
                tools: List<ai.koog.agents.core.tools.ToolDescriptor>
            ): ai.koog.prompt.message.Message.Assistant {
                capturedPrompts.add(prompt)
                return ai.koog.prompt.message.Message.Assistant(
                    content = "Evidence retrieved.",
                    metaInfo = ai.koog.prompt.message.ResponseMetaInfo(ai.koog.utils.time.KoogClock.System.now())
                )
            }

            override fun executeStreaming(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel,
                tools: List<ai.koog.agents.core.tools.ToolDescriptor>
            ): kotlinx.coroutines.flow.Flow<ai.koog.prompt.streaming.StreamFrame> {
                capturedStage2Prompts.add(prompt)
                return kotlinx.coroutines.flow.flowOf(
                    ai.koog.prompt.streaming.StreamFrame.TextDelta("**Fiber works.**")
                )
            }

            override suspend fun moderate(
                prompt: ai.koog.prompt.Prompt,
                model: ai.koog.prompt.llm.LLModel
            ): ai.koog.prompt.dsl.ModerationResult =
                ai.koog.prompt.dsl.ModerationResult(isHarmful = false, categories = emptyMap())

            override fun close() = Unit
        }

        val orchestrator = com.clinref.app.domain.ai.ClinicalOrchestrator(
            medicalDatabaseTools = tools,
            semanticRetrievalService = service
        )
        val model = ai.koog.prompt.llm.LLModel(
            provider = ai.koog.prompt.llm.LLMProvider.OpenAI,
            id = "test-model"
        )
        orchestrator.runTurn(
            question = "fiber constipation",
            patientProfile = com.clinref.app.domain.ai.PatientProfile(),
            chatHistory = emptyList(),
            executor = fakeExecutor,
            model = model,
            providerParams = null,
            streamingManager = com.clinref.app.domain.ai.StreamingManager()
        )

        val stage1Text = capturedPrompts.first().messages.joinToString("\n") { it.toString() }
        assertTrue(stage1Text.contains("sectionId=H1"))
        assertFalse(stage1Text.contains("sectionId=H2"))
        assertFalse(stage1Text.contains("=== Section: H1 ==="))
        assertTrue(stage1Text.contains("DISTINCT_SECOND_MARKER_ABC"))

        val stage2Text = capturedStage2Prompts.first().messages.joinToString("\n") { it.toString() }
        assertTrue(stage2Text.contains("Parent fiber prose."))
        assertTrue(stage2Text.contains("DISTINCT_SECOND_MARKER_ABC"))
        assertFalse(stage2Text.contains("<local_prefetch_manifest>"))
        assertFalse(stage2Text.contains("(Content included in section [H1] above)"))
    }
}
