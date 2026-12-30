package com.clinref.app.domain.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StreamingManagerTest {

    private lateinit var manager: StreamingManager

    @Before
    fun setUp() {
        manager = StreamingManager(flushIntervalMs = 0L)
    }

    @Test
    fun `routes native reasoning deltas to reasoningText StateFlow`() {
        manager.onStreamingReasoningDelta("Reasoning step 1: check allergies.")
        manager.onStreamingReasoningDelta(" Step 2: verify CrCl.")
        manager.onStreamingTextDelta("The recommended antibiotic is Ceftriaxone 1 g IV daily.")

        assertEquals("Reasoning step 1: check allergies. Step 2: verify CrCl.", manager.uiState.value.reasoningText)
        assertEquals("The recommended antibiotic is Ceftriaxone 1 g IV daily.", manager.uiState.value.streamingText)
        assertEquals("The recommended antibiotic is Ceftriaxone 1 g IV daily.", manager.streamingText.value)
    }

    @Test
    fun `demuxes inline thought tags across fragmented stream chunks`() {
        val chunks = listOf(
            "<tho",
            "ught>",
            "Checking contraindications for patient with eGFR < 30.",
            " Dose should be reduced.",
            "</tho",
            "ught>",
            "\n\nAmoxicillin ",
            "250 mg ",
            "every 12 hours."
        )

        for (chunk in chunks) {
            manager.onStreamingTextDelta(chunk)
        }
        manager.onStreamingEnd()

        assertEquals(
            "Checking contraindications for patient with eGFR < 30. Dose should be reduced.",
            manager.uiState.value.reasoningText
        )
        assertEquals("Amoxicillin 250 mg every 12 hours.", manager.uiState.value.streamingText)
    }

    @Test
    fun `preserves clinical mathematical comparisons in streaming text`() {
        manager.onStreamingTextDelta("Hemoglobin < 7 g/dL or platelet count < 50,000/mcL.")
        manager.onStreamingEnd()

        assertEquals("Hemoglobin < 7 g/dL or platelet count < 50,000/mcL.", manager.uiState.value.streamingText)
        assertEquals("", manager.uiState.value.reasoningText)
    }

    @Test
    fun `clears both streaming and reasoning buffers on planned step start and reset`() {
        manager.onStreamingReasoningDelta("Intermediate thinking...")
        manager.onStreamingTextDelta("Partial answer...")

        manager.onPlannedStepStarting("step_search", "Search UpToDate", liveStatus = "Searching…")
        assertEquals("", manager.uiState.value.streamingText)
        assertEquals("", manager.uiState.value.reasoningText)

        manager.onStreamingTextDelta("Fresh clinical recommendation.")
        manager.reset()
        assertEquals("", manager.uiState.value.streamingText)
        assertEquals("", manager.uiState.value.reasoningText)
    }

    @Test
    fun `manages synthesis step lifecycle in orchestration indicator`() {
        manager.onPlannedStepStarting("step_plan", "Plan Queries", liveStatus = "Planning searches…")
        assertEquals(StreamingManager.StepStatus.IN_PROGRESS, manager.uiState.value.steps.first().status)

        // Starting synthesis completes previous in-progress steps and adds step_synthesis
        manager.onSynthesisStarting()

        val steps = manager.uiState.value.steps
        assertEquals(2, steps.size)
        assertEquals(StreamingManager.StepStatus.COMPLETED, steps[0].status)
        assertEquals("step_synthesis", steps[1].id)
        assertEquals("Synthesize Clinical Guidance", steps[1].title)
        assertEquals("Drafting evidence-grounded guidance", steps[1].detail)
        assertEquals(StreamingManager.StepStatus.IN_PROGRESS, steps[1].status)
        assertEquals("Synthesizing point-of-care guidance…", manager.uiState.value.statusText)

        // Completion transitions synthesis step to COMPLETED
        manager.onCompleted("Final clinical recommendations.", emptyList(), emptyList())
        val completedSteps = manager.uiState.value.steps
        assertEquals(StreamingManager.StepStatus.COMPLETED, completedSteps[1].status)
        assertEquals("Complete", manager.uiState.value.statusText)
    }

    @Test
    fun `onCompleted preserves streamingText while onError and reset clear it`() {
        manager.onStreamingTextDelta("Partial recommendation")
        assertEquals("Partial recommendation", manager.uiState.value.streamingText)

        manager.onCompleted("Final clinical guidance", emptyList(), emptyList())
        assertEquals("Final clinical guidance", manager.uiState.value.streamingText)

        manager.onError("Network failure")
        assertEquals("", manager.uiState.value.streamingText)

        manager.onStreamingTextDelta("New partial")
        assertEquals("New partial", manager.uiState.value.streamingText)

        manager.reset()
        assertEquals("", manager.uiState.value.streamingText)
    }

    @Test
    fun `onSynthesisStarting clears streaming and reasoning buffers for clean synthesis or revision pass`() {
        manager.onStreamingReasoningDelta("Pre-synthesis reasoning")
        manager.onStreamingTextDelta("Draft text with unverified quantity")
        assertEquals("Draft text with unverified quantity", manager.uiState.value.streamingText)
        assertEquals("Pre-synthesis reasoning", manager.uiState.value.reasoningText)

        manager.onSynthesisStarting()

        assertEquals("streamingText must be cleared on synthesis start/restart", "", manager.uiState.value.streamingText)
        assertEquals("reasoningText must be cleared on synthesis start/restart", "", manager.uiState.value.reasoningText)
        assertFalse(manager.uiState.value.isReasoning)

        // Verifying revision pass starts clean
        manager.onStreamingTextDelta("Revised text without quantities")
        assertEquals("Revised text without quantities", manager.uiState.value.streamingText)
    }

    @Test
    fun `transitions orchestration phases through evidence retrieval, synthesis, and completion`() {
        assertEquals(StreamingManager.OrchestrationPhase.IDLE, manager.uiState.value.phase)

        // Stage 1: Evidence Retrieval starts on planned step
        manager.onPlannedStepStarting("step_plan", "Plan Queries", liveStatus = "Planning searches…")
        assertEquals(StreamingManager.OrchestrationPhase.EVIDENCE_RETRIEVAL, manager.uiState.value.phase)

        // Stage 2: Synthesis starts
        manager.onSynthesisStarting()
        assertEquals(StreamingManager.OrchestrationPhase.SYNTHESIS, manager.uiState.value.phase)

        // Completed
        manager.onCompleted("Final answer", emptyList(), emptyList())
        assertEquals(StreamingManager.OrchestrationPhase.COMPLETED, manager.uiState.value.phase)

        // Reset returns to IDLE
        manager.reset()
        assertEquals(StreamingManager.OrchestrationPhase.IDLE, manager.uiState.value.phase)
    }

    @Test
    fun `classifyError detects socket timeouts and client timeouts across exception causes`() {
        val rootTimeout = Exception("Connect timed out")
        val clientEx = Exception("[Error from client: GoogleLLMClient timeout]", rootTimeout)

        assertEquals(
            StreamingManager.ErrorType.TIMEOUT,
            manager.classifyError(clientEx.message.orEmpty(), clientEx)
        )

        // Traversal of nested cause
        val socketTimeout = Exception("java.net.SocketTimeoutException: Read timed out")
        val wrapper = RuntimeException("Model invocation failed", socketTimeout)
        assertEquals(
            StreamingManager.ErrorType.TIMEOUT,
            manager.classifyError("Generic failure", wrapper)
        )

        // Rate limit detection
        val rateLimitEx = RuntimeException("Resource has been exhausted (e.g. check quota)", null)
        assertEquals(
            StreamingManager.ErrorType.RATE_LIMIT,
            manager.classifyError(rateLimitEx.message.orEmpty(), rateLimitEx)
        )

        // Network detection
        val netEx = RuntimeException("java.net.UnknownHostException: Unable to resolve host", null)
        assertEquals(
            StreamingManager.ErrorType.NO_NETWORK,
            manager.classifyError(netEx.message.orEmpty(), netEx)
        )
    }

    @Test
    fun `TopicRef serializes and deserializes with isGraphic backwards compatibility`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        // Older JSON without isGraphic field
        val legacyJson = """{"topicId":"101","sectionId":"s1","label":"Overview","topicTitle":"Pneumonia"}"""
        val decodedLegacy = json.decodeFromString<TopicRef>(legacyJson)
        assertFalse(decodedLegacy.isGraphic)

        // New JSON with isGraphic true
        val graphicJson = """{"topicId":"12345","sectionId":"","label":"Table 1","topicTitle":"Table 1","isGraphic":true}"""
        val decodedGraphic = json.decodeFromString<TopicRef>(graphicJson)
        assertTrue(decodedGraphic.isGraphic)
    }

    @Test
    fun `epoch turnId prevents late callbacks from cancelled turn polluting a new turn`() {
        // Start Turn 1
        manager.startTurn("conv-1", "turn-1")
        manager.onPlannedStepStarting("step_plan", "Plan Queries", liveStatus = "Planning…", turnId = "turn-1")
        assertEquals(1, manager.uiState.value.steps.size)

        // Start Turn 2
        manager.startTurn("conv-1", "turn-2")
        assertEquals(0, manager.uiState.value.steps.size)
        assertEquals("turn-2", manager.uiState.value.turnId)

        // Late callback from Turn 1 arrives
        manager.onStreamingTextDelta("Late tokens from turn-1", turnId = "turn-1")
        manager.onPlannedStepCompleted("step_plan", "2 queries", turnId = "turn-1")

        // Turn 2 state remains completely clean
        assertEquals("", manager.uiState.value.streamingText)
        assertEquals(0, manager.uiState.value.steps.size)

        // Turn 2 callback succeeds
        manager.onStreamingTextDelta("Turn 2 tokens", turnId = "turn-2")
        assertEquals("Turn 2 tokens", manager.uiState.value.streamingText)

        // Null turnId callback is rejected when a turn is active
        manager.onStreamingTextDelta("Untracked tokens", turnId = null)
        assertEquals("Turn 2 tokens", manager.uiState.value.streamingText)
    }

    @Test
    fun `planned step and evidence callbacks populate orchestration header and respect turnId`() {
        manager.startTurn("conv-1", "turn-planned")
        manager.onPlannedStepStarting("step_plan", "Plan Queries", liveStatus = "Planning searches…", turnId = "turn-planned")
        manager.onPlannedStepCompleted("step_plan", detail = "3 queries", turnId = "turn-planned")
        manager.onPlannedStepStarting("step_search", "Search UpToDate", detail = "3 queries", liveStatus = "Searching UpToDate (3 queries)…", turnId = "turn-planned")
        manager.onPlannedStepCompleted("step_search", detail = "12 sections · 3 tables", turnId = "turn-planned")
        manager.onPlannedEvidenceSelected(
            sources = listOf(
                StreamingManager.DiscoveredSource("85642", "Apixaban: Drug information", isGraphic = false, sectionsRead = 2),
                StreamingManager.DiscoveredSource("70475", "Renal dosing table", isGraphic = true)
            ),
            sectionKeys = listOf("85642" to "F1", "85642" to "F2"),
            graphicIds = listOf("70475"),
            turnId = "turn-planned"
        )
        manager.onSynthesisStarting(turnId = "turn-planned")

        val state = manager.uiState.value
        assertEquals(3, state.steps.size)
        assertEquals("Plan Queries", state.steps[0].title)
        assertEquals("3 queries", state.steps[0].detail)
        assertEquals(StreamingManager.StepStatus.COMPLETED, state.steps[0].status)
        assertEquals("Search UpToDate", state.steps[1].title)
        assertEquals("12 sections · 3 tables", state.steps[1].detail)
        assertEquals(1, state.topicsConsultedCount)
        assertEquals(2, state.sectionsReadCount)
        assertEquals(1, state.tablesReadCount)
        assertEquals("Synthesizing from 1 topic · 2 sections…", state.statusText)
        assertEquals("Grounding guidance in 1 topic · 2 sections · 1 table", state.steps[2].detail)

        // Late planned callback from stale turnId is ignored
        manager.onPlannedStepStarting("step_stale", "Stale", liveStatus = "Bad", turnId = "turn-old")
        assertEquals(3, manager.uiState.value.steps.size)
    }
}
