package com.clinref.app.domain.ai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.IncompleteStreamException
import ai.koog.prompt.streaming.StreamFrame
import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicSectionsResponse
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClinicalOrchestratorTest {

    private val model = LLModel(
        provider = LLMProvider.Google,
        id = "gemini-test",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Temperature),
        contextLength = 128_000L,
        maxOutputTokens = 4_096L
    )

    private class FakeExecutor(
        private val executeReplies: MutableList<String> = mutableListOf(),
        private val streamFrames: List<StreamFrame> = emptyList(),
        private val throwOnStream: Throwable? = null
    ) : PromptExecutor() {
        val executePrompts = mutableListOf<Prompt>()
        val streamPrompts = mutableListOf<Prompt>()

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
            executePrompts.add(prompt)
            val text = if (executeReplies.isNotEmpty()) executeReplies.removeAt(0) else ""
            return Message.Assistant(content = text, metaInfo = ResponseMetaInfo.Empty)
        }

        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> = flow {
            streamPrompts.add(prompt)
            throwOnStream?.let { throw it }
            streamFrames.forEach { emit(it) }
        }

        override suspend fun moderate(prompt: Prompt, model: LLModel): ai.koog.prompt.dsl.ModerationResult =
            error("unused")

        override fun close() = Unit
    }

    private fun stubSingleHitTools(): MedicalDatabaseTools = mockk(relaxed = true) {
        every { searchTopics("apixaban", any()) } returns SearchTopicsResponse(
            query = "apixaban",
            matchType = "exact",
            results = listOf(SearchResultTopicItem("85642", "Apixaban: Drug information", "drug")),
            matchedSections = listOf(MatchedSectionHint("85642", "Apixaban: Drug information", "F1", "Dosing"))
        )
        every { getTopicSectionsText("85642", any()) } returns TopicSectionsResponse(
            topicId = "85642",
            topicTitle = "Apixaban: Drug information",
            sectionTitles = mapOf("F1" to "Dosing"),
            markdown = "=== Section: F1 ===\n5 mg twice daily."
        )
    }

    @Test
    fun smallTalkReturnsCannedReplyWithZeroLlmCalls() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true)
        val exec = FakeExecutor()
        val orch = ClinicalOrchestrator(tools)
        val res = orch.runTurn("hi!", PatientProfile(), emptyList(), exec, model, null, StreamingManager())
        assertEquals(QuestionRouter.CANNED_FALLBACK_REPLY, res.content)
        assertEquals(0, exec.executePrompts.size)
        assertEquals(0, exec.streamPrompts.size)
    }

    @Test
    fun emptyCandidatesReturnCanonicalAbstentionWithoutCallingSynthesis() = runTest {
        val tools = mockk<MedicalDatabaseTools>(relaxed = true) {
            every { searchTopics(any(), any()) } returns SearchTopicsResponse(query = "zilofemide", matchType = "empty")
        }
        val plannerExec = FakeExecutor(mutableListOf("""{"intent":"dosing","facets":["zilofemide"],"queries":[{"q":"zilofemide","scope":"drug"}]}"""))
        val synthExec = FakeExecutor()
        val orch = ClinicalOrchestrator(tools)
        val res = orch.runTurn(
            question = "zilofemide dose",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = model,
            providerParams = null,
            streamingManager = StreamingManager(),
            plannerExecutor = plannerExec,
            plannerModel = model
        )
        assertEquals(SystemPrompt.CANONICAL_ABSTENTION, res.content)
        assertTrue(res.topicRefs.isEmpty())
        assertEquals(0, synthExec.streamPrompts.size)
    }

    @Test
    fun exactSingleEntityFastPathSkipsSelectorAndStreamsAnswer() = runTest {
        val plannerExec = FakeExecutor(
            mutableListOf("""{"intent":"dosing","facets":["apixaban dose"],"queries":[{"q":"apixaban","scope":"drug"}]}""")
        )
        val synthExec = FakeExecutor(
            streamFrames = listOf(
                StreamFrame.TextDelta("**Apixaban is dosed 5 mg twice daily.**"),
                StreamFrame.End(finishReason = "stop", metaInfo = ResponseMetaInfo.Empty)
            )
        )
        val orch = ClinicalOrchestrator(stubSingleHitTools())
        val streamingManager = StreamingManager()
        val res = orch.runTurn(
            question = "apixaban dose",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = model,
            providerParams = null,
            streamingManager = streamingManager,
            plannerExecutor = plannerExec,
            plannerModel = model
        )
        assertEquals(1, plannerExec.executePrompts.size) // planner only (selector skipped)
        assertEquals(1, synthExec.streamPrompts.size)
        val synthPromptText = synthExec.streamPrompts.single().messages.joinToString("\n") { it.textContent() }
        assertTrue("[Topic: Apixaban: Drug information]" in synthPromptText)
        assertTrue("[Topic: F1]" !in synthPromptText)
        assertEquals("**Apixaban is dosed 5 mg twice daily.**", res.content)
        assertEquals(listOf("85642"), res.topicRefs.map { it.topicId })
        assertEquals(listOf("F1"), res.topicRefs.map { it.sectionId })
        assertEquals(listOf("Apixaban: Drug information"), res.topicRefs.map { it.topicTitle })
        assertEquals(listOf("Dosing"), res.topicRefs.map { it.label })
        val uiState = streamingManager.uiState.value
        assertEquals(listOf("Apixaban: Drug information"), uiState.discoveredSources.map { it.title })
        assertEquals(
            listOf("Plan Queries", "Search UpToDate", "Synthesize Clinical Guidance"),
            uiState.steps.map { it.title }
        )
        assertEquals("1 query", uiState.steps[0].detail)
        assertEquals("1 section", uiState.steps[1].detail)
        assertEquals(1, uiState.topicsConsultedCount)
        assertEquals(1, uiState.sectionsReadCount)
    }

    @Test
    fun incompleteStreamFallsBackToNonStreamingSynthesis() = runTest {
        val plannerExec = FakeExecutor(
            mutableListOf("""{"intent":"dosing","facets":["apixaban dose"],"queries":[{"q":"apixaban","scope":"drug"}]}""")
        )
        val synthExec = FakeExecutor(
            executeReplies = mutableListOf("<thought>hidden</thought>**Fallback 5 mg twice daily.**"),
            throwOnStream = IncompleteStreamException("eof")
        )
        val orch = ClinicalOrchestrator(stubSingleHitTools())
        val res = orch.runTurn(
            question = "apixaban dose",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = model,
            providerParams = null,
            streamingManager = StreamingManager(),
            plannerExecutor = plannerExec,
            plannerModel = model
        )
        assertEquals("**Fallback 5 mg twice daily.**", res.content)
        assertEquals(1, synthExec.streamPrompts.size)
        assertEquals(1, synthExec.executePrompts.size)
    }

    @Test
    fun thinkingOnlyStreamTriggersNonStreamingFallback() = runTest {
        val plannerExec = FakeExecutor(
            mutableListOf("""{"intent":"dosing","facets":["apixaban dose"],"queries":[{"q":"apixaban","scope":"drug"}]}""")
        )
        val synthExec = FakeExecutor(
            executeReplies = mutableListOf("**Recovered 5 mg twice daily.**"),
            streamFrames = listOf(StreamFrame.ReasoningDelta("still thinking..."))
        )
        val orch = ClinicalOrchestrator(stubSingleHitTools())
        val res = orch.runTurn(
            question = "apixaban dose",
            patientProfile = PatientProfile(),
            chatHistory = emptyList(),
            executor = synthExec,
            model = model,
            providerParams = null,
            streamingManager = StreamingManager(),
            plannerExecutor = plannerExec,
            plannerModel = model
        )
        assertEquals("**Recovered 5 mg twice daily.**", res.content)
    }
}
