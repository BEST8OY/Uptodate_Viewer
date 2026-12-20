package com.clinref.app.domain.ai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.IncompleteStreamException
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import com.clinref.app.data.GraphicContentResponse
import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.OutlineGraphicItem
import com.clinref.app.data.OutlineSectionItem
import com.clinref.app.data.RelatedTopicItem
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicOverviewResponse
import com.clinref.app.data.TopicSectionsResponse
import com.clinref.app.data.local.entity.MessageEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ClinicalOrchestratorTest {

    private val json = AiJsonUtils.json
    private val medicalDatabaseTools: MedicalDatabaseTools = mockk(relaxed = true)
    private val streamingManager = StreamingManager()
    private val model = LLModel(provider = LLMProvider.OpenAI, id = "test-model")

    private class FakePromptExecutor : PromptExecutor() {
        var executeHandler: suspend (Prompt, LLModel, List<ToolDescriptor>) -> Message.Assistant = { _, _, _ ->
            Message.Assistant(content = "", metaInfo = ResponseMetaInfo(KoogClock.System.now()))
        }
        var streamingHandler: (Prompt, LLModel, List<ToolDescriptor>) -> Flow<StreamFrame> = { _, _, _ ->
            emptyFlow()
        }
        val executedPrompts = mutableListOf<Prompt>()
        val streamingPrompts = mutableListOf<Prompt>()

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
            executedPrompts.add(prompt)
            return executeHandler(prompt, model, tools)
        }

        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> {
            streamingPrompts.add(prompt)
            return streamingHandler(prompt, model, tools)
        }

        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult {
            return ModerationResult(isHarmful = false, categories = emptyMap())
        }

        override fun close() {}
    }

    private lateinit var executor: FakePromptExecutor
    private lateinit var orchestrator: ClinicalOrchestrator

    @Before
    fun setUp() {
        streamingManager.reset()
        executor = FakePromptExecutor()
        every { medicalDatabaseTools.asToolList() } returns emptyList()
        orchestrator = ClinicalOrchestrator(
            medicalDatabaseTools = medicalDatabaseTools
        )
    }

    @Test
    fun testSmallTalkReturnsDeterministicCannedReplyWithoutLlm() = runTest {
        val result = orchestrator.runTurn(
            question = "hello doctor",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals(QuestionRouter.CANNED_FALLBACK_REPLY, result.content)
        assertTrue(result.topicRefs.isEmpty())
        assertEquals(0, result.tokenUsage.totalTokens)

        // Verifies zero LLM calls were made
        assertEquals(0, executor.executedPrompts.size)
        assertEquals(0, executor.streamingPrompts.size)

        val finalState = streamingManager.agentState.value
        assertTrue(finalState is StreamingManager.AgentState.Completed)
        assertEquals(QuestionRouter.CANNED_FALLBACK_REPLY, (finalState as StreamingManager.AgentState.Completed).result)
    }

    @Test
    fun testRetrievalAndSynthesisFlow() = runTest {
        val topicId = "topic-101"
        val sectionId = "sec-dosing"
        val topicTitle = "Amoxicillin: Drug Information"
        val sectionTitle = "Dosing & Administration"
        val sectionText = "Usual oral dosage is 500 mg every 8 hours."

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = sectionText
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "call_1",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        var executeCount = 0
        executor.executeHandler = { _, _, _ ->
            executeCount++
            if (executeCount == 1) {
                // Round 1: Model requests section text
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else {
                // Round 2: Model finishes retrieval
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        val synthesisFrames = listOf(
            StreamFrame.TextDelta("Amoxicillin is prescribed at 500 mg every 8 hours."),
            StreamFrame.End(finishReason = "stop", metaInfo = meta)
        )
        executor.streamingHandler = { _, _, _ ->
            flow { synthesisFrames.forEach { emit(it) } }
        }

        val result = orchestrator.runTurn(
            question = "What is the amoxicillin dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals("Amoxicillin is prescribed at 500 mg every 8 hours.", result.content)
        assertEquals(1, result.topicRefs.size)
        assertEquals(2, executor.executedPrompts.size)
        assertEquals(1, executor.streamingPrompts.size)
    }

    @Test
    fun testZeroEvidenceRetriesOnceAndAbstainsIfStillEmpty() = runTest {
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 10
        )

        executor.executeHandler = { _, _, _ ->
            Message.Assistant(parts = emptyList(), metaInfo = meta)
        }

        val result = orchestrator.runTurn(
            question = "Tell me about condition xyz999",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals(SystemPrompt.CANONICAL_ABSTENTION, result.content)
        assertTrue(result.topicRefs.isEmpty())
        // Initial retrieval + 1 retry = 2 execute calls
        assertEquals(2, executor.executedPrompts.size)
        // Synthesis streaming never invoked because evidence is empty
        assertEquals(0, executor.streamingPrompts.size)
    }

    @Test
    fun testStage2SynthesisStreamsDirectlyWithSourceAttribution() = runTest {
        val topicId = "topic-202"
        val sectionId = "sec-dose"
        val topicTitle = "Drug Dosing Guide"
        val sectionTitle = "Adult Dosing"
        val verifiedEvidence = "Recommended adult maintenance dose is 250 mg once daily."

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = verifiedEvidence
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "c1",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 30,
            outputTokensCount = 15
        )

        var execCount = 0
        executor.executeHandler = { _, _, _ ->
            execCount++
            if (execCount == 1) {
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else {
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        val synthesisFrames = listOf(
            StreamFrame.TextDelta("Take 250 mg once daily."),
            StreamFrame.End(finishReason = "stop", metaInfo = meta)
        )
        executor.streamingHandler = { _, _, _ ->
            flow { synthesisFrames.forEach { emit(it) } }
        }

        val result = orchestrator.runTurn(
            question = "What is the adult maintenance dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals("Take 250 mg once daily.", result.content)
        assertEquals(1, result.topicRefs.size)
        assertEquals(topicId, result.topicRefs[0].topicId)
        // 1 streaming synthesis call directly (no Gate 2 revision overhead)
        assertEquals(1, executor.streamingPrompts.size)
    }

    @Test
    fun testIncompleteStreamExceptionTriggersNonStreamingFallback() = runTest {
        val topicId = "topic-fallback"
        val sectionId = "sec-fallback"
        val topicTitle = "Guideline Topic"
        val sectionTitle = "Recommended Regimen"
        val verifiedEvidence = "Recommended first-line therapy is Doxycycline 100 mg twice daily for 7 days."

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = verifiedEvidence
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "c_retrieval",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 20
        )

        var execCount = 0
        executor.executeHandler = { _, _, _ ->
            execCount++
            if (execCount == 1) {
                // Stage 1 retrieval tool call
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else if (execCount == 2) {
                // Stage 1 retrieval finish
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            } else {
                // Non-streaming fallback execution for Stage 2
                Message.Assistant(
                    content = "Doxycycline 100 mg twice daily for 7 days is recommended.",
                    metaInfo = meta
                )
            }
        }

        // Simulate streaming dropping without an End frame (IncompleteStreamException)
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Partial unfinalized text..."))
                throw IncompleteStreamException("Stream completed without receiving an End frame")
            }
        }

        val result = orchestrator.runTurn(
            question = "What is the recommended therapy?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals("Doxycycline 100 mg twice daily for 7 days is recommended.", result.content)
        assertEquals(3, executor.executedPrompts.size) // Round 1 retrieval, Round 2 retrieval finish, Non-streaming synthesis fallback
        assertEquals(1, executor.streamingPrompts.size) // 1 failed streaming attempt
    }

    @Test
    fun testCancellationExceptionDuringFallbackIsNotSwallowed() = runTest {
        val topicId = "topic-cancel"
        val sectionId = "sec-cancel"
        val topicTitle = "Guideline Topic"
        val sectionTitle = "Recommended Regimen"

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = "Clinical evidence text"
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "c_retrieval",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 20
        )

        var execCount = 0
        executor.executeHandler = { _, _, _ ->
            execCount++
            if (execCount == 1) {
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else if (execCount == 2) {
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            } else {
                throw kotlinx.coroutines.CancellationException("User cancelled synthesis turn")
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Partial text before drop"))
                throw IncompleteStreamException("Stream completed without receiving an End frame")
            }
        }

        try {
            orchestrator.runTurn(
                question = "What is the recommended therapy?",
                patientProfile = PatientProfile(),
                chatHistory = emptyList(),
                executor = executor,
                model = model,
                providerParams = null,
                streamingManager = streamingManager
            )
            org.junit.Assert.fail("Expected CancellationException to be rethrown, but it was swallowed")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("User cancelled synthesis turn", e.message)
        }
    }

    @Test
    fun testStreamEmittingOnlyThinkingTokensTriggersFallbackWhenDropped() = runTest {
        val topicId = "topic-think"
        val sectionId = "sec-think"
        val topicTitle = "Guideline Topic"
        val sectionTitle = "Recommended Regimen"
        val verifiedEvidence = "Azithromycin 500 mg daily for 3 days."

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = verifiedEvidence
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "c_retrieval",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 20
        )

        var execCount = 0
        executor.executeHandler = { _, _, _ ->
            execCount++
            if (execCount == 1) {
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else if (execCount == 2) {
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            } else {
                Message.Assistant(content = "Azithromycin 500 mg daily for 3 days.", metaInfo = meta)
            }
        }

        // Emits only reasoning tags without End frame
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("<think>Analyzing dosage parameters...</think>"))
                throw IncompleteStreamException("Stream completed without receiving an End frame")
            }
        }

        val result = orchestrator.runTurn(
            question = "What is the dosage?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals("Azithromycin 500 mg daily for 3 days.", result.content)
        assertEquals(3, executor.executedPrompts.size)
    }

    @Test
    fun testStage2BlankDraftFallsBackToAbstention() = runTest {
        val topicId = "topic-blank"
        val sectionId = "sec-b"
        val topicTitle = "Blank Topic"
        val sectionTitle = "Blank Section"

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf(sectionId to sectionTitle),
            markdown = "Some clinical text"
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns sectionTitle

        val toolCall = MessagePart.Tool.Call(
            id = "c1",
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 20,
            outputTokensCount = 10
        )

        var execCount = 0
        executor.executeHandler = { _, _, _ ->
            execCount++
            if (execCount == 1) {
                Message.Assistant(parts = listOf(toolCall), metaInfo = meta)
            } else {
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        // Simulates thinking budget exhaustion where text accumulator remains blank
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("<thought>Thinking process...</thought>"))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Any dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals(SystemPrompt.CANONICAL_ABSTENTION, result.content)
    }

    @Test
    fun testRetrievalTerminatesAtMaxRounds() = runTest {
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 20,
            outputTokensCount = 10
        )

        coEvery { medicalDatabaseTools.searchTopics(any()) } returns SearchTopicsResponse(
            query = "loop",
            results = listOf(SearchResultTopicItem(id = "t1", title = "Loop Topic"))
        )

        // Tool call returned on every turn
        val continuousToolCallMsg = Message.Assistant(
            parts = listOf(
                MessagePart.Tool.Call(id = "call_loop", tool = "searchTopics", args = """{"query":"loop"}""")
            ),
            metaInfo = meta
        )

        executor.executeHandler = { _, _, _ -> continuousToolCallMsg }

        val result = orchestrator.runTurn(
            question = "Endless retrieval query",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        // Loop terminated at MAX_RETRIEVAL_ROUNDS (10)
        assertEquals(ClinicalOrchestrator.MAX_RETRIEVAL_ROUNDS, executor.executedPrompts.size)
        assertEquals(SystemPrompt.CANONICAL_ABSTENTION, result.content)
    }

    @Test
    fun testSmallTalkMakesZeroDecisionCalls() = runTest {
        var decisionCalls = 0
        val decisionClient = DecisionClient(
            transport = DecisionTransport {
                decisionCalls++
                "{}"
            }
        )

        val result = orchestrator.runTurn(
            question = "Thanks so much!",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals(QuestionRouter.CANNED_FALLBACK_REPLY, result.content)
        assertEquals(0, decisionCalls)
        assertEquals(0, executor.executedPrompts.size)
    }

    @Test
    fun testDecisionsRerankAndAutoPrefetchLoadsSectionsAndTablesIntoSynthesis() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 15
        )

        coEvery { medicalDatabaseTools.searchTopics("sepsis dosing") } returns SearchTopicsResponse(
            query = "sepsis dosing",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Noise", title = "Differential diagnosis of fever"),
                SearchResultTopicItem(id = "Topic-Sepsis", title = "Evaluation and management of suspected sepsis")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-Sepsis") } returns TopicOverviewResponse(
            topicId = "Topic-Sepsis",
            title = "Evaluation and management of suspected sepsis",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "S1", title = "Empiric antimicrobial therapy", level = 1),
                OutlineSectionItem(id = "S2", title = "Pathogenesis", level = 1)
            ),
            graphics = listOf(
                OutlineGraphicItem(id = "G_TBL1", title = "Empiric IV Antimicrobial Dosing", isTable = true)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-Sepsis", listOf("S1")) } returns TopicSectionsResponse(
            topicId = "Topic-Sepsis",
            topicTitle = "Evaluation and management of suspected sepsis",
            sectionTitles = mapOf("S1" to "Empiric antimicrobial therapy"),
            markdown = "=== Section: S1 ===\nGive broad-spectrum empiric therapy within 1 hour."
        )
        coEvery { medicalDatabaseTools.getGraphicContent("G_TBL1") } returns GraphicContentResponse(
            graphicId = "G_TBL1",
            title = "Empiric IV Antimicrobial Dosing",
            markdown = "| Agent | Dose |\n|---|---|\n| Vancomycin | 15 mg/kg IV |"
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-Sepsis") } returns "Evaluation and management of suspected sepsis"
        every { medicalDatabaseTools.getSectionTitle("Topic-Sepsis", "S1") } returns "Empiric antimicrobial therapy"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "requires_table_data", "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.85); put("confidence", 0.9) })
                            else -> {
                                val score = if (k.contains("Topic-Sepsis") || k.contains("S1") || k.contains("G_TBL1")) 2.8 else 0.4
                                put(
                                    k,
                                    buildJsonObject {
                                        put("type", "score")
                                        put("score", score)
                                        put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                                        put("confidence", 0.9)
                                    }
                                )
                            }
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 200); put("total_tokens", 200) })
                    }
                )
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"sepsis dosing"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getTopicOverview", args = """{"topicId":"Topic-Sepsis"}""")),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Retrieval complete.")), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Give vancomycin 15 mg/kg IV within 1 hour."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Empiric vancomycin dose in sepsis?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Give vancomycin 15 mg/kg IV within 1 hour.", result.content)
        assertEquals(1, result.topicRefs.size)

        // Stage-1 LLM saw decisionRerank in searchTopics and autoPrefetched in getTopicOverview
        val round2PromptText = executor.executedPrompts[1].messages.joinToString("\n") { msg ->
            msg.parts.joinToString("\n") { it.toString() }
        }
        assertTrue(round2PromptText.contains("decisionRerank"))
        assertTrue(round2PromptText.contains("Topic-Sepsis"))

        val round3PromptText = executor.executedPrompts[2].messages.joinToString("\n") { msg ->
            msg.parts.joinToString("\n") { it.toString() }
        }
        assertTrue(round3PromptText.contains("autoPrefetched"))

        // Stage-2 synthesis prompt received both prefetched section prose AND table markdown
        val synthesisUserMsg = executor.streamingPrompts.first().messages.last().parts.joinToString("\n") { it.toString() }
        assertTrue(synthesisUserMsg.contains("within 1 hour"))
        assertTrue(synthesisUserMsg.contains("| Vancomycin | 15 mg/kg IV |"))

        // Decision token usage (2 decision calls x 200 input tokens = 400) decoupled into toolTokens
        // Stage 1: 3 * 40 = 120, Stage 2: 40 -> promptTokens = 160, toolTokens = 400
        assertEquals(160, result.tokenUsage.promptTokens)
        assertEquals(400, result.tokenUsage.toolTokens)
    }

    @Test
    fun testDecisionsRerankAndAutoPrefetchShortCircuitsRound3WhenNoDrugMonographNeeded() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 15
        )

        coEvery { medicalDatabaseTools.searchTopics("atrial fibrillation management") } returns SearchTopicsResponse(
            query = "atrial fibrillation management",
            results = listOf(
                SearchResultTopicItem(id = "Topic-AFib", title = "Atrial fibrillation: Overview of management", type = "medical")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-AFib") } returns TopicOverviewResponse(
            topicId = "Topic-AFib",
            title = "Atrial fibrillation: Overview of management",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "S1", title = "Rate control versus rhythm control", level = 1),
                OutlineSectionItem(id = "S2", title = "Anticoagulation", level = 1)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-AFib", listOf("S1")) } returns TopicSectionsResponse(
            topicId = "Topic-AFib",
            topicTitle = "Atrial fibrillation: Overview of management",
            sectionTitles = mapOf("S1" to "Rate control versus rhythm control"),
            markdown = "=== Section: S1 ===\nRate control with beta blockers or diltiazem is preferred for initial therapy."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-AFib") } returns "Atrial fibrillation: Overview of management"
        every { medicalDatabaseTools.getSectionTitle("Topic-AFib", "S1") } returns "Rate control versus rhythm control"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.95) })
                            "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.20); put("confidence", 0.90) })
                            else -> {
                                val score = if (k.contains("Topic-AFib") || k.contains("S1")) 2.9 else 0.3
                                put(
                                    k,
                                    buildJsonObject {
                                        put("type", "score")
                                        put("score", score)
                                        put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                                        put("confidence", 0.9)
                                    }
                                )
                            }
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 150); put("total_tokens", 150) })
                    }
                )
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"atrial fibrillation management"}""")),
                    metaInfo = meta
                )
                else -> error("Round 2 and 3 should have been short-circuited directly to Stage 2 by Round 1 high-confidence chaining!")
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Rate control with beta blockers is preferred."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Initial rate control in AFib?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Rate control with beta blockers is preferred.", result.content)
        // High-confidence Round 1 chaining collapsed the retrieval loop to just 1 Stage 1 round!
        assertEquals(1, executor.executedPrompts.size)
        assertEquals(1, executor.streamingPrompts.size)
        val synthesisMsg = executor.streamingPrompts.first().messages.last().parts.joinToString("\n") { it.toString() }
        assertTrue(synthesisMsg.contains("Rate control with beta blockers or diltiazem"))
    }

    @Test
    fun testDecisionsRerankAndAutoPrefetchShortCircuitsRound3WhenRound1Ambiguous() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 15
        )

        // Multiple close candidates prevent Round 1 auto-chaining
        coEvery { medicalDatabaseTools.searchTopics("atrial fibrillation management") } returns SearchTopicsResponse(
            query = "atrial fibrillation management",
            results = listOf(
                SearchResultTopicItem(id = "Topic-AFib", title = "Atrial fibrillation: Overview of management", type = "medical"),
                SearchResultTopicItem(id = "Topic-Flutter", title = "Atrial flutter: Overview of management", type = "medical")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-AFib") } returns TopicOverviewResponse(
            topicId = "Topic-AFib",
            title = "Atrial fibrillation: Overview of management",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "S1", title = "Rate control versus rhythm control", level = 1),
                OutlineSectionItem(id = "S2", title = "Anticoagulation", level = 1)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-AFib", listOf("S1")) } returns TopicSectionsResponse(
            topicId = "Topic-AFib",
            topicTitle = "Atrial fibrillation: Overview of management",
            sectionTitles = mapOf("S1" to "Rate control versus rhythm control"),
            markdown = "=== Section: S1 ===\nRate control with beta blockers or diltiazem is preferred for initial therapy."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-AFib") } returns "Atrial fibrillation: Overview of management"
        every { medicalDatabaseTools.getSectionTitle("Topic-AFib", "S1") } returns "Rate control versus rhythm control"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.95) })
                            "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.20); put("confidence", 0.90) })
                            else -> {
                                val score = when {
                                    k.contains("Topic-AFib") -> 2.2 // close to Flutter -> no Round 1 chain
                                    k.contains("Topic-Flutter") -> 2.1
                                    k.contains("S1") -> 2.9
                                    else -> 0.3
                                }
                                put(
                                    k,
                                    buildJsonObject {
                                        put("type", "score")
                                        put("score", score)
                                        put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                                        put("confidence", 0.9)
                                    }
                                )
                            }
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 150); put("total_tokens", 150) })
                    }
                )
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"atrial fibrillation management"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getTopicOverview", args = """{"topicId":"Topic-AFib"}""")),
                    metaInfo = meta
                )
                else -> error("Round 3 should have been short-circuited directly to Stage 2 by Round 2 auto-prefetch!")
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Rate control with beta blockers is preferred."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Initial rate control in AFib?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Rate control with beta blockers is preferred.", result.content)
        // Stage 1 executed 2 rounds (searchTopics and getTopicOverview), skipping Round 3!
        assertEquals(2, executor.executedPrompts.size)
        assertEquals(1, executor.streamingPrompts.size)
        val synthesisMsg = executor.streamingPrompts.first().messages.last().parts.joinToString("\n") { it.toString() }
        assertTrue(synthesisMsg.contains("Rate control with beta blockers or diltiazem"))
    }

    @Test
    fun testDecisionsFailOpenStillCompletesRetrieval() = runTest {
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 30,
            outputTokensCount = 10
        )

        coEvery { medicalDatabaseTools.searchTopics("apixaban") } returns SearchTopicsResponse(
            query = "apixaban",
            results = listOf(SearchResultTopicItem(id = "Topic-Apix", title = "Apixaban"))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-Apix", listOf("S1")) } returns TopicSectionsResponse(
            topicId = "Topic-Apix",
            topicTitle = "Apixaban",
            sectionTitles = mapOf("S1" to "Dosing"),
            markdown = "=== Section: S1 ===\nStandard dose is 5 mg twice daily."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-Apix") } returns "Apixaban"
        every { medicalDatabaseTools.getSectionTitle("Topic-Apix", "S1") } returns "Dosing"

        val failingDecisionClient = DecisionClient(
            transport = DecisionTransport { throw IllegalStateException("503 Service Unavailable") },
            failOpen = true
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"apixaban"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(
                            id = "c2",
                            tool = "getTopicSectionsText",
                            args = """{"topicId":"Topic-Apix","sectionIds":["S1"]}"""
                        )
                    ),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Done")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Standard dose is 5 mg twice daily."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Standard apixaban dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = failingDecisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true)
        )

        assertEquals("Standard dose is 5 mg twice daily.", result.content)
        assertEquals(1, result.topicRefs.size)
        assertEquals(1, failingDecisionClient.failedCalls)
    }

    @Test
    fun testChatHistoryFiltersOutErrorsAndCancelledMessages() = runTest {
        val history = listOf(
            MessageEntity(id = "m1", conversationId = "c1", role = "user", content = "First question", timestamp = 1000L),
            MessageEntity(id = "m2", conversationId = "c1", role = "assistant", content = "First answer", timestamp = 2000L),
            MessageEntity(id = "m3_user", conversationId = "c1", role = "user", content = "Failed question", timestamp = 2500L),
            MessageEntity(id = "m3", conversationId = "c1", role = "assistant", content = "An error occurred during response generation", timestamp = 3000L, isError = true),
            MessageEntity(id = "m4_user", conversationId = "c1", role = "user", content = "Cancelled question", timestamp = 3500L),
            MessageEntity(id = "m4", conversationId = "c1", role = "cancelled", content = "Cancelled generation", timestamp = 4000L)
        )

        orchestrator.runTurn(
            question = "Next clinical query",
            patientProfile = PatientProfile(),
            chatHistory = history,
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        val firstPrompt = executor.executedPrompts.firstOrNull()
        assertNotNull("Stage 1 prompt must be executed", firstPrompt)

        val historyContents = firstPrompt!!.messages.map { msg ->
            msg.parts.joinToString("\n") { it.toString() }
        }
        assertTrue("Prompt should include valid user message", historyContents.any { it.contains("First question") })
        assertTrue("Prompt should include valid assistant message", historyContents.any { it.contains("First answer") })
        assertFalse("Prompt MUST NOT include orphan user message from failed turn", historyContents.any { it.contains("Failed question") })
        assertFalse("Prompt MUST NOT include orphan user message from cancelled turn", historyContents.any { it.contains("Cancelled question") })
        assertFalse("Prompt MUST NOT include error message", historyContents.any { it.contains("An error occurred") })
        assertFalse("Prompt MUST NOT include cancelled message", historyContents.any { it.contains("Cancelled generation") })

        firstPrompt.messages.zipWithNext().forEach { (a, b) ->
            assertFalse("Prompt MUST NOT contain consecutive Message.User messages", a is Message.User && b is Message.User)
        }
    }

    @Test
    fun testToolCallWithNullOrBlankIdSynchronizesAcrossAssistantAndUserToolMessages() = runTest {
        val topicId = "100"
        val sectionId = "sec_1"
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf(sectionId)) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = "CAP",
            sectionTitles = mapOf(sectionId to "Treatment"),
            markdown = "Dose: Amoxicillin 1 g PO TID."
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns "CAP"
        every { medicalDatabaseTools.getSectionTitle(topicId, sectionId) } returns "Treatment"

        // Tool call with null id
        val blankIdToolCall = MessagePart.Tool.Call(
            id = null,
            tool = "getTopicSectionsText",
            args = """{"topicId":"$topicId","sectionIds":["$sectionId"]}"""
        )

        val meta = ResponseMetaInfo(KoogClock.System.now())
        var round2Prompt: Prompt? = null
        var executeCount = 0
        executor.executeHandler = { prompt, _, _ ->
            executeCount++
            if (executeCount == 1) {
                Message.Assistant(parts = listOf(blankIdToolCall), metaInfo = meta)
            } else {
                round2Prompt = prompt
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Amoxicillin 1 g PO TID."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        orchestrator.runTurn(
            question = "What is the dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        val capturedPrompt = round2Prompt
        assertNotNull("Round 2 prompt must be captured", capturedPrompt)
        requireNotNull(capturedPrompt)
        val assistantMsg = capturedPrompt.messages.filterIsInstance<Message.Assistant>().lastOrNull()
        val userToolMsg = capturedPrompt.messages.filterIsInstance<Message.User>().lastOrNull()

        assertNotNull("Assistant message must exist", assistantMsg)
        assertNotNull("User tool result message must exist", userToolMsg)
        requireNotNull(assistantMsg)
        requireNotNull(userToolMsg)

        val assistantToolCall = assistantMsg.parts.filterIsInstance<MessagePart.Tool.Call>().firstOrNull()
        val userToolResult = userToolMsg.parts.filterIsInstance<MessagePart.Tool.Result>().firstOrNull()

        assertNotNull("Assistant tool call must exist", assistantToolCall)
        assertNotNull("User tool result must exist", userToolResult)
        requireNotNull(assistantToolCall)
        requireNotNull(userToolResult)

        assertNotNull("Assistant tool call ID must not be null", assistantToolCall.id)
        assertTrue("Assistant tool call ID must not be blank", assistantToolCall.id.orEmpty().isNotBlank())
        assertEquals("Assistant tool call ID must match User tool result ID", assistantToolCall.id, userToolResult.id)
    }

    @Test
    fun testParallelRound1CallsWithOneAmbiguousDoesNotShortCircuit() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("apixaban") } returns SearchTopicsResponse(
            query = "apixaban",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Apix", title = "Apixaban: Drug information", type = "drug")
            )
        )
        coEvery { medicalDatabaseTools.searchTopics("warfarin") } returns SearchTopicsResponse(
            query = "warfarin",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Warf", title = "Warfarin: Drug information", type = "drug"),
                SearchResultTopicItem(id = "Topic-Coum", title = "Coumadin dosing", type = "drug")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-Apix") } returns TopicOverviewResponse(
            topicId = "Topic-Apix",
            title = "Apixaban: Drug information",
            topicType = "drug",
            sections = listOf(OutlineSectionItem(id = "S1", title = "Dosing", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-Apix", listOf("S1")) } returns TopicSectionsResponse(
            topicId = "Topic-Apix",
            topicTitle = "Apixaban: Drug information",
            sectionTitles = mapOf("S1" to "Dosing"),
            markdown = "=== Section: S1 ===\nApixaban 5 mg BID."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-Apix") } returns "Apixaban: Drug information"
        every { medicalDatabaseTools.getSectionTitle("Topic-Apix", "S1") } returns "Dosing"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.95) })
                            k.contains("Topic-Apix") || k.contains("S1") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                            k.contains("Topic-Warf") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.2); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                            k.contains("Topic-Coum") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.1); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.5); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers); put("usage", buildJsonObject { put("total_input_tokens", 100); put("total_tokens", 100) }) })
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"apixaban"}"""),
                        MessagePart.Tool.Call(id = "c2", tool = "searchTopics", args = """{"query":"warfarin"}""")
                    ),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Text("Round 2 proceeds because warfarin was ambiguous.")),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Done")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Both apixaban and warfarin compared."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Compare apixaban vs warfarin dosing",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Both apixaban and warfarin compared.", result.content)
        // Must NOT short-circuit on Round 1 because warfarin was ambiguous
        assertEquals(2, executor.executedPrompts.size)
    }

    @Test
    fun testDrugDosingQueryChainingIntoDrugTopicShortCircuits() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("apixaban renal dosing") } returns SearchTopicsResponse(
            query = "apixaban renal dosing",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Apix-Drug", title = "Apixaban: Drug information", type = "drug")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-Apix-Drug") } returns TopicOverviewResponse(
            topicId = "Topic-Apix-Drug",
            title = "Apixaban: Drug information",
            topicType = "drug",
            sections = listOf(OutlineSectionItem(id = "S_Renal", title = "Renal Impairment Dosing", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-Apix-Drug", listOf("S_Renal")) } returns TopicSectionsResponse(
            topicId = "Topic-Apix-Drug",
            topicTitle = "Apixaban: Drug information",
            sectionTitles = mapOf("S_Renal" to "Renal Impairment Dosing"),
            markdown = "=== Section: S_Renal ===\nReduce dose to 2.5 mg BID if serum creatinine >= 1.5 mg/dL."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-Apix-Drug") } returns "Apixaban: Drug information"
        every { medicalDatabaseTools.getSectionTitle("Topic-Apix-Drug", "S_Renal") } returns "Renal Impairment Dosing"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.95) })
                            k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.05); put("confidence", 0.95) })
                            k.contains("Topic-Apix-Drug") || k.contains("S_Renal") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.3); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers); put("usage", buildJsonObject { put("total_input_tokens", 100); put("total_tokens", 100) }) })
            }
        )

        executor.executeHandler = { _, _, _ ->
            Message.Assistant(
                parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"apixaban renal dosing"}""")),
                metaInfo = meta
            )
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Reduce to 2.5 mg BID."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Apixaban renal dosing?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Reduce to 2.5 mg BID.", result.content)
        // Chained directly into drug monograph, satisfies monograph requirement and short-circuits to Stage 2 in 1 round!
        assertEquals(1, executor.executedPrompts.size)
        assertEquals(1, executor.streamingPrompts.size)
    }

    @Test
    fun testTableCandidateHitChainsGraphicContentNotTopicOverview() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("ckd staging") } returns SearchTopicsResponse(
            query = "ckd staging",
            results = listOf(
                SearchResultTopicItem(id = "Table-CKD-99", title = "CKD staging criteria", type = "table")
            )
        )
        coEvery { medicalDatabaseTools.getGraphicContent("Table-CKD-99") } returns GraphicContentResponse(
            graphicId = "Table-CKD-99",
            title = "CKD staging criteria",
            markdown = "| GFR | Stage |\n| --- | --- |\n| >= 90 | G1 |"
        )
        every { medicalDatabaseTools.getTopicTitle(any()) } returns "CKD Staging"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.95) })
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.95) })
                            k.contains("Table-CKD-99") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.2); put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers); put("usage", buildJsonObject { put("total_input_tokens", 100); put("total_tokens", 100) }) })
            }
        )

        executor.executeHandler = { _, _, _ ->
            Message.Assistant(
                parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"ckd staging"}""")),
                metaInfo = meta
            )
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Stage G1 is GFR >= 90."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "CKD staging table?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Stage G1 is GFR >= 90.", result.content)
        // Must chain getGraphicContent directly, NEVER calling getTopicOverview on a table ID
        coVerify(exactly = 1) { medicalDatabaseTools.getGraphicContent("Table-CKD-99") }
        coVerify(exactly = 0) { medicalDatabaseTools.getTopicOverview("Table-CKD-99") }
        assertEquals(1, executor.executedPrompts.size)
    }

    @Test
    fun testDecisionModeOffDoesNotShortCircuitOnCalcTopic() = runTest {
        val calcTopicId = "calc-cha2ds2"
        val calcTitle = "CHA2DS2-VASc Score for AFib Stroke Risk"
        val calcText = "Total score: 2 points (moderate-high risk)."

        coEvery { medicalDatabaseTools.getTopicOverview(calcTopicId) } returns TopicOverviewResponse(
            topicId = calcTopicId,
            title = calcTitle,
            topicType = "calc",
            sections = listOf(OutlineSectionItem(id = "FULL", title = "Calculator Content", level = 1)),
            markdown = calcText
        )
        every { medicalDatabaseTools.getTopicTitle(calcTopicId) } returns calcTitle

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val calcCall = MessagePart.Tool.Call(
            id = "call_calc_1",
            tool = "getTopicOverview",
            args = """{"topicId":"$calcTopicId"}"""
        )

        var roundCount = 0
        executor.executeHandler = { _, _, _ ->
            roundCount++
            if (roundCount == 1) {
                // Round 1: Model requests calculator
                Message.Assistant(parts = listOf(calcCall), metaInfo = meta)
            } else {
                // Round 2: Under DecisionMode.OFF, model is called again and can perform drug monograph lookup or finish
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Score is 2 points."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        // Run turn with decisionClient = null (DecisionMode.OFF)
        val result = orchestrator.runTurn(
            question = "Calculate CHA2DS2-VASc and tell me apixaban dosing",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = null,
            decisionConfig = null
        )

        assertEquals("Score is 2 points.", result.content)
        // Under DecisionMode.OFF, must NOT short circuit! It must execute Round 1 and Round 2
        assertEquals(2, executor.executedPrompts.size)
        assertEquals(1, executor.streamingPrompts.size)
    }

    @Test
    fun testTier2CoWinnersChainsBothTopicsInParallelAndShortCircuits() = runTest {
        val topic1Id = "topic-diag"
        val topic1Title = "Pulmonary Embolism: Diagnostic Evaluation"
        val topic2Id = "topic-treat"
        val topic2Title = "Pulmonary Embolism: Treatment Overview"

        coEvery { medicalDatabaseTools.searchTopics("PE evaluation and treatment") } returns SearchTopicsResponse(
            query = "PE evaluation and treatment",
            results = listOf(
                SearchResultTopicItem(id = topic1Id, title = topic1Title, type = "medical"),
                SearchResultTopicItem(id = topic2Id, title = topic2Title, type = "medical")
            )
        )

        coEvery { medicalDatabaseTools.getTopicOverview(topic1Id) } returns TopicOverviewResponse(
            topicId = topic1Id,
            title = topic1Title,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-diag", title = "Diagnostic Algorithms", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicOverview(topic2Id) } returns TopicOverviewResponse(
            topicId = topic2Id,
            title = topic2Title,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-treat", title = "Anticoagulation Regimen", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(topic1Id, listOf("sec-diag")) } returns TopicSectionsResponse(
            topicId = topic1Id,
            topicTitle = topic1Title,
            sectionTitles = mapOf("sec-diag" to "Diagnostic Algorithms"),
            markdown = "CTA is the diagnostic test of choice."
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText(topic2Id, listOf("sec-treat")) } returns TopicSectionsResponse(
            topicId = topic2Id,
            topicTitle = topic2Title,
            sectionTitles = mapOf("sec-treat" to "Anticoagulation Regimen"),
            markdown = "Immediate anticoagulation with LMWH or DOAC is indicated."
        )

        every { medicalDatabaseTools.getTopicTitle(topic1Id) } returns topic1Title
        every { medicalDatabaseTools.getTopicTitle(topic2Id) } returns topic2Title
        every { medicalDatabaseTools.getSectionTitle(topic1Id, "sec-diag") } returns "Diagnostic Algorithms"
        every { medicalDatabaseTools.getSectionTitle(topic2Id, "sec-treat") } returns "Anticoagulation Regimen"

        val transport = DecisionTransport { reqJson ->
            val answers = buildJsonObject {
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })

                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                qs.keys.forEach { key ->
                    when {
                        key.contains("topic-diag") || key.contains("topic_diag") || key.contains("diag") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.95) })
                        }
                        key.contains("topic-treat") || key.contains("topic_treat") || key.contains("treat") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.85); put("confidence", 0.95) })
                        }
                        key.startsWith("sec_") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.7); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }
        val decisionClient = DecisionClient(transport)

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val searchCall = MessagePart.Tool.Call(
            id = "call_pe_search",
            tool = "searchTopics",
            args = """{"query":"PE evaluation and treatment"}"""
        )

        executor.executeHandler = { _, _, _ ->
            // Round 1: Model issues search
            Message.Assistant(parts = listOf(searchCall), metaInfo = meta)
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Diagnose with CTA; treat with DOAC."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "How to evaluate and treat acute PE?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Diagnose with CTA; treat with DOAC.", result.content)
        // Both topic 1 and topic 2 must be chained in parallel!
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topic1Id) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topic2Id) }
        // Both topics' sections must be prefetched
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topic1Id, listOf("sec-diag")) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topic2Id, listOf("sec-treat")) }
        // And short-circuits directly to Stage 2 (only 1 retrieval round executed by Primary LLM!)
        assertEquals(1, executor.executedPrompts.size)
        assertEquals(2, result.topicRefs.size)
    }

    @Test
    fun testTier2CoWinnersWithMedicalAndDrugMonographSatisfiesDrugRequirement() = runTest {
        val topicMedId = "topic-afib-med"
        val topicMedTitle = "Atrial Fibrillation: Anticoagulation Overview"
        val topicDrugId = "topic-apixaban-drug"
        val topicDrugTitle = "Apixaban: Drug Information"

        coEvery { medicalDatabaseTools.searchTopics("afib apixaban") } returns SearchTopicsResponse(
            query = "afib apixaban",
            results = listOf(
                SearchResultTopicItem(id = topicMedId, title = topicMedTitle, type = "medical"),
                SearchResultTopicItem(id = topicDrugId, title = topicDrugTitle, type = "drug")
            )
        )

        coEvery { medicalDatabaseTools.getTopicOverview(topicMedId) } returns TopicOverviewResponse(
            topicId = topicMedId,
            title = topicMedTitle,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-afib-risk", title = "Risk Stratification", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicOverview(topicDrugId) } returns TopicOverviewResponse(
            topicId = topicDrugId,
            title = topicDrugTitle,
            topicType = "drug",
            sections = listOf(OutlineSectionItem(id = "sec-apix-dose", title = "Dosing in AFib", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicMedId, listOf("sec-afib-risk")) } returns TopicSectionsResponse(
            topicId = topicMedId,
            topicTitle = topicMedTitle,
            sectionTitles = mapOf("sec-afib-risk" to "Risk Stratification"),
            markdown = "Oral anticoagulation is recommended for CHA2DS2-VASc >= 2."
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicDrugId, listOf("sec-apix-dose")) } returns TopicSectionsResponse(
            topicId = topicDrugId,
            topicTitle = topicDrugTitle,
            sectionTitles = mapOf("sec-apix-dose" to "Dosing in AFib"),
            markdown = "Apixaban standard dose is 5 mg twice daily; 2.5 mg twice daily if dose reduction criteria met."
        )

        every { medicalDatabaseTools.getTopicTitle(topicMedId) } returns topicMedTitle
        every { medicalDatabaseTools.getTopicTitle(topicDrugId) } returns topicDrugTitle
        every { medicalDatabaseTools.getSectionTitle(topicMedId, "sec-afib-risk") } returns "Risk Stratification"
        every { medicalDatabaseTools.getSectionTitle(topicDrugId, "sec-apix-dose") } returns "Dosing in AFib"

        val transport = DecisionTransport { reqJson ->
            val answers = buildJsonObject {
                // Initial search says drug monograph needed
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.85); put("confidence", 0.9) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })

                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                qs.keys.forEach { key ->
                    when {
                        key.contains("afib") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.85); put("confidence", 0.95) })
                        }
                        key.contains("apixaban") || key.contains("apix") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.70); put("confidence", 0.95) })
                        }
                        key.startsWith("sec_") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }
        val decisionClient = DecisionClient(transport)

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val searchCall = MessagePart.Tool.Call(
            id = "call_afib_search",
            tool = "searchTopics",
            args = """{"query":"afib apixaban"}"""
        )

        executor.executeHandler = { _, _, _ ->
            Message.Assistant(parts = listOf(searchCall), metaInfo = meta)
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Apixaban 5 mg twice daily is recommended for AFib."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Apixaban dosing in AFib?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Apixaban 5 mg twice daily is recommended for AFib.", result.content)
        // Both topic 1 (medical) and topic 2 (drug) chained in parallel
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topicMedId) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topicDrugId) }
        // Because topic 2 is a drug monograph, effectiveDrugNeeded becomes false and short-circuits directly in Round 1!
        assertEquals(1, executor.executedPrompts.size)
    }

    @Test
    fun testUnknownDrugQueryProvidesPrefetchedPreviewWhenDrugMonographNeeded() = runTest {
        val capTopicId = "topic-cap-outpatient"
        val capTitle = "Community-Acquired Pneumonia: Outpatient Treatment"
        val capRegimenText = "For outpatient empiric therapy of CAP without comorbidities, amoxicillin 1 g orally three times daily is recommended."

        coEvery { medicalDatabaseTools.searchTopics("community acquired pneumonia treatment") } returns SearchTopicsResponse(
            query = "community acquired pneumonia treatment",
            results = listOf(
                SearchResultTopicItem(id = capTopicId, title = capTitle, type = "medical")
            )
        )

        coEvery { medicalDatabaseTools.getTopicOverview(capTopicId) } returns TopicOverviewResponse(
            topicId = capTopicId,
            title = capTitle,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-cap-regimen", title = "Empiric Outpatient Regimens", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(capTopicId, listOf("sec-cap-regimen")) } returns TopicSectionsResponse(
            topicId = capTopicId,
            topicTitle = capTitle,
            sectionTitles = mapOf("sec-cap-regimen" to "Empiric Outpatient Regimens"),
            markdown = capRegimenText
        )

        every { medicalDatabaseTools.getTopicTitle(capTopicId) } returns capTitle
        every { medicalDatabaseTools.getSectionTitle(capTopicId, "sec-cap-regimen") } returns "Empiric Outpatient Regimens"

        val transport = DecisionTransport { reqJson ->
            val answers = buildJsonObject {
                // Dosing question without naming the drug -> requires_drug_monograph is true
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.95) })
                put("needs_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.95) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })

                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                qs.keys.forEach { key ->
                    when {
                        key.contains("cap") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.85); put("confidence", 0.95) })
                        }
                        key.startsWith("sec_") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }
        val decisionClient = DecisionClient(transport)

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val searchCall = MessagePart.Tool.Call(
            id = "call_cap_search",
            tool = "searchTopics",
            args = """{"query":"community acquired pneumonia treatment"}"""
        )

        var roundCount = 0
        var receivedPreviewInRound2: String? = null
        var lastToolResultJson: String? = null
        executor.executeHandler = { prompt, _, _ ->
            roundCount++
            if (roundCount == 1) {
                // Round 1: Model searches CAP
                Message.Assistant(parts = listOf(searchCall), metaInfo = meta)
            } else {
                // Round 2: Model receives tool result containing prefetchedPreview
                val userToolMsg = prompt.messages.lastOrNull { it is Message.User } as? Message.User
                val toolResultPart = userToolMsg?.parts?.filterIsInstance<MessagePart.Tool.Result>()?.firstOrNull()
                val toolResultJson = toolResultPart?.output.orEmpty()
                lastToolResultJson = toolResultJson
                if (toolResultJson.contains("prefetchedPreview")) {
                    val parsed = json.parseToJsonElement(toolResultJson).jsonObject
                    receivedPreviewInRound2 = parsed["decisionRerank"]?.jsonObject?.get("prefetchedPreview")?.jsonPrimitive?.contentOrNull
                }
                // Model finishes
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Amoxicillin 1 g three times daily is recommended."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "First-line antibiotic and renal dosing for CAP?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Amoxicillin 1 g three times daily is recommended.", result.content)
        // Must NOT short circuit because effectiveDrugNeeded is true!
        assertEquals(2, executor.executedPrompts.size)
        // Must provide prefetchedPreview in Round 2 so Primary LLM knows which antibiotic UpToDate recommended
        assertNotNull(receivedPreviewInRound2)
        assertTrue(receivedPreviewInRound2!!.contains("amoxicillin 1 g orally three times daily"))
        // Must NOT serialize prefetchedSectionsMarkdown to prevent duplicating the 2,500 chars in JSON
        val parsedOverview = json.parseToJsonElement(lastToolResultJson!!).jsonObject
        assertNull(parsedOverview["decisionRerank"]?.jsonObject?.get("prefetchedSectionsMarkdown"))
    }

    @Test
    fun testTier2CoWinnersWithDrugFailingPrefetchDoesNotSatisfyDrugRequirement() = runTest {
        val topicMedId = "topic-afib-mgmt"
        val topicMedTitle = "Atrial Fibrillation Management"
        val topicDrugId = "topic-apixaban-drug"
        val topicDrugTitle = "Apixaban: Drug Information"

        coEvery { medicalDatabaseTools.searchTopics("afib apixaban") } returns SearchTopicsResponse(
            query = "afib apixaban",
            results = listOf(
                SearchResultTopicItem(id = topicMedId, title = topicMedTitle, type = "medical"),
                SearchResultTopicItem(id = topicDrugId, title = topicDrugTitle, type = "drug")
            )
        )

        coEvery { medicalDatabaseTools.getTopicOverview(topicMedId) } returns TopicOverviewResponse(
            topicId = topicMedId,
            title = topicMedTitle,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-afib-1", title = "Rate Control", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicOverview(topicDrugId) } returns TopicOverviewResponse(
            topicId = topicDrugId,
            title = topicDrugTitle,
            topicType = "drug",
            sections = listOf(OutlineSectionItem(id = "sec-drug-1", title = "Dosing", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(topicMedId, listOf("sec-afib-1")) } returns TopicSectionsResponse(
            topicId = topicMedId,
            topicTitle = topicMedTitle,
            sectionTitles = mapOf("sec-afib-1" to "Rate Control"),
            markdown = "Rate control is first line."
        )

        // Drug topic sections fail/return blank, so didPrefetch is false for drug candidate
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicDrugId, listOf("sec-drug-1")) } returns TopicSectionsResponse(
            topicId = topicDrugId,
            topicTitle = topicDrugTitle,
            sectionTitles = mapOf("sec-drug-1" to "Dosing"),
            markdown = ""
        )

        every { medicalDatabaseTools.getTopicTitle(topicMedId) } returns topicMedTitle
        every { medicalDatabaseTools.getTopicTitle(topicDrugId) } returns topicDrugTitle
        every { medicalDatabaseTools.getSectionTitle(topicMedId, "sec-afib-1") } returns "Rate Control"
        every { medicalDatabaseTools.getSectionTitle(topicDrugId, "sec-drug-1") } returns "Dosing"

        val transport = DecisionTransport { reqJson ->
            val answers = buildJsonObject {
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.95) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })

                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                qs.keys.forEach { key ->
                    when {
                        key.contains("afib") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.85); put("confidence", 0.95) })
                        }
                        key.contains("apixaban") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.75); put("confidence", 0.95) })
                        }
                        key.startsWith("sec_") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }
        val decisionClient = DecisionClient(transport)

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val searchCall = MessagePart.Tool.Call(
            id = "call_afib_search",
            tool = "searchTopics",
            args = """{"query":"afib apixaban"}"""
        )

        var roundCount = 0
        executor.executeHandler = { prompt, _, _ ->
            roundCount++
            if (roundCount == 1) {
                Message.Assistant(parts = listOf(searchCall), metaInfo = meta)
            } else {
                // Round 2
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Apixaban 5 mg twice daily."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Apixaban dosing in AFib?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Apixaban 5 mg twice daily.", result.content)
        // Both topic 1 (medical) and topic 2 (drug) were chained
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topicMedId) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(topicDrugId) }
        // Because drug prefetch failed, anyDrugSatisfied is false -> must NOT short circuit!
        assertEquals(2, executor.executedPrompts.size)
    }

    @Test
    fun testOptionADominantRelatedTopicBlocksShortCircuitAndAllowsPrimaryLlmToInspectIt() = runTest {
        val genTopicId = "topic-afib-gen"
        val genTitle = "Atrial Fibrillation: Rate Control in Adults"
        val pregTopicId = "topic-afib-preg"
        val pregTitle = "Management of Atrial Fibrillation During Pregnancy"

        coEvery { medicalDatabaseTools.searchTopics("afib pregnancy") } returns SearchTopicsResponse(
            query = "afib pregnancy",
            results = listOf(
                SearchResultTopicItem(id = genTopicId, title = genTitle, type = "medical")
            )
        )

        // General topic overview has a section scoring 1.9, but related topic scoring 2.9
        coEvery { medicalDatabaseTools.getTopicOverview(genTopicId) } returns TopicOverviewResponse(
            topicId = genTopicId,
            title = genTitle,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-gen-1", title = "Adult Rate Control", level = 1)),
            relatedTopics = listOf(RelatedTopicItem(id = pregTopicId, title = pregTitle))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(genTopicId, listOf("sec-gen-1")) } returns TopicSectionsResponse(
            topicId = genTopicId,
            topicTitle = genTitle,
            sectionTitles = mapOf("sec-gen-1" to "Adult Rate Control"),
            markdown = "Standard rate control in non-pregnant adults."
        )

        // Pregnancy topic overview has specialized section scoring 2.9
        coEvery { medicalDatabaseTools.getTopicOverview(pregTopicId) } returns TopicOverviewResponse(
            topicId = pregTopicId,
            title = pregTitle,
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "sec-preg-1", title = "Rate Control During Pregnancy", level = 1))
        )

        coEvery { medicalDatabaseTools.getTopicSectionsText(pregTopicId, listOf("sec-preg-1")) } returns TopicSectionsResponse(
            topicId = pregTopicId,
            topicTitle = pregTitle,
            sectionTitles = mapOf("sec-preg-1" to "Rate Control During Pregnancy"),
            markdown = "Metoprolol or digoxin are preferred for rate control during pregnancy."
        )

        every { medicalDatabaseTools.getTopicTitle(genTopicId) } returns genTitle
        every { medicalDatabaseTools.getTopicTitle(pregTopicId) } returns pregTitle
        every { medicalDatabaseTools.getSectionTitle(genTopicId, "sec-gen-1") } returns "Adult Rate Control"
        every { medicalDatabaseTools.getSectionTitle(pregTopicId, "sec-preg-1") } returns "Rate Control During Pregnancy"

        val transport = DecisionTransport { reqJson ->
            val answers = buildJsonObject {
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.95) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })

                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                qs.keys.forEach { key ->
                    when {
                        key.contains("afib_gen") || key.contains("topic-afib-gen") || key == "cand_1" -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.85); put("confidence", 0.95) })
                        }
                        key.contains("sec-gen-1") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 1.9); put("confidence", 0.9) })
                        }
                        key.contains("rel_") || key.contains("afib_preg") || key.contains("topic-afib-preg") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.95) })
                        }
                        key.contains("sec-preg-1") -> {
                            put(key, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.95) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }
        val decisionClient = DecisionClient(transport)

        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 50,
            outputTokensCount = 20
        )

        val searchCall = MessagePart.Tool.Call(
            id = "call_search_preg",
            tool = "searchTopics",
            args = """{"query":"afib pregnancy"}"""
        )
        val overviewCallPreg = MessagePart.Tool.Call(
            id = "call_overview_preg",
            tool = "getTopicOverview",
            args = """{"topicId":"$pregTopicId"}"""
        )

        var roundCount = 0
        var receivedNeedsRelatedTopicInRound2 = false
        executor.executeHandler = { prompt, _, _ ->
            roundCount++
            if (roundCount == 1) {
                // Round 1: Model searches
                Message.Assistant(parts = listOf(searchCall), metaInfo = meta)
            } else {
                // Round 2: Model receives tool result indicating dedicated related topic needed
                val userToolMsg = prompt.messages.lastOrNull { it is Message.User } as? Message.User
                val toolResultPart = userToolMsg?.parts?.filterIsInstance<MessagePart.Tool.Result>()?.firstOrNull()
                val toolResultJson = toolResultPart?.output.orEmpty()
                if (toolResultJson.contains("needsRelatedTopic")) {
                    val parsed = json.parseToJsonElement(toolResultJson).jsonObject
                    receivedNeedsRelatedTopicInRound2 = parsed["decisionRerank"]?.jsonObject?.get("needsRelatedTopic")?.jsonPrimitive?.contentOrNull == "true"
                }
                // Model calls getTopicOverview for the specialized pregnancy topic
                Message.Assistant(parts = listOf(overviewCallPreg), metaInfo = meta)
            }
        }

        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Metoprolol is preferred for AFib rate control in pregnancy."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "What is preferred for AFib rate control during pregnancy?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Metoprolol is preferred for AFib rate control in pregnancy.", result.content)
        // General topic was chained in Round 1
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(genTopicId) }
        // Because specialized related topic scored 2.9 > 1.9, short-circuit was blocked in Round 1!
        assertTrue("Round 2 must receive needsRelatedTopic=true hint", receivedNeedsRelatedTopicInRound2)
        // Primary LLM opened the specialized topic in Round 2
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview(pregTopicId) }
        // Specialized topic's sections were auto-prefetched
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(pregTopicId, listOf("sec-preg-1")) }
        // After Round 2, all required topics were inspected, so it short-circuited to Stage 2 (exactly 2 rounds)
        assertEquals(2, executor.executedPrompts.size)
    }

    @Test
    fun testRerankModeUsesRerankPromptAndCapsRounds() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("loop query") } returns SearchTopicsResponse(
            query = "loop query",
            results = listOf(
                SearchResultTopicItem(id = "T1", title = "Topic 1"),
                SearchResultTopicItem(id = "T2", title = "Topic 2")
            )
        )

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" || k == "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            else ->
                                // Close scores prevent Round 1 chaining
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.8) })
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 50) })
                    }
                )
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            Message.Assistant(
                parts = listOf(MessagePart.Tool.Call(id = "s_$step", tool = "searchTopics", args = """{"query":"loop query"}""")),
                metaInfo = meta
            )
        }

        val result = orchestrator.runTurn(
            question = "Complex query",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        // Uses Rerank-specific system prompt
        val firstPromptText = executor.executedPrompts.first().messages.first().parts.joinToString("\n") { it.toString() }
        assertTrue(firstPromptText.contains("Reranked Retrieval Mode"))
        // Caps Stage 1 rounds at MAX_RERANK_RETRIEVAL_ROUNDS (7)
        assertEquals(ClinicalOrchestrator.MAX_RERANK_RETRIEVAL_ROUNDS, executor.executedPrompts.size)
        assertEquals(SystemPrompt.CANONICAL_ABSTENTION, result.content)
    }

    @Test
    fun testRound3GetTopicOverviewAutoPrefetchesWithinTopicBudget() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("ambiguous query") } returns SearchTopicsResponse(
            query = "ambiguous query",
            results = listOf(
                SearchResultTopicItem(id = "T1", title = "Topic 1"),
                SearchResultTopicItem(id = "T2", title = "Topic 2")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T3") } returns TopicOverviewResponse(
            topicId = "T3",
            title = "Topic 3",
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "S3", title = "Management", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T3", listOf("S3")) } returns TopicSectionsResponse(
            topicId = "T3",
            topicTitle = "Topic 3",
            sectionTitles = mapOf("S3" to "Management"),
            markdown = "=== Section: S3 ===\nRound 3 prefetched content."
        )
        every { medicalDatabaseTools.getTopicTitle("T3") } returns "Topic 3"
        every { medicalDatabaseTools.getSectionTitle("T3", "S3") } returns "Management"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" || k == "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            k == "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.9); put("confidence", 0.9) })
                            k.contains("S3") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.8) })
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 50) })
                    }
                )
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1, 2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "s_$step", tool = "searchTopics", args = """{"query":"ambiguous query"}""")),
                    metaInfo = meta
                )
                else -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "ov_3", tool = "getTopicOverview", args = """{"topicId":"T3"}""")),
                    metaInfo = meta
                )
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Synthesized from Round 3 prefetch."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Multi-step query",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        // Round 3 getTopicOverview within topic budget auto-prefetched and short-circuited cleanly
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("T3", listOf("S3")) }
        assertEquals(3, executor.executedPrompts.size)
        assertEquals("Synthesized from Round 3 prefetch.", result.content)
    }

    @Test
    fun testPerTurnPrefetchBudgetCapsTopicsAndPopulatesDigestPreview() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        val topics = (1..4).map { idx -> "T$idx" to "Topic $idx" }
        coEvery { medicalDatabaseTools.searchTopics("multi a") } returns SearchTopicsResponse(
            query = "multi a",
            results = listOf(
                SearchResultTopicItem("T1", "Topic 1"),
                SearchResultTopicItem("T2", "Topic 2")
            )
        )
        coEvery { medicalDatabaseTools.searchTopics("multi b") } returns SearchTopicsResponse(
            query = "multi b",
            results = listOf(
                SearchResultTopicItem("T3", "Topic 3"),
                SearchResultTopicItem("T4", "Topic 4")
            )
        )
        topics.forEach { (tid, title) ->
            coEvery { medicalDatabaseTools.getTopicOverview(tid) } returns TopicOverviewResponse(
                topicId = tid,
                title = title,
                topicType = "medical",
                sections = listOf(OutlineSectionItem("S_$tid", "Management $tid", level = 1))
            )
            coEvery { medicalDatabaseTools.getTopicSectionsText(tid, listOf("S_$tid")) } returns TopicSectionsResponse(
                topicId = tid,
                topicTitle = title,
                sectionTitles = mapOf("S_$tid" to "Management $tid"),
                markdown = "=== Section: S_$tid ===\nClinical content for $title."
            )
            every { medicalDatabaseTools.getTopicTitle(tid) } returns title
            every { medicalDatabaseTools.getSectionTitle(tid, "S_$tid") } returns "Management $tid"
        }

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "needs_drug_monograph", "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 50) })
                    }
                )
            }
        )

        var step = 0
        var round2SearchResults: List<String> = emptyList()
        executor.executeHandler = { prompt, _, _ ->
            step++
            if (step == 1) {
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"multi a"}"""),
                        MessagePart.Tool.Call(id = "c2", tool = "searchTopics", args = """{"query":"multi b"}""")
                    ),
                    metaInfo = meta
                )
            } else {
                val userToolMsg = prompt.messages.lastOrNull { it is Message.User } as? Message.User
                round2SearchResults = userToolMsg?.parts?.filterIsInstance<MessagePart.Tool.Result>()?.map { it.output }.orEmpty()
                Message.Assistant(parts = emptyList(), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Synthesized within turn budget."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Multi-topic query",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(
                enableRetrievalRerank = true,
                autoPrefetch = true,
                maxPrefetchedTopicsPerTurn = 2
            )
        )

        assertEquals("Synthesized within turn budget.", result.content)
        // With maxPrefetchedTopicsPerTurn = 2, only 2 of the 4 chained topics may auto-prefetch
        assertEquals(2, result.topicRefs.size)
        // Since the 2nd search had a blocked candidate, Stage 1 fell into Round 2 and provided prefetchedPreview digest for the prefetched search
        assertEquals(2, executor.executedPrompts.size)
        val previews = round2SearchResults.mapNotNull { resJson ->
            json.parseToJsonElement(resJson).jsonObject["decisionRerank"]?.jsonObject?.get("prefetchedPreview")?.jsonPrimitive?.contentOrNull
        }
        assertTrue("Prefetched search should include compact digest preview even when drug monograph is not needed", previews.isNotEmpty())
    }

    @Test
    fun testRerankSearchScores25PoolPromotesDeepHitAndReturnsTop8Results() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        val candidates25 = (1..25).map { idx ->
            SearchResultTopicItem(id = "T_$idx", title = "Candidate $idx", type = "medical")
        }
        coEvery { medicalDatabaseTools.searchTopics("hypertension pregnancy", 25) } returns SearchTopicsResponse(
            query = "hypertension pregnancy",
            results = candidates25,
            message = "Success"
        )

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" || k == "requires_table_data" || k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            k == "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            k.endsWith("_T_12") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.2); put("confidence", 0.95) })
                            k.endsWith("_T_15") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.1); put("confidence", 0.9) })
                            k.startsWith("sec_") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.8); put("confidence", 0.8) })
                        }
                    }
                }
                json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("answers", answers)
                        put("usage", buildJsonObject { put("total_input_tokens", 120) })
                    }
                )
            }
        )

        coEvery { medicalDatabaseTools.getTopicOverview("T_12") } returns TopicOverviewResponse(
            topicId = "T_12",
            title = "Candidate 12",
            topicType = "medical",
            sections = listOf(OutlineSectionItem("S12", "Pregnancy", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_12", listOf("S12")) } returns TopicSectionsResponse(
            topicId = "T_12",
            topicTitle = "Candidate 12",
            sectionTitles = mapOf("S12" to "Pregnancy"),
            markdown = "Labetalol or nifedipine."
        )
        every { medicalDatabaseTools.getTopicTitle("T_12") } returns "Candidate 12"
        every { medicalDatabaseTools.getSectionTitle("T_12", "S12") } returns "Pregnancy"

        var step = 0
        var round2SearchJson = ""
        executor.executeHandler = { prompt, _, _ ->
            step++
            if (step == 1) {
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "s1", tool = "searchTopics", args = """{"query":"hypertension pregnancy"}""")),
                    metaInfo = meta
                )
            } else {
                val userToolMsg = prompt.messages.lastOrNull { it is Message.User } as? Message.User
                round2SearchJson = userToolMsg?.parts?.filterIsInstance<MessagePart.Tool.Result>()?.firstOrNull()?.output.orEmpty()
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "ov1", tool = "getTopicOverview", args = """{"topicId":"T_12"}""")),
                    metaInfo = meta
                )
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Use labetalol."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Hypertension in pregnancy?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Use labetalol.", result.content)
        val parsedSearch = json.decodeFromString<SearchTopicsResponse>(round2SearchJson)
        assertEquals(8, parsedSearch.results.size)
        assertEquals(listOf("T_12", "T_15"), parsedSearch.results.take(2).map { it.id })
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("T_12", listOf("S12")) }
        assertEquals(2, executor.executedPrompts.size)
    }

    @Test
    fun testRound2DoesNotPrematurelyShortCircuitWhenRound1FlaggedDrugMonograph() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("cap treatment") } returns SearchTopicsResponse(
            query = "cap treatment",
            results = listOf(SearchResultTopicItem("T_CAP", "CAP treatment", type = "medical"))
        )
        coEvery { medicalDatabaseTools.searchTopics("renal") } returns SearchTopicsResponse(
            query = "renal",
            results = listOf(
                SearchResultTopicItem("T_RenalA", "Renal A", type = "medical"),
                SearchResultTopicItem("T_RenalB", "Renal B", type = "medical")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T_CAP") } returns TopicOverviewResponse(
            topicId = "T_CAP", title = "CAP treatment", topicType = "medical",
            sections = listOf(OutlineSectionItem("S_CAP", "Empiric therapy", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_CAP", listOf("S_CAP")) } returns TopicSectionsResponse(
            topicId = "T_CAP", topicTitle = "CAP treatment",
            sectionTitles = mapOf("S_CAP" to "Empiric therapy"), markdown = "Use amoxicillin."
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T_RenalA") } returns TopicOverviewResponse(
            topicId = "T_RenalA", title = "Renal A", topicType = "medical",
            sections = listOf(OutlineSectionItem("S_RA", "Overview", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_RenalA", listOf("S_RA")) } returns TopicSectionsResponse(
            topicId = "T_RenalA", topicTitle = "Renal A",
            sectionTitles = mapOf("S_RA" to "Overview"), markdown = "Check CrCl."
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T_Amox") } returns TopicOverviewResponse(
            topicId = "T_Amox", title = "Amoxicillin: Drug information", topicType = "drug",
            sections = listOf(OutlineSectionItem("S_Amox", "Renal dosing", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_Amox", listOf("S_Amox")) } returns TopicSectionsResponse(
            topicId = "T_Amox", topicTitle = "Amoxicillin: Drug information",
            sectionTitles = mapOf("S_Amox" to "Renal dosing"), markdown = "500 mg q12h if CrCl < 30."
        )
        every { medicalDatabaseTools.getTopicTitle(any()) } answers { firstArg() }
        every { medicalDatabaseTools.getSectionTitle(any(), any()) } answers { secondArg() }

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val root = json.parseToJsonElement(reqJson).jsonObject
                val inputStr = root["input"].toString()
                val qs = root["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", if (inputStr.contains("CAP")) 0.9 else 0.1); put("confidence", 0.9) })
                            k == "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            k == "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            k.contains("T_CAP") || k.contains("S_CAP") || k.contains("S_RA") || k.contains("S_Amox") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.8) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 50) })
                })
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"cap treatment"}"""),
                        MessagePart.Tool.Call(id = "c2", tool = "searchTopics", args = """{"query":"renal"}""")
                    ),
                    metaInfo = meta
                )
                // Round 2 opens T_RenalA (not a drug monograph) -> must NOT prematurely short-circuit!
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c3", tool = "getTopicOverview", args = """{"topicId":"T_RenalA"}""")),
                    metaInfo = meta
                )
                // Round 3 opens the needed drug monograph T_Amox -> now satisfies pendingDrugMonograph and short-circuits!
                else -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c4", tool = "getTopicOverview", args = """{"topicId":"T_Amox"}""")),
                    metaInfo = meta
                )
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("500 mg q12h."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "CAP dosing in CrCl 20?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("500 mg q12h.", result.content)
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("T_Amox", listOf("S_Amox")) }
        assertEquals(3, executor.executedPrompts.size)
    }

    @Test
    fun testRequiresTableDataRelaxesThresholdOnlyForTopicsFromThatSearch() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("staging criteria") } returns SearchTopicsResponse(
            query = "staging criteria",
            results = listOf(
                SearchResultTopicItem("T_A1", "Staging A1"),
                SearchResultTopicItem("T_A2", "Staging A2")
            )
        )
        coEvery { medicalDatabaseTools.searchTopics("background") } returns SearchTopicsResponse(
            query = "background",
            results = listOf(
                SearchResultTopicItem("T_B1", "Background B1"),
                SearchResultTopicItem("T_B2", "Background B2")
            )
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T_A1") } returns TopicOverviewResponse(
            topicId = "T_A1", title = "Staging A1", topicType = "medical",
            sections = listOf(OutlineSectionItem("S_A1", "Criteria", level = 1)),
            graphics = listOf(OutlineGraphicItem("G_A1", "Staging Table", isTable = true))
        )
        coEvery { medicalDatabaseTools.getTopicOverview("T_B1") } returns TopicOverviewResponse(
            topicId = "T_B1", title = "Background B1", topicType = "medical",
            sections = listOf(OutlineSectionItem("S_B1", "Overview", level = 1)),
            graphics = listOf(OutlineGraphicItem("G_B1", "Minor Table", isTable = true))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_A1", listOf("S_A1")) } returns TopicSectionsResponse(
            topicId = "T_A1", topicTitle = "Staging A1",
            sectionTitles = mapOf("S_A1" to "Criteria"), markdown = "Criteria text."
        )
        coEvery { medicalDatabaseTools.getGraphicContent("G_A1") } returns GraphicContentResponse(
            graphicId = "G_A1", title = "Staging Table", markdown = "| Stage | GFR |"
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("T_B1", listOf("S_B1")) } returns TopicSectionsResponse(
            topicId = "T_B1", topicTitle = "Background B1",
            sectionTitles = mapOf("S_B1" to "Overview"), markdown = "Background text."
        )
        every { medicalDatabaseTools.getTopicTitle(any()) } answers { firstArg() }
        every { medicalDatabaseTools.getSectionTitle(any(), any()) } answers { secondArg() }

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val root = json.parseToJsonElement(reqJson).jsonObject
                val inputStr = root["input"].toString()
                val qs = root["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "requires_table_data" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", if (inputStr.contains("staging criteria")) 0.9 else 0.1); put("confidence", 0.9) })
                            k == "requires_drug_monograph" || k == "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            k == "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            k.startsWith("gfx_") ->
                                // Both tables score 1.5: passes relaxed 1.4 for T_A1, fails normal 1.7 for T_B1!
                                put(k, buildJsonObject { put("type", "score"); put("score", 1.5); put("confidence", 0.9) })
                            k.startsWith("sec_") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.8); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.8) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 50) })
                })
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            if (step == 1) {
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(id = "s1", tool = "searchTopics", args = """{"query":"staging criteria"}"""),
                        MessagePart.Tool.Call(id = "s2", tool = "searchTopics", args = """{"query":"background"}""")
                    ),
                    metaInfo = meta
                )
            } else {
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Tool.Call(id = "ovA", tool = "getTopicOverview", args = """{"topicId":"T_A1"}"""),
                        MessagePart.Tool.Call(id = "ovB", tool = "getTopicOverview", args = """{"topicId":"T_B1"}""")
                    ),
                    metaInfo = meta
                )
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Stage criteria."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Staging criteria and background?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Stage criteria.", result.content)
        coVerify(exactly = 1) { medicalDatabaseTools.getGraphicContent("G_A1") }
        coVerify(exactly = 0) { medicalDatabaseTools.getGraphicContent("G_B1") }
    }

    @Test
    fun `searchTopics in rerank mode expands candidate pool using refine_with suggestions`() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 40,
            outputTokensCount = 15
        )

        coEvery { medicalDatabaseTools.searchTopics("asthma", 25) } returns SearchTopicsResponse(
            query = "asthma",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Overview", title = "An overview of asthma management")
            ),
            refine_with = listOf("asthma exacerbation"),
            matchType = "exact"
        )
        coEvery { medicalDatabaseTools.searchTopics("asthma exacerbation", 6) } returns SearchTopicsResponse(
            query = "asthma exacerbation",
            results = listOf(
                SearchResultTopicItem(id = "Topic-Exac", title = "Acute exacerbations of asthma in adults")
            ),
            matchType = "exact"
        )
        coEvery { medicalDatabaseTools.getTopicOverview("Topic-Exac") } returns TopicOverviewResponse(
            topicId = "Topic-Exac",
            title = "Acute exacerbations of asthma in adults",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "S_EX1", title = "Initial pharmacotherapy", level = 1)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("Topic-Exac", listOf("S_EX1")) } returns TopicSectionsResponse(
            topicId = "Topic-Exac",
            topicTitle = "Acute exacerbations of asthma in adults",
            sectionTitles = mapOf("S_EX1" to "Initial pharmacotherapy"),
            markdown = "=== Section: S_EX1 ===\nAdminister inhaled SABA plus systemic glucocorticoids."
        )
        every { medicalDatabaseTools.getTopicTitle("Topic-Exac") } returns "Acute exacerbations of asthma in adults"
        every { medicalDatabaseTools.getSectionTitle("Topic-Exac", "S_EX1") } returns "Initial pharmacotherapy"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "requires_table_data", "needs_drug_monograph", "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.2); put("confidence", 0.9) })
                            else -> {
                                val score = if (k.contains("Topic-Exac") || k.contains("S_EX1")) 2.9 else 0.7
                                put(k, buildJsonObject { put("type", "score"); put("score", score); put("confidence", 0.9) })
                            }
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                })
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            if (step == 1) {
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"asthma"}""")),
                    metaInfo = meta
                )
            } else {
                Message.Assistant(parts = listOf(MessagePart.Text("Done.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Give inhaled SABA and systemic glucocorticoids."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "How do I manage an acute asthma exacerbation in the ED?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Give inhaled SABA and systemic glucocorticoids.", result.content)
        coVerify(exactly = 1) { medicalDatabaseTools.searchTopics("asthma exacerbation", 6) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicOverview("Topic-Exac") }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("Topic-Exac", listOf("S_EX1")) }
    }

    @Test
    fun `non-rerank mode auto-appends Summary and Recommendations once per medical topic`() = runTest {
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 30,
            outputTokensCount = 10
        )

        coEvery { medicalDatabaseTools.searchTopics("copd") } returns SearchTopicsResponse(
            query = "copd",
            results = listOf(SearchResultTopicItem(id = "1461", title = "COPD exacerbations: Management"))
        )
        coEvery { medicalDatabaseTools.getTopicOverview("1461") } returns TopicOverviewResponse(
            topicId = "1461",
            title = "COPD exacerbations: Management",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "H5", title = "Glucocorticoids", level = 1),
                OutlineSectionItem(id = "H6", title = "Antibiotics", level = 1),
                OutlineSectionItem(id = "H22", title = "SUMMARY AND RECOMMENDATIONS", level = 1)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H5", "H22")) } returns TopicSectionsResponse(
            topicId = "1461",
            topicTitle = "COPD exacerbations: Management",
            sectionTitles = mapOf("H5" to "Glucocorticoids", "H22" to "SUMMARY AND RECOMMENDATIONS"),
            markdown = "=== Section: H5 ===\nPrednisone 40 mg daily for 5 days.\n\n=== Section: H22 ===\nWe suggest systemic glucocorticoids (Grade 2B)."
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H6")) } returns TopicSectionsResponse(
            topicId = "1461",
            topicTitle = "COPD exacerbations: Management",
            sectionTitles = mapOf("H6" to "Antibiotics"),
            markdown = "=== Section: H6 ===\nGive antibiotics for purulent sputum."
        )
        every { medicalDatabaseTools.getTopicTitle("1461") } returns "COPD exacerbations: Management"
        every { medicalDatabaseTools.getSectionTitle("1461", "H5") } returns "Glucocorticoids"
        every { medicalDatabaseTools.getSectionTitle("1461", "H6") } returns "Antibiotics"
        every { medicalDatabaseTools.getSectionTitle("1461", "H22") } returns "SUMMARY AND RECOMMENDATIONS"

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            when (step) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"copd"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getTopicOverview", args = """{"topicId":"1461"}""")),
                    metaInfo = meta
                )
                3 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c3", tool = "getTopicSectionsText", args = """{"topicId":"1461","sectionIds":["H5"]}""")),
                    metaInfo = meta
                )
                4 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c4", tool = "getTopicSectionsText", args = """{"topicId":"1461","sectionIds":["H6"]}""")),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Evidence retrieved.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("We suggest prednisone 40 mg daily for 5 days (Grade 2B)."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "How should I treat a COPD exacerbation?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager
        )

        assertEquals("We suggest prednisone 40 mg daily for 5 days (Grade 2B).", result.content)
        // First getTopicSectionsText appended H22; second call fetched only H6 without duplicating H22
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H5", "H22")) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H6")) }
    }

    @Test
    fun `rerank mode feeds Summary and Recommendations into rankOverviewItems and reuses it in autoPrefetch`() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(
            timestamp = KoogClock.System.now(),
            inputTokensCount = 30,
            outputTokensCount = 10
        )

        coEvery { medicalDatabaseTools.getTopicOverview("1461") } returns TopicOverviewResponse(
            topicId = "1461",
            title = "COPD exacerbations: Management",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "H5", title = "Glucocorticoids", level = 1),
                OutlineSectionItem(id = "H22", title = "SUMMARY AND RECOMMENDATIONS", level = 1)
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H22")) } returns TopicSectionsResponse(
            topicId = "1461",
            topicTitle = "COPD exacerbations: Management",
            sectionTitles = mapOf("H22" to "SUMMARY AND RECOMMENDATIONS"),
            markdown = "=== Section: H22 ===\nWe suggest prednisone 40 mg daily for 5 days (See 'Glucocorticoids' above)."
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H5")) } returns TopicSectionsResponse(
            topicId = "1461",
            topicTitle = "COPD exacerbations: Management",
            sectionTitles = mapOf("H5" to "Glucocorticoids"),
            markdown = "=== Section: H5 ===\nOral prednisone 40 mg daily for 5 days."
        )
        every { medicalDatabaseTools.getTopicTitle("1461") } returns "COPD exacerbations: Management"
        every { medicalDatabaseTools.getSectionTitle("1461", "H5") } returns "Glucocorticoids"
        every { medicalDatabaseTools.getSectionTitle("1461", "H22") } returns "SUMMARY AND RECOMMENDATIONS"

        var overviewDecisionInput = ""
        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val root = json.parseToJsonElement(reqJson).jsonObject
                overviewDecisionInput = (root["input"] as kotlinx.serialization.json.JsonArray).joinToString("\n") {
                    it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }
                val qs = root["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "is_topic_relevant" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            "needs_drug_monograph" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.9) })
                            else -> {
                                val score = if (k.contains("H5")) 2.9 else 1.2
                                put(k, buildJsonObject { put("type", "score"); put("score", score); put("confidence", 0.9) })
                            }
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 150) })
                })
            }
        )

        var step = 0
        executor.executeHandler = { _, _, _ ->
            step++
            if (step == 1) {
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "getTopicOverview", args = """{"topicId":"1461"}""")),
                    metaInfo = meta
                )
            } else {
                Message.Assistant(parts = listOf(MessagePart.Text("Done.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Prednisone 40 mg daily for 5 days."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "COPD exacerbation steroid dose?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Prednisone 40 mg daily for 5 days.", result.content)
        assertTrue(overviewDecisionInput.contains("Summary and Recommendations:\nWe suggest prednisone 40 mg daily for 5 days (See 'Glucocorticoids' above)."))
        // H22 was fetched once for ranking and reused in autoPrefetch without a duplicate SQLite read
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H22")) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText("1461", listOf("H5")) }
        assertTrue(result.topicRefs.any { it.sectionId == "H5" })
        assertTrue(result.topicRefs.any { it.sectionId == "H22" })
    }

    @Test
    fun `rerank autoPrefetch does not short-circuit Round 1 when table data or additional source is still needed`() = runTest {
        val json = AiJsonUtils.json
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)

        coEvery { medicalDatabaseTools.searchTopics("constipation pregnancy", 25) } returns SearchTopicsResponse(
            query = "constipation pregnancy",
            results = listOf(SearchResultTopicItem("112420", "Prenatal care: Patient education and safety", "medical"))
        )
        coEvery { medicalDatabaseTools.getTopicOverview("112420") } returns TopicOverviewResponse(
            topicId = "112420",
            title = "Prenatal care: Patient education and safety",
            topicType = "medical",
            sections = listOf(OutlineSectionItem("H3652078498", "Constipation", level = 1))
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText("112420", listOf("H3652078498")) } returns TopicSectionsResponse(
            topicId = "112420",
            topicTitle = "Prenatal care: Patient education and safety",
            sectionTitles = mapOf("H3652078498" to "Constipation"),
            markdown = "=== Section: H3652078498 ===\nIncreasing dietary fiber and fluids are preferred first-line."
        )
        coEvery { medicalDatabaseTools.getGraphicContent("122822") } returns GraphicContentResponse(
            graphicId = "122822",
            title = "Amount of fiber in different foods",
            markdown = "### Graphic Table: Amount of fiber in different foods\n\n| Food | Fiber |\n|---|---|\n| Prunes | 12.4 g |"
        )
        every { medicalDatabaseTools.getTopicTitle("112420") } returns "Prenatal care: Patient education and safety"
        every { medicalDatabaseTools.getSectionTitle("112420", "H3652078498") } returns "Constipation"

        val decisionClient = DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when (k) {
                            "requires_drug_monograph", "needs_drug_monograph" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            "requires_table_data", "needs_additional_source" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.9); put("confidence", 0.9) })
                            "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                            else -> {
                                val score = if (k.contains("112420") || k.contains("H3652078498")) 2.9 else 0.4
                                put(k, buildJsonObject {
                                    put("type", "score"); put("score", score)
                                    put("legend", buildJsonObject { put("0", "0"); put("3", "3") }); put("confidence", 0.9)
                                })
                            }
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                })
            }
        )

        var round = 0
        executor.executeHandler = { _, _, _ ->
            round++
            when (round) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"constipation pregnancy"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getGraphicContent", args = """{"graphicId":"122822"}""")),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Evidence retrieved.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Increase dietary fiber; prunes provide 12.4 g."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "What fiber-containing foods with grams per serving are recommended for constipation in pregnancy?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertTrue(result.content.contains("prunes"))
        // Round 1 prefetched 112420 with 0 tables, so Stage 1 MUST continue to Round 2 to fetch table 122822!
        assertTrue(executor.executedPrompts.size >= 2)
        coVerify(exactly = 1) { medicalDatabaseTools.getGraphicContent("122822") }
    }

    private fun makeOverflowDecisionClient(topicId: String = "", topicScore: Double = 2.9, secScore: Double = 2.5): DecisionClient {
        val json = AiJsonUtils.json
        return DecisionClient(
            transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k == "is_topic_relevant" ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.9); put("confidence", 0.9) })
                            k in setOf(
                                "requires_drug_monograph", "requires_table_data",
                                "needs_drug_monograph", "needs_additional_source"
                            ) ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                            (topicId.isEmpty() && k.startsWith("topic_")) || (topicId.isNotEmpty() && k.contains(topicId)) ->
                                put(k, buildJsonObject { put("type", "score"); put("score", topicScore); put("confidence", 0.9) })
                            k.startsWith("sec_") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", secScore); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.4); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                })
            }
        )
    }

    @Test
    fun testDecisionModeOffEnrichesTopicOverviewWithTopicScopedFtsAndOutlineMetadata() = runTest {
        val topicId = "Topic-1031"
        val title = "Atrial fibrillation: Anticoagulation"
        coEvery { medicalDatabaseTools.searchTopics("apixaban") } returns SearchTopicsResponse(
            query = "apixaban",
            results = listOf(SearchResultTopicItem("1031", title, "medical"))
        )
        coEvery { medicalDatabaseTools.getTopicOverview(topicId) } returns TopicOverviewResponse(
            topicId = topicId,
            title = title,
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "SPECIFIC PATIENT GROUPS", level = 1),
                OutlineSectionItem("H2_CKD", "Chronic kidney disease", level = 2, parentId = "H1"),
                OutlineSectionItem("H3_G4", "Stage G4 or G5", level = 3, parentId = "H2_CKD"),
                OutlineSectionItem("H1_REF", "REFERENCES", level = 1)
            )
        )
        every {
            medicalDatabaseTools.searchTopicSectionsFts("1031", any(), "apixaban", any())
        } returns listOf(
            MatchedSectionHint(
                topicId = "1031",
                topicTitle = title,
                sectionId = "H3_G4",
                heading = "SPECIFIC PATIENT GROUPS > Chronic kidney disease > Stage G4 or G5",
                snippet = "Apixaban dosing in CKD stage G4 or G5"
            )
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf("H2_CKD")) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = title,
            sectionTitles = mapOf("H2_CKD" to "Chronic kidney disease"),
            markdown = "=== Section: H2_CKD ===\nApixaban 5 mg BID unless >=2 dose-reduction criteria."
        )
        every { medicalDatabaseTools.getTopicTitle(any()) } returns title

        val meta = ResponseMetaInfo(timestamp = KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 20)
        var round = 0
        executor.executeHandler = { _, _, _ ->
            round++
            when (round) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"apixaban"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getTopicOverview", args = """{"topicId":"$topicId"}""")),
                    metaInfo = meta
                )
                3 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c3", tool = "getTopicSectionsText", args = """{"topicId":"$topicId","sectionIds":["H2_CKD"]}""")),
                    metaInfo = meta
                )
                else -> Message.Assistant(parts = listOf(MessagePart.Text("Evidence retrieved.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Apixaban 5 mg BID."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Apixaban dose in CKD stage 4?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = null,
            decisionConfig = null
        )

        assertEquals("Apixaban 5 mg BID.", result.content)
        val ovToolResult = executor.executedPrompts[2].messages
            .flatMap { it.parts }
            .filterIsInstance<MessagePart.Tool.Result>()
            .last { it.tool == "getTopicOverview" }
            .output
        val ovJson = AiJsonUtils.json.parseToJsonElement(ovToolResult).jsonObject
        val secArr = ovJson["sections"]!!.jsonArray
        assertFalse(secArr.any { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == "H1_REF" })
        assertEquals(2, secArr.first { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == "H1" }.jsonObject["descendantCount"]?.jsonPrimitive?.intOrNull)
        assertTrue(secArr.first { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == "H1" }.jsonObject["ftsMatch"]?.jsonPrimitive?.contentOrNull?.contains("in 'Stage G4 or G5'") == true)
        assertFalse(ovJson.containsKey("ftsMatches"))
        assertFalse(ovJson.containsKey("outlineHint"))
    }

    @Test
    fun `rerank auto-chained searchTopics with overview overflow exposes overflow to Stage 1 and clears latch after fetch`() = runTest {
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)
        val query = "sepsis overflow"
        val topicId = "Topic-Overflow"
        val topicTitle = "Sepsis management overflow"
        val compactTopicId = "Topic-Followup"

        coEvery { medicalDatabaseTools.searchTopics(query, 25) } returns SearchTopicsResponse(
            query = query,
            results = listOf(SearchResultTopicItem(topicId, topicTitle, "medical")),
            matchType = "exact"
        )
        coEvery { medicalDatabaseTools.searchTopics("followup", 25) } returns SearchTopicsResponse(
            query = "followup",
            results = listOf(SearchResultTopicItem(compactTopicId, "Followup topic", "medical")),
            matchType = "exact"
        )
        coEvery { medicalDatabaseTools.getTopicOverview(topicId) } returns TopicOverviewResponse(
            topicId = topicId,
            title = topicTitle,
            topicType = "medical",
            sections = (1..10).map { idx -> OutlineSectionItem(id = "S$idx", title = "Section $idx", level = 1) }
        )
        coEvery { medicalDatabaseTools.getTopicOverview(compactTopicId) } returns TopicOverviewResponse(
            topicId = compactTopicId,
            title = "Followup topic",
            topicType = "medical",
            sections = listOf(OutlineSectionItem(id = "F1", title = "Followup", level = 1))
        )
        val prefetchedIds = (1..8).map { "S$it" }
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = prefetchedIds.associateWith { it.replace("S", "Section ") },
            markdown = prefetchedIds.joinToString("\n\n") { sid -> "=== Section: $sid ===\nPrefetched detail for $sid." }
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, listOf("S9", "S10")) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = mapOf("S9" to "Section 9", "S10" to "Section 10"),
            markdown = "=== Section: S9 ===\nOverflow section 9 clinical detail.\n\n=== Section: S10 ===\nOverflow section 10 clinical detail."
        )
        coEvery { medicalDatabaseTools.getTopicSectionsText(compactTopicId, listOf("F1")) } returns TopicSectionsResponse(
            topicId = compactTopicId,
            topicTitle = "Followup topic",
            sectionTitles = mapOf("F1" to "Followup"),
            markdown = "=== Section: F1 ===\nFollowup detail."
        )
        every { medicalDatabaseTools.getTopicTitle(any()) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(any(), any()) } returns "Section"

        val decisionClient = makeOverflowDecisionClient()

        var round = 0
        executor.executeHandler = { _, _, _ ->
            round++
            when (round) {
                1 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"$query"}""")),
                    metaInfo = meta
                )
                2 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c2", tool = "getTopicSectionsText", args = """{"topicId":"$topicId","sectionIds":["S9","S10"]}""")),
                    metaInfo = meta
                )
                3 -> Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c3", tool = "searchTopics", args = """{"query":"followup"}""")),
                    metaInfo = meta
                )
                else -> error("Round 3 auto-prefetched compact followup after overflow cleared — should short-circuit to Stage 2!")
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Overflow section 9 clinical detail."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Detailed sepsis management with all parts?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = decisionClient,
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true, topKSections = 8)
        )

        assertEquals("Overflow section 9 clinical detail.", result.content)
        // Round 1 (search+overflow blocks) -> Round 2 (fetch S9/S10 clears latch) -> Round 3 (compact search short-circuits!)
        assertEquals(3, executor.executedPrompts.size)
        val round1ToolResult = executor.executedPrompts[1].messages
            .flatMap { it.parts }
            .filterIsInstance<MessagePart.Tool.Result>()
            .first { it.tool == "searchTopics" }
            .output
        val searchRerank = AiJsonUtils.json.parseToJsonElement(round1ToolResult).jsonObject["decisionRerank"]!!.jsonObject
        val overflowArr = searchRerank["overflowSectionIds"]!!.jsonArray
        assertEquals(listOf("S9", "S10"), overflowArr.map { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull })
        assertTrue(overflowArr.all { it.jsonObject["topicId"]?.jsonPrimitive?.contentOrNull == topicId })
        assertTrue(searchRerank["hint"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("S9, S10"))
        assertTrue(round1ToolResult.contains("Prefetched detail for S8."))
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) }
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topicId, listOf("S9", "S10")) }
        val synthesisMsg = executor.streamingPrompts.first().messages.last().parts.joinToString("\n") { it.toString() }
        assertTrue(synthesisMsg.contains("Overflow section 9 clinical detail."))
    }

    @Test
    fun `rerank direct getTopicOverview with overflow exposes overflow hint and blocks Stage 1 short-circuit`() = runTest {
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)
        val topicId = "Topic-DirectOverflow"
        val topicTitle = "Direct overview overflow"
        coEvery { medicalDatabaseTools.getTopicOverview(topicId) } returns TopicOverviewResponse(
            topicId = topicId,
            title = topicTitle,
            topicType = "medical",
            sections = (1..10).map { idx -> OutlineSectionItem(id = "S$idx", title = "Section $idx", level = 1) }
        )
        val prefetchedIds = (1..8).map { "S$it" }
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = prefetchedIds.associateWith { "Section ${it.removePrefix("S")}" },
            markdown = prefetchedIds.joinToString("\n\n") { sid -> "=== Section: $sid ===\nDetail for $sid." }
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(any(), any()) } returns "Section"

        var round = 0
        executor.executeHandler = { _, _, _ ->
            round++
            if (round == 1) {
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "getTopicOverview", args = """{"topicId":"$topicId"}""")),
                    metaInfo = meta
                )
            } else {
                Message.Assistant(parts = listOf(MessagePart.Text("Evidence retrieved.")), metaInfo = meta)
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Direct overflow detail."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Broad direct overview?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = makeOverflowDecisionClient(),
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true, topKSections = 8)
        )

        assertEquals("Direct overflow detail.", result.content)
        assertEquals(2, executor.executedPrompts.size)
        val ovToolResult = executor.executedPrompts[1].messages
            .flatMap { it.parts }
            .filterIsInstance<MessagePart.Tool.Result>()
            .first { it.tool == "getTopicOverview" }
            .output
        val ovRerank = AiJsonUtils.json.parseToJsonElement(ovToolResult).jsonObject["decisionRerank"]!!.jsonObject
        assertTrue(ovRerank["hint"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("Additional relevant sections (overflowSectionIds): S9, S10."))
        assertEquals(listOf("S9", "S10"), ovRerank["overflowSectionIds"]!!.jsonArray.map { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull })
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) }
        coVerify(exactly = 0) { medicalDatabaseTools.getTopicSectionsText(topicId, listOf("S9", "S10")) }
    }

    @Test
    fun `rerank auto-chained searchTopics without overview overflow still short-circuits to Stage 2 in Round 1`() = runTest {
        val meta = ResponseMetaInfo(KoogClock.System.now(), inputTokensCount = 40, outputTokensCount = 15)
        val query = "sepsis no overflow"
        val topicId = "Topic-NoOverflow"
        val topicTitle = "Sepsis management compact"

        coEvery { medicalDatabaseTools.searchTopics(query, 25) } returns SearchTopicsResponse(
            query = query,
            results = listOf(SearchResultTopicItem(topicId, topicTitle, "medical")),
            matchType = "exact"
        )
        coEvery { medicalDatabaseTools.getTopicOverview(topicId) } returns TopicOverviewResponse(
            topicId = topicId,
            title = topicTitle,
            topicType = "medical",
            sections = (1..8).map { idx -> OutlineSectionItem(id = "S$idx", title = "Section $idx", level = 1) }
        )
        val prefetchedIds = (1..8).map { "S$it" }
        coEvery { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) } returns TopicSectionsResponse(
            topicId = topicId,
            topicTitle = topicTitle,
            sectionTitles = prefetchedIds.associateWith { it.replace("S", "Section ") },
            markdown = "=== Section: S8 ===\nCompact section 8 detail."
        )
        every { medicalDatabaseTools.getTopicTitle(topicId) } returns topicTitle
        every { medicalDatabaseTools.getSectionTitle(topicId, "S8") } returns "Section 8"

        var round = 0
        executor.executeHandler = { _, _, _ ->
            round++
            if (round == 1) {
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call(id = "c1", tool = "searchTopics", args = """{"query":"$query"}""")),
                    metaInfo = meta
                )
            } else {
                error("Stage 1 should have short-circuited directly to Stage 2 when overflow is empty!")
            }
        }
        executor.streamingHandler = { _, _, _ ->
            flow {
                emit(StreamFrame.TextDelta("Compact section 8 detail."))
                emit(StreamFrame.End(finishReason = "stop", metaInfo = meta))
            }
        }

        val result = orchestrator.runTurn(
            question = "Compact sepsis management?",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = executor,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            decisionClient = makeOverflowDecisionClient(),
            decisionConfig = DecisionConfig(enableRetrievalRerank = true, autoPrefetch = true)
        )

        assertEquals("Compact section 8 detail.", result.content)
        assertEquals(1, executor.executedPrompts.size)
        coVerify(exactly = 1) { medicalDatabaseTools.getTopicSectionsText(topicId, prefetchedIds) }
    }
}
