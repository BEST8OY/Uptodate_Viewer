package com.clinref.app.domain.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * Thread-safe, turn-scoped state machine for live clinical orchestration and token streaming.
 *
 * Key guarantees:
 * - Single atomic [StreamingUiState] emission (no torn reads across phase/steps/text/sources).
 * - Turn epoch ([turnId]) prevents late callbacks from cancelled turns corrupting a new turn.
 * - Parallel tool tracking keeps clinician status accurate until all in-flight tools finish.
 * - Frame-paced streaming text coalescing (~36ms) with 0ms time-to-first-token and immediate
 *   terminal flush.
 */
class StreamingManager(
    private val flushScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS
) {

    data class TokenUsage(
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val toolTokens: Int = 0
    )

    enum class StepStatus {
        IN_PROGRESS,
        COMPLETED,
        FAILED
    }

    enum class OrchestrationPhase {
        IDLE,
        EVIDENCE_RETRIEVAL,
        SYNTHESIS,
        COMPLETED,
        ERROR
    }

    data class OrchestrationStep(
        val id: String,
        val title: String,
        val detail: String? = null,
        val status: StepStatus = StepStatus.IN_PROGRESS,
        val toolName: String? = null
    )

    data class DiscoveredSource(
        val topicId: String,
        val title: String,
        val isGraphic: Boolean = false,
        val sectionsRead: Int = 0
    ) {
        fun toTopicRef(): TopicRef = TopicRef(
            topicId = topicId,
            sectionId = "",
            label = title,
            topicTitle = title,
            isGraphic = isGraphic
        )
    }

    data class StreamingUiState(
        val conversationId: String? = null,
        val turnId: String? = null,
        val phase: OrchestrationPhase = OrchestrationPhase.IDLE,
        val statusText: String = INITIAL_STATUS_TEXT,
        val steps: List<OrchestrationStep> = emptyList(),
        val discoveredSources: List<DiscoveredSource> = emptyList(),
        val sectionsReadCount: Int = 0,
        val tablesReadCount: Int = 0,
        val streamingText: String = "",
        val reasoningText: String = "",
        val isReasoning: Boolean = false,
        val hasStartedStreamingText: Boolean = false
    ) {
        val topicsConsultedCount: Int get() = discoveredSources.count { !it.isGraphic }
    }

    sealed class AgentState {
        data object Idle : AgentState()
        data class WaitingForLlm(val stepIndex: Int) : AgentState()
        data class Completed(
            val result: String,
            val topicRefs: List<TopicRef> = emptyList(),
            val graphicRefs: List<GraphicRef> = emptyList(),
            val tokenUsage: TokenUsage = TokenUsage()
        ) : AgentState()
        data class Error(
            val message: String,
            val type: ErrorType
        ) : AgentState()
    }

    enum class ErrorType { INVALID_KEY, NO_NETWORK, RATE_LIMIT, TIMEOUT, NO_RESULTS, UNKNOWN }

    private val stateLock = Any()

    private val _uiState = MutableStateFlow(StreamingUiState())
    val uiState: StateFlow<StreamingUiState> = _uiState.asStateFlow()

    private val _agentState = MutableStateFlow<AgentState>(AgentState.Idle)
    val agentState: StateFlow<AgentState> = _agentState.asStateFlow()

    private val _currentStatusText = MutableStateFlow(INITIAL_STATUS_TEXT)
    val currentStatusText: StateFlow<String> = _currentStatusText.asStateFlow()

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    // Mutable turn-local state guarded strictly by stateLock
    private var activeTurnId: String? = null
    private var activeConversationId: String? = null
    private var stepCounter = 0
    private var accumulatedUsage = TokenUsage()

    private val readSectionKeys = LinkedHashSet<Pair<String, String>>() // (topicId, sectionId)
    private val readGraphicIds = LinkedHashSet<String>()
    private val sourceMap = LinkedHashMap<String, DiscoveredSource>() // key: "t:<id>" or "g:<id>"

    private val streamingBuffer = StringBuilder()
    private val reasoningBuffer = StringBuilder()
    private val pendingTagBuffer = StringBuilder()
    private var inReasoningBlock = false
    private var isReasoningFlag = false
    private var hasEmittedFirstVisibleToken = false
    private var lastFlushMark: TimeSource.Monotonic.ValueTimeMark? = null
    private var pendingFlushJob: Job? = null

    /**
     * Begins a fresh orchestration turn. All subsequent callbacks belong to this epoch
     * until [reset] or another [startTurn] is called.
     */
    fun startTurn(conversationId: String, turnId: String) {
        synchronized(stateLock) {
            clearTurnStateLocked()
            activeConversationId = conversationId
            activeTurnId = turnId
            val fresh = StreamingUiState(
                conversationId = conversationId,
                turnId = turnId,
                phase = OrchestrationPhase.EVIDENCE_RETRIEVAL,
                statusText = "Analyzing clinical question…"
            )
            publishStateLocked(fresh, AgentState.WaitingForLlm(0))
        }
    }

    fun onSynthesisStarting(turnId: String? = null) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            clearBuffersLocked()

            val completedSteps = _uiState.value.steps.map { step ->
                if (step.status == StepStatus.IN_PROGRESS) step.copy(status = StepStatus.COMPLETED) else step
            }

            val synthesisStep = OrchestrationStep(
                id = STEP_SYNTHESIS_ID,
                title = "Synthesize Clinical Guidance",
                detail = buildSynthesisStepDetailLocked(),
                status = StepStatus.IN_PROGRESS
            )
            val existingIdx = completedSteps.indexOfFirst { it.id == STEP_SYNTHESIS_ID }
            val updatedSteps = if (existingIdx >= 0) {
                completedSteps.toMutableList().apply { this[existingIdx] = synthesisStep }
            } else {
                completedSteps + synthesisStep
            }

            publishStateLocked(
                _uiState.value.copy(
                    phase = OrchestrationPhase.SYNTHESIS,
                    statusText = buildSynthesisStatusLocked(),
                    steps = updatedSteps,
                    streamingText = "",
                    reasoningText = "",
                    isReasoning = false,
                    hasStartedStreamingText = false
                ),
                AgentState.WaitingForLlm(stepCounter)
            )
        }
    }

    fun onPlannedStepStarting(
        stepId: String,
        title: String,
        detail: String? = null,
        liveStatus: String,
        turnId: String? = null
    ) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            stepCounter++
            clearBuffersLocked()

            val newStep = OrchestrationStep(
                id = stepId,
                title = title,
                detail = detail,
                status = StepStatus.IN_PROGRESS
            )
            val existingIdx = _uiState.value.steps.indexOfFirst { it.id == stepId }
            val updatedSteps = if (existingIdx >= 0) {
                _uiState.value.steps.toMutableList().apply { this[existingIdx] = newStep }
            } else {
                _uiState.value.steps + newStep
            }

            publishStateLocked(
                _uiState.value.copy(
                    phase = OrchestrationPhase.EVIDENCE_RETRIEVAL,
                    statusText = liveStatus,
                    steps = updatedSteps,
                    streamingText = "",
                    reasoningText = "",
                    isReasoning = false,
                    hasStartedStreamingText = false
                ),
                AgentState.WaitingForLlm(stepCounter)
            )
        }
    }

    fun onPlannedStepCompleted(
        stepId: String,
        detail: String? = null,
        turnId: String? = null
    ) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            val updatedSteps = _uiState.value.steps.map { step ->
                if (step.id == stepId) {
                    step.copy(status = StepStatus.COMPLETED, detail = detail ?: step.detail)
                } else {
                    step
                }
            }
            publishStateLocked(_uiState.value.copy(steps = updatedSteps))
        }
    }

    /**
     * Publishes the exact budgeted evidence selected for Stage 2 so the orchestration header's
     * badge, status subtitle, and clickable source rail populate before the first answer token.
     */
    fun onPlannedEvidenceSelected(
        sources: List<DiscoveredSource>,
        sectionKeys: Collection<Pair<String, String>>,
        graphicIds: Collection<String>,
        turnId: String? = null
    ) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            sourceMap.clear()
            readSectionKeys.clear()
            readGraphicIds.clear()
            for (src in sources) {
                val key = if (src.isGraphic) "g:${src.topicId}" else "t:${src.topicId}"
                sourceMap[key] = src
            }
            readSectionKeys.addAll(sectionKeys)
            readGraphicIds.addAll(graphicIds)
            publishStateLocked(
                _uiState.value.copy(
                    discoveredSources = sourceMap.values.toList(),
                    sectionsReadCount = readSectionKeys.size,
                    tablesReadCount = readGraphicIds.size
                )
            )
        }
    }

    fun onStreamingTextDelta(delta: String, turnId: String? = null) {
        if (delta.isEmpty()) return
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            val prevTextLen = streamingBuffer.length
            for (i in delta.indices) {
                processStreamingCharLocked(delta[i])
            }
            val textGrew = streamingBuffer.length > prevTextLen
            if (textGrew && !inReasoningBlock) {
                isReasoningFlag = false
            }

            val isFirstVisibleToken = textGrew && !hasEmittedFirstVisibleToken
            if (isFirstVisibleToken) {
                hasEmittedFirstVisibleToken = true
            }

            scheduleOrFlushLocked(forceImmediate = isFirstVisibleToken)
        }
    }

    fun onStreamingReasoningDelta(delta: String, turnId: String? = null) {
        if (delta.isEmpty()) return
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            reasoningBuffer.append(delta)
            isReasoningFlag = true
            scheduleOrFlushLocked(forceImmediate = !_uiState.value.isReasoning)
        }
    }

    fun onStreamingEnd(turnId: String? = null) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            if (pendingTagBuffer.isNotEmpty()) {
                val remaining = pendingTagBuffer.toString()
                pendingTagBuffer.clear()
                appendToActiveBufferLocked(remaining)
            }
            isReasoningFlag = false
            flushBuffersLocked()
        }
    }

    fun onLlmCallCompleted(promptTokens: Int, completionTokens: Int, totalTokens: Int, turnId: String? = null) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            accumulatedUsage = TokenUsage(
                promptTokens = accumulatedUsage.promptTokens + promptTokens,
                completionTokens = accumulatedUsage.completionTokens + completionTokens,
                totalTokens = accumulatedUsage.totalTokens + totalTokens,
                toolTokens = accumulatedUsage.toolTokens
            )
        }
    }

    fun onCompleted(
        result: String,
        topicRefs: List<TopicRef> = emptyList(),
        graphicRefs: List<GraphicRef> = emptyList(),
        usage: TokenUsage? = null,
        turnId: String? = null
    ) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            pendingFlushJob?.cancel()
            pendingFlushJob = null
            if (usage != null) {
                accumulatedUsage = usage
            }
            streamingBuffer.clear()
            streamingBuffer.append(result)
            reasoningBuffer.clear()
            pendingTagBuffer.clear()
            inReasoningBlock = false
            isReasoningFlag = false

            val completedSteps = _uiState.value.steps.map { step ->
                if (step.status == StepStatus.IN_PROGRESS) step.copy(status = StepStatus.COMPLETED) else step
            }

            publishStateLocked(
                _uiState.value.copy(
                    phase = OrchestrationPhase.COMPLETED,
                    statusText = "Complete",
                    steps = completedSteps,
                    streamingText = result,
                    reasoningText = "",
                    isReasoning = false,
                    hasStartedStreamingText = result.isNotBlank()
                ),
                AgentState.Completed(result, topicRefs, graphicRefs, accumulatedUsage)
            )
        }
    }

    fun onError(error: String, turnId: String? = null) {
        synchronized(stateLock) {
            if (!isCurrentTurnLocked(turnId)) return
            clearBuffersLocked()

            val failedSteps = _uiState.value.steps.map { step ->
                if (step.status == StepStatus.IN_PROGRESS) step.copy(status = StepStatus.FAILED) else step
            }
            val type = classifyError(error)

            publishStateLocked(
                _uiState.value.copy(
                    phase = OrchestrationPhase.ERROR,
                    statusText = "Error",
                    steps = failedSteps,
                    streamingText = "",
                    reasoningText = "",
                    isReasoning = false,
                    hasStartedStreamingText = false
                ),
                AgentState.Error(error, type)
            )
        }
    }

    /**
     * Resets manager state. If [expectedTurnId] is provided, only resets if it matches the
     * active turn (preventing a finishing/cancelled job's finally block from wiping a newer turn).
     */
    fun reset(expectedTurnId: String? = null) {
        synchronized(stateLock) {
            if (expectedTurnId != null && activeTurnId != null && activeTurnId != expectedTurnId) {
                return
            }
            clearTurnStateLocked()
            activeConversationId = null
            activeTurnId = null
            publishStateLocked(StreamingUiState(), AgentState.Idle)
        }
    }

    private fun isCurrentTurnLocked(turnId: String?): Boolean {
        if (turnId == null) return activeTurnId == null
        return activeTurnId == turnId
    }

    private fun clearTurnStateLocked() {
        stepCounter = 0
        accumulatedUsage = TokenUsage()
        readSectionKeys.clear()
        readGraphicIds.clear()
        sourceMap.clear()
        clearBuffersLocked()
    }

    private fun clearBuffersLocked() {
        pendingFlushJob?.cancel()
        pendingFlushJob = null
        streamingBuffer.clear()
        reasoningBuffer.clear()
        pendingTagBuffer.clear()
        inReasoningBlock = false
        isReasoningFlag = false
        hasEmittedFirstVisibleToken = false
        lastFlushMark = null
        _streamingText.value = ""
    }

    private fun scheduleOrFlushLocked(forceImmediate: Boolean) {
        if (flushIntervalMs <= 0L || forceImmediate) {
            flushBuffersLocked()
            return
        }
        val elapsedMs = lastFlushMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
        if (elapsedMs >= flushIntervalMs) {
            flushBuffersLocked()
            return
        }
        if (pendingFlushJob?.isActive == true) return
        val scheduledTurnId = activeTurnId
        val remainingMs = (flushIntervalMs - elapsedMs).coerceAtLeast(8L)
        pendingFlushJob = flushScope.launch {
            delay(remainingMs)
            synchronized(stateLock) {
                if (activeTurnId != scheduledTurnId) return@launch
                pendingFlushJob = null
                flushBuffersLocked()
            }
        }
    }

    private fun flushBuffersLocked() {
        pendingFlushJob?.cancel()
        pendingFlushJob = null
        lastFlushMark = TimeSource.Monotonic.markNow()
        val text = streamingBuffer.toString()
        val reasoning = reasoningBuffer.toString()
        val cur = _uiState.value
        val next = cur.copy(
            streamingText = text,
            reasoningText = reasoning,
            isReasoning = isReasoningFlag,
            hasStartedStreamingText = cur.hasStartedStreamingText || text.isNotEmpty()
        )
        if (next != cur) {
            _uiState.value = next
        }
        if (_streamingText.value != text) {
            _streamingText.value = text
        }
    }

    private fun publishStateLocked(newState: StreamingUiState, newAgentState: AgentState? = null) {
        _uiState.value = newState
        if (_streamingText.value != newState.streamingText) {
            _streamingText.value = newState.streamingText
        }
        if (_currentStatusText.value != newState.statusText) {
            _currentStatusText.value = newState.statusText
        }
        if (newAgentState != null) {
            _agentState.value = newAgentState
        }
    }

    private fun buildSynthesisStepDetailLocked(): String {
        val topics = sourceMap.values.count { !it.isGraphic }
        val sections = readSectionKeys.size
        val tables = readGraphicIds.size
        val parts = buildList {
            if (topics > 0) add("$topics ${if (topics == 1) "topic" else "topics"}")
            if (sections > 0) add("$sections ${if (sections == 1) "section" else "sections"}")
            if (tables > 0) add("$tables ${if (tables == 1) "table" else "tables"}")
        }
        return if (parts.isNotEmpty()) {
            "Grounding guidance in ${parts.joinToString(" · ")}"
        } else {
            "Drafting evidence-grounded guidance"
        }
    }

    private fun buildSynthesisStatusLocked(): String {
        val topics = sourceMap.values.count { !it.isGraphic }
        val sections = readSectionKeys.size
        return if (topics > 0) {
            val tWord = if (topics == 1) "topic" else "topics"
            val sSuffix = if (sections > 0) " · $sections ${if (sections == 1) "section" else "sections"}" else ""
            "Synthesizing from $topics $tWord$sSuffix…"
        } else {
            "Synthesizing point-of-care guidance…"
        }
    }

    private fun processStreamingCharLocked(ch: Char) {
        if (pendingTagBuffer.isNotEmpty()) {
            pendingTagBuffer.append(ch)
            if (ch == '>') {
                val candidate = pendingTagBuffer.toString()
                pendingTagBuffer.clear()
                when {
                    isOpeningReasoningTag(candidate) -> {
                        inReasoningBlock = true
                        isReasoningFlag = true
                    }
                    isClosingReasoningTag(candidate) -> {
                        inReasoningBlock = false
                        isReasoningFlag = false
                    }
                    else -> appendToActiveBufferLocked(candidate)
                }
            } else if (!isPotentialTagPrefix(pendingTagBuffer.toString()) || pendingTagBuffer.length > 64) {
                val notTag = pendingTagBuffer.toString()
                pendingTagBuffer.clear()
                appendToActiveBufferLocked(notTag)
            }
        } else if (ch == '<') {
            pendingTagBuffer.append(ch)
        } else {
            appendToActiveBufferLocked(ch.toString())
        }
    }

    private fun appendToActiveBufferLocked(text: String) {
        if (inReasoningBlock) {
            reasoningBuffer.append(text)
        } else {
            if (streamingBuffer.isEmpty() && text.all { it == '\n' || it == '\r' || it == ' ' }) {
                return
            }
            streamingBuffer.append(text)
        }
    }

    private fun isOpeningReasoningTag(tag: String): Boolean {
        val lower = tag.lowercase()
        return lower == "<thought>" || lower == "<think>" || lower == "<reasoning>" || lower == "<thinking>" ||
            lower.startsWith("<thought ") || lower.startsWith("<think ") ||
            lower.startsWith("<reasoning ") || lower.startsWith("<thinking ")
    }

    private fun isClosingReasoningTag(tag: String): Boolean {
        val lower = tag.lowercase()
        return lower == "</thought>" || lower == "</think>" || lower == "</reasoning>" || lower == "</thinking>"
    }

    private fun isPotentialTagPrefix(prefix: String): Boolean {
        val lower = prefix.lowercase()
        if (REASONING_TAG_PREFIXES.any { it.startsWith(lower) }) return true
        return lower.startsWith("<thought ") || lower.startsWith("<think ") ||
            lower.startsWith("<reasoning ") || lower.startsWith("<thinking ")
    }

    fun classifyError(error: String, throwable: Throwable? = null): ErrorType {
        var current: Throwable? = throwable
        var hasTimeout = false
        var hasNetwork = false
        var hasAuth = false
        var hasRateLimit = false

        while (current != null) {
            val msg = current.message?.lowercase().orEmpty()
            val cls = current::class.simpleName?.lowercase().orEmpty()

            if ("timeout" in msg || "timeout" in cls || "deadline" in msg || "time out" in msg) hasTimeout = true
            if ("connect" in msg || "network" in msg || "unreachable" in msg || "unknownhost" in msg || "unknownhost" in cls) hasNetwork = true
            if ("401" in msg || "unauthorized" in msg || "api key" in msg || "forbidden" in msg || "403" in msg) hasAuth = true
            if ("429" in msg || "rate" in msg || "quota" in msg || "exhausted" in msg) hasRateLimit = true
            current = current.cause
        }

        if (hasAuth) return ErrorType.INVALID_KEY
        if (hasRateLimit) return ErrorType.RATE_LIMIT
        if (hasTimeout) return ErrorType.TIMEOUT
        if (hasNetwork) return ErrorType.NO_NETWORK

        val lower = error.lowercase()
        return when {
            "api key" in lower || "unauthorized" in lower || "401" in lower || "forbidden" in lower -> ErrorType.INVALID_KEY
            "timeout" in lower || "deadline" in lower || "time out" in lower -> ErrorType.TIMEOUT
            "rate" in lower || "429" in lower || "quota" in lower || "exhausted" in lower -> ErrorType.RATE_LIMIT
            "network" in lower || "connect" in lower || "unreachable" in lower || "unknownhost" in lower -> ErrorType.NO_NETWORK
            "no topic match" in lower || "no results for" in lower || "no clinical data" in lower -> ErrorType.NO_RESULTS
            else -> ErrorType.UNKNOWN
        }
    }

    companion object {
        const val INITIAL_STATUS_TEXT = "Initializing clinical core…"
        private const val STEP_SYNTHESIS_ID = "step_synthesis"
        private const val DEFAULT_FLUSH_INTERVAL_MS = 36L

        private val REASONING_TAG_PREFIXES = listOf(
            "<thought", "<think", "<reasoning", "<thinking",
            "</thought", "</think", "</reasoning", "</thinking"
        )
    }
}
