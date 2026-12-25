package com.clinref.app.domain.ai

import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicCacheControl
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.IncompleteStreamException
import ai.koog.prompt.streaming.StreamFrame
import com.clinref.app.data.DEFAULT_SEARCH_RESULTS
import com.clinref.app.data.GraphicContentResponse
import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.RERANK_SEARCH_POOL_SIZE
import com.clinref.app.data.RERANK_SEARCH_RESULTS
import com.clinref.app.data.SearchDao
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicSectionsResponse
import com.clinref.app.data.local.entity.MessageEntity
import com.clinref.app.domain.embeddings.HybridSearchRanker
import com.clinref.app.domain.embeddings.LexicalTopicCandidate
import com.clinref.app.domain.embeddings.LocalHybridOutcome
import com.clinref.app.domain.embeddings.LocalRetrievalTriage
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import com.clinref.shared.platform.PlatformLogger as Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Procedural two-stage clinical inquiry orchestrator.
 *
 * Implements an explicit two-stage pipeline:
 * - Stage 0: Small-talk classifier (immediate deterministic canned reply; zero LLM calls).
 * - Stage 1: Ephemeral evidence retrieval while-loop (tools bound, parallel execution, max 10 rounds).
 * - Stage 2: Closed-book clinical synthesis streaming (tools stripped, live word-by-word streaming).
 */
class ClinicalOrchestrator(
    private val medicalDatabaseTools: MedicalDatabaseTools,
    private val secureLogger: SecureLogger? = null,
    private val semanticRetrievalService: SemanticRetrievalService? = null
) {
    companion object {
        private const val TAG = "ClinicalOrchestrator"
        const val MAX_RETRIEVAL_ROUNDS = 10
        const val MAX_RERANK_RETRIEVAL_ROUNDS = 7
        const val MAX_CHAT_HISTORY_TURNS = 100
        private const val MAX_SUGGESTION_EXPANSIONS = 5
        private const val SUGGESTION_EXPANSION_LIMIT = 6
        private const val EXPANDED_RERANK_POOL_LIMIT = 35
        private val TOPIC_ID_NUM_REGEX = Regex("""\b\d+\b""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val SEARCH_CACHE_NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")
        private val SEARCH_CACHE_STOPWORDS = setOf(
            "a", "an", "and", "are", "as", "at", "by", "for", "from",
            "in", "into", "is", "of", "on", "or", "the", "to", "with"
        )

        internal fun normalizeSearchCacheKey(rawQuery: String): String {
            val lower = rawQuery.trim().lowercase()
            if (lower.isEmpty()) return ""
            val filtered = lower
                .split(SEARCH_CACHE_NON_ALNUM_REGEX)
                .filter { it.isNotBlank() && it !in SEARCH_CACHE_STOPWORDS }
                .distinct()
                .sorted()
            return if (filtered.isNotEmpty()) filtered.joinToString(" ") else lower
        }
    }

    private fun fetchSearchPool(query: String, limit: Int) =
        medicalDatabaseTools.searchTopics(query, limit).let { pooled ->
            if (pooled.results.isEmpty() && pooled.error.isNullOrBlank() && pooled.message.isBlank()) {
                medicalDatabaseTools.searchTopics(query)
            } else {
                pooled
            }
        }

    private data class ExpandedSearchPool(
        val candidates: List<SearchResultTopicItem>,
        val matchedSections: List<MatchedSectionHint>,
        val matchedTables: List<MatchedTableHint>
    )

    private fun expandCandidatesWithSuggestions(
        query: String,
        resp: SearchTopicsResponse
    ): ExpandedSearchPool {
        val merged = resp.results.toMutableList()
        val mergedSections = resp.matchedSections.toMutableList()
        val mergedTables = resp.matchedTables.toMutableList()
        val seenIds = merged.mapTo(HashSet()) { it.id }
        val seenSecKeys = mergedSections.mapTo(HashSet()) { it.topicId to it.sectionId }
        val seenTableIds = mergedTables.mapTo(HashSet()) { it.graphicId }

        val wordCount = query.trim().split(WHITESPACE_REGEX).count { it.isNotBlank() }
        val shouldExpand = resp.refine_with.isNotEmpty() &&
            (resp.matchType == "anchor_fallback" || wordCount <= 3)
        if (shouldExpand) {
            for (suggestion in resp.refine_with.take(MAX_SUGGESTION_EXPANSIONS)) {
                if (merged.size >= EXPANDED_RERANK_POOL_LIMIT) break
                val suggResp = try {
                    fetchSearchPool(suggestion, SUGGESTION_EXPANSION_LIMIT)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                if (!suggResp.error.isNullOrBlank()) continue
                for (item in suggResp.results) {
                    if (item.id.isNotBlank() && seenIds.add(item.id)) {
                        merged.add(item)
                        if (merged.size >= EXPANDED_RERANK_POOL_LIMIT) break
                    }
                }
                for (sec in suggResp.matchedSections) {
                    if (mergedSections.size >= 20) break
                    if (sec.topicId.isNotBlank() && sec.sectionId.isNotBlank() && seenSecKeys.add(sec.topicId to sec.sectionId)) {
                        mergedSections.add(sec)
                    }
                }
                for (tbl in suggResp.matchedTables) {
                    if (mergedTables.size >= 10) break
                    if (tbl.graphicId.isNotBlank() && seenTableIds.add(tbl.graphicId)) {
                        mergedTables.add(tbl)
                    }
                }
            }
        }
        fun addTopicCandidateIfMissing(id: String?, title: String?) {
            if (merged.size >= EXPANDED_RERANK_POOL_LIMIT) return
            val cleanId = id?.trim().orEmpty()
            val cleanTitle = title?.trim().orEmpty()
            if (cleanId.isNotEmpty() && cleanTitle.isNotEmpty() && seenIds.add(cleanId)) {
                merged.add(
                    SearchResultTopicItem(
                        id = cleanId,
                        title = cleanTitle,
                        type = MedicalDatabaseTools.inferTopicType(cleanTitle)
                    )
                )
            }
        }
        // Ensure topics surfaced by FTS section/table hints enter the rerank candidate pool
        for (sec in mergedSections) {
            if (merged.size >= EXPANDED_RERANK_POOL_LIMIT) break
            addTopicCandidateIfMissing(sec.topicId, sec.topicTitle)
        }
        for (tbl in mergedTables) {
            if (merged.size >= EXPANDED_RERANK_POOL_LIMIT) break
            addTopicCandidateIfMissing(tbl.parentTopicId, tbl.parentTopicTitle)
        }
        return ExpandedSearchPool(merged, mergedSections, mergedTables)
    }

    private fun recordFtsHintsForTopics(
        cache: TurnToolCache,
        matchedSections: List<MatchedSectionHint>,
        matchedTables: List<MatchedTableHint>
    ) {
        for (sec in matchedSections) {
            if (sec.topicId.isNotBlank() && sec.sectionId.isNotBlank()) {
                val tidKey = normalizeTopicIdKey(sec.topicId)
                val list = cache.matchedSectionsByTopic.getOrPut(tidKey) {
                    java.util.Collections.synchronizedList(mutableListOf())
                }
                synchronized(list) {
                    if (list.none { it.sectionId == sec.sectionId }) {
                        list.add(sec)
                    }
                }
            }
        }
        for (tbl in matchedTables) {
            val pid = tbl.parentTopicId?.takeIf { it.isNotBlank() } ?: continue
            val pidKey = normalizeTopicIdKey(pid)
            val list = cache.matchedTablesByTopic.getOrPut(pidKey) {
                java.util.Collections.synchronizedList(mutableListOf())
            }
            synchronized(list) {
                if (list.none { it.graphicId == tbl.graphicId }) {
                    list.add(tbl)
                }
            }
        }
    }

    data class ExecutionResult(
        val content: String,
        val topicRefs: List<TopicRef> = emptyList(),
        val graphicRefs: List<GraphicRef> = emptyList(),
        val tokenUsage: StreamingManager.TokenUsage = StreamingManager.TokenUsage()
    )

    private val json = AiJsonUtils.json

    suspend fun runTurn(
        question: String,
        patientProfile: PatientProfile,
        chatHistory: List<MessageEntity>,
        executor: PromptExecutor,
        model: LLModel,
        providerParams: LLMParams?,
        streamingManager: StreamingManager,
        isAnthropic: Boolean = false,
        decisionClient: DecisionClient? = null,
        decisionConfig: DecisionConfig? = null,
        turnId: String? = null
    ): ExecutionResult {
        val trimmedQuestion = question.trim()

        // ════════════════════════════════════════════════════════════════════
        // STAGE 0: Small Talk Gating
        // ════════════════════════════════════════════════════════════════════
        if (QuestionRouter.smallTalk(trimmedQuestion)) {
            Log.d(TAG, "Small talk detected: returning canned reply with zero LLM calls")
            val canned = QuestionRouter.CANNED_FALLBACK_REPLY
            streamingManager.onStreamingTextDelta(canned, turnId = turnId)
            val usage = StreamingManager.TokenUsage()
            streamingManager.onCompleted(canned, emptyList(), emptyList(), usage, turnId = turnId)
            return ExecutionResult(canned, emptyList(), emptyList(), usage)
        }

        val accumulator = TurnContextAccumulator(
            topicTitleResolver = { tid -> medicalDatabaseTools.getTopicTitle(tid) },
            sectionTitleResolver = { tid, sid -> medicalDatabaseTools.getSectionTitle(tid, sid) }
        )
        accumulator.setPatientProfile(patientProfile)
        accumulator.setUserQuestion(trimmedQuestion)

        var totalPromptTokens = 0
        var totalCompletionTokens = 0
        var decisionPromptTokens = 0
        val tokenLock = Any()
        val recordDecisionTokens: (Int) -> Unit = { tokens ->
            if (tokens > 0) {
                synchronized(tokenLock) {
                    decisionPromptTokens += tokens
                }
            }
        }

        // ════════════════════════════════════════════════════════════════════
        // STAGE 1: Ephemeral Evidence Retrieval Loop
        // ════════════════════════════════════════════════════════════════════
        val rerankConfig = if (decisionClient != null && decisionConfig?.enableRetrievalRerank == true) decisionConfig else null
        val rerankActive = rerankConfig != null
        val maxRetrievalRounds = if (rerankActive) MAX_RERANK_RETRIEVAL_ROUNDS else MAX_RETRIEVAL_ROUNDS
        val prefetchBudget = rerankConfig?.let { TurnPrefetchBudget(it) }
        val toolDescriptors = medicalDatabaseTools.asToolList().map { it.descriptor }
        val turnToolCache = TurnToolCache()
        var pendingDrugMonograph = false
        var pendingTableData = false
        var pendingAdditionalSource = false
        val pendingRelatedTopicIds = mutableSetOf<String>()
        val inspectedTopicIdsThisTurn = mutableSetOf<String>()

        // Pre-run local hybrid search + auto-prefetch BEFORE Stage 1 Call #1 (OFF mode only).
        // Cuts typical single-intent turns from 3 -> 2 LLM calls while keeping Stage 1 as gap-filler.
        val initialUserContent = if (!rerankActive && semanticRetrievalService?.isTier1Ready == true) {
            val preRun = preRunLocalHybridPrefetch(
                question = trimmedQuestion,
                accumulator = accumulator,
                cache = turnToolCache
            )
            if (preRun != null) {
                inspectedTopicIdsThisTurn.addAll(preRun.inspectedTopicIds)
                if (preRun.needsDrugMonograph) pendingDrugMonograph = true
                if (preRun.needsTableData) pendingTableData = true
                "$trimmedQuestion\n\n${preRun.manifest}"
            } else {
                trimmedQuestion
            }
        } else {
            trimmedQuestion
        }

        var currentRetrievalPrompt = buildInitialRetrievalPrompt(
            question = initialUserContent,
            patientProfile = patientProfile,
            chatHistory = chatHistory,
            providerParams = providerParams,
            isAnthropic = isAnthropic,
            rerankActive = rerankActive
        )

        var round = 0
        var emptyEvidenceRetries = 0
        val maxEmptyEvidenceRetries = 1

        while (round < maxRetrievalRounds) {
            round++
            Log.d(TAG, "Stage 1 Retrieval Round $round/$maxRetrievalRounds")

            val assistantMsg = try {
                executor.execute(currentRetrievalPrompt, model, toolDescriptors)
            } catch (e: Exception) {
                Log.e(TAG, "Retrieval LLM execution failed: ${e.message}")
                throw e
            }

            assistantMsg.metaInfo.let { meta ->
                val p = meta.inputTokensCount ?: 0
                val c = meta.outputTokensCount ?: 0
                totalPromptTokens += p
                totalCompletionTokens += c
                streamingManager.onLlmCallCompleted(p, c, p + c, turnId = turnId)
            }

            val toolCalls = assistantMsg.parts.filterIsInstance<MessagePart.Tool.Call>()
            if (toolCalls.isEmpty()) {
                if (!accumulator.hasEvidence && emptyEvidenceRetries < maxEmptyEvidenceRetries) {
                    emptyEvidenceRetries++
                    Log.w(TAG, "Stage 1 paused with zero evidence; issuing retrieval retry $emptyEvidenceRetries/$maxEmptyEvidenceRetries")
                    val pauseNotice = SystemPrompt.buildEvidenceGatePausePrompt(
                        accumulator.buildDiscoveredInventorySummary()
                    )
                    currentRetrievalPrompt = currentRetrievalPrompt.withMessages { oldMessages ->
                        oldMessages + assistantMsg + Message.User(content = pauseNotice, metaInfo = RequestMetaInfo.Empty)
                    }
                    continue
                }
                Log.d(TAG, "Stage 1 complete: Model requested zero further tool calls")
                break
            }

            // Execute all requested tool calls in parallel
            val executedResults = coroutineScope {
                toolCalls.mapIndexed { idx, tc ->
                    async {
                        val callId = tc.id?.takeIf { it.isNotBlank() }
                            ?: "call_${idx}_${kotlin.random.Random.nextLong().toString(16)}"
                        val outcome = executeSingleTool(
                            toolCall = tc,
                            callId = callId,
                            accumulator = accumulator,
                            streamingManager = streamingManager,
                            decisionClient = decisionClient,
                            decisionConfig = decisionConfig,
                            onDecisionTokens = recordDecisionTokens,
                            turnId = turnId,
                            cache = turnToolCache,
                            prefetchBudget = prefetchBudget
                        )
                        Triple(tc, callId, outcome)
                    }
                }.awaitAll()
            }

            // Synchronize callId across both assistant tool calls and user tool results
            val executedIterator = executedResults.iterator()
            val normalizedAssistantParts = assistantMsg.parts.map { part ->
                if (part is MessagePart.Tool.Call && executedIterator.hasNext()) {
                    val (_, assignedId, _) = executedIterator.next()
                    if (assignedId != part.id) part.copy(id = assignedId) else part
                } else {
                    part
                }
            }
            val normalizedAssistantMsg = assistantMsg.copy(parts = normalizedAssistantParts)

            // Append assistant tool calls and user tool results into ephemeral retrieval prompt
            val toolResultParts = executedResults.map { (tc, callId, outcome) ->
                MessagePart.Tool.Result(
                    id = callId,
                    tool = tc.tool,
                    output = outcome.resultJson
                )
            }
            val userToolMessage = Message.User(
                parts = toolResultParts,
                metaInfo = RequestMetaInfo.Empty
            )

            currentRetrievalPrompt = currentRetrievalPrompt.withMessages { oldMessages ->
                oldMessages + normalizedAssistantMsg + userToolMessage
            }

            // Update turn-level pending obligations across rounds so Round 2+ never short-circuits prematurely
            if (executedResults.any { it.third.satisfiedDrugMonograph }) {
                pendingDrugMonograph = false
            } else if (executedResults.any { it.third.needsDrugMonograph }) {
                pendingDrugMonograph = true
            }
            if (executedResults.any { it.third.satisfiedTableData || it.third.satisfiedDrugMonograph }) {
                pendingTableData = false
            } else if (executedResults.any { it.third.needsTableData }) {
                pendingTableData = true
            }
            val prevInspectedCount = inspectedTopicIdsThisTurn.size
            executedResults.forEach { (_, _, outcome) ->
                inspectedTopicIdsThisTurn.addAll(outcome.inspectedTopicIds)
                pendingRelatedTopicIds.removeAll(outcome.inspectedTopicIds)
            }
            executedResults.forEach { (_, _, outcome) ->
                val relId = outcome.dominantRelatedTopicId
                if (outcome.needsRelatedTopic && !relId.isNullOrBlank()) {
                    val normRelId = normalizeTopicIdKey(relId)
                    if (normRelId !in inspectedTopicIdsThisTurn) {
                        pendingRelatedTopicIds.add(normRelId)
                    }
                }
            }
            val addedNewSource = inspectedTopicIdsThisTurn.size > prevInspectedCount ||
                executedResults.any { it.third.satisfiedTableData }
            val roundNeedsAdditional = executedResults.any { it.third.needsAdditionalSource }
            pendingAdditionalSource = when {
                roundNeedsAdditional -> true
                addedNewSource && pendingAdditionalSource -> false
                else -> pendingAdditionalSource
            }

            // Short-circuit retrieval if every tool call resolved auto-prefetched/calc evidence with zero pending obligations
            val allPrefetched = executedResults.all { it.third.didPrefetch }
            val allSucceeded = executedResults.all { !it.third.hasError && !it.third.isEmptyResult }
            val noMonographNeeded = !pendingDrugMonograph
            val noRelatedTopicNeeded = pendingRelatedTopicIds.isEmpty()
            val noTableNeeded = !pendingTableData
            val noAdditionalSourceNeeded = !pendingAdditionalSource
            val canShortCircuit = decisionClient != null && decisionConfig?.autoPrefetch == true

            if (canShortCircuit && executedResults.isNotEmpty() && allPrefetched && allSucceeded && noMonographNeeded && noRelatedTopicNeeded && noTableNeeded && noAdditionalSourceNeeded && accumulator.hasEvidence) {
                Log.d(TAG, "Stage 1 all tool calls resolved prefetched evidence with zero pending requirements; short-circuiting directly to Stage 2")
                break
            }
        }

        // If no evidence exists after retrieval rounds and retry attempts, cleanly abstain
        if (!accumulator.hasEvidence) {
            Log.w(TAG, "Zero evidence retrieved after retrieval loop; returning canonical abstention")
            val abstention = SystemPrompt.CANONICAL_ABSTENTION
            streamingManager.onStreamingTextDelta(abstention, turnId = turnId)
            val decTokens = synchronized(tokenLock) { decisionPromptTokens }
            val usage = StreamingManager.TokenUsage(
                promptTokens = totalPromptTokens,
                completionTokens = totalCompletionTokens,
                totalTokens = totalPromptTokens + totalCompletionTokens + decTokens,
                toolTokens = decTokens
            )
            streamingManager.onCompleted(abstention, emptyList(), emptyList(), usage, turnId = turnId)
            return ExecutionResult(abstention, emptyList(), emptyList(), usage)
        }

        // ════════════════════════════════════════════════════════════════════
        // STAGE 2: Closed-Book Clinical Synthesis (Live Token Streaming)
        // ════════════════════════════════════════════════════════════════════
        streamingManager.onSynthesisStarting(turnId = turnId)

        val synthesisDirective = SystemPrompt.formatSynthesisPrompt(
            userQuestion = trimmedQuestion,
            turnContext = accumulator.buildTurnContext("")
        )

        val synthesisPrompt = buildSynthesisPrompt(
            synthesisDirective = synthesisDirective,
            chatHistory = chatHistory,
            providerParams = providerParams,
            isAnthropic = isAnthropic
        )

        var (draftText, stage2Usage) = streamSynthesisCall(synthesisPrompt, model, executor, streamingManager, turnId = turnId)
        totalPromptTokens += stage2Usage.promptTokens
        totalCompletionTokens += stage2Usage.completionTokens

        // If the model produced blank text (e.g. thinking budget exhaustion), fall back safely
        if (draftText.isBlank()) {
            Log.w(TAG, "Stage 2 produced blank synthesis (e.g. thinking budget exhaustion); falling back to canonical abstention")
            draftText = SystemPrompt.CANONICAL_ABSTENTION
            streamingManager.onStreamingTextDelta(draftText, turnId = turnId)
        }

        val finalContext = accumulator.buildTurnContext(draftText)
        val decTokens = synchronized(tokenLock) { decisionPromptTokens }
        val totalUsage = StreamingManager.TokenUsage(
            promptTokens = totalPromptTokens,
            completionTokens = totalCompletionTokens,
            totalTokens = totalPromptTokens + totalCompletionTokens + decTokens,
            toolTokens = decTokens
        )

        streamingManager.onCompleted(
            result = draftText,
            topicRefs = finalContext.topicRefs,
            graphicRefs = finalContext.graphicRefs,
            usage = totalUsage,
            turnId = turnId
        )
        return ExecutionResult(
            content = draftText,
            topicRefs = finalContext.topicRefs,
            graphicRefs = finalContext.graphicRefs,
            tokenUsage = totalUsage
        )
    }

    private suspend fun streamSynthesisCall(
        prompt: Prompt,
        model: LLModel,
        executor: PromptExecutor,
        streamingManager: StreamingManager,
        turnId: String? = null
    ): Pair<String, StreamingManager.TokenUsage> {
        val textAccumulator = StringBuilder()
        var usage = StreamingManager.TokenUsage()
        var streamCompleted = false

        try {
            val streamFlow: Flow<StreamFrame> = executor.executeStreaming(prompt, model, emptyList())
            streamFlow.collect { frame ->
                when (frame) {
                    is StreamFrame.TextDelta -> {
                        textAccumulator.append(frame.text)
                        streamingManager.onStreamingTextDelta(frame.text, turnId = turnId)
                    }
                    is StreamFrame.ReasoningDelta -> {
                        frame.text?.let { streamingManager.onStreamingReasoningDelta(it, turnId = turnId) }
                    }
                    is StreamFrame.End -> {
                        streamCompleted = true
                        streamingManager.onStreamingEnd(turnId = turnId)
                        frame.metaInfo.let { meta ->
                            val p = meta.inputTokensCount ?: 0
                            val c = meta.outputTokensCount ?: 0
                            usage = StreamingManager.TokenUsage(p, c, p + c)
                            streamingManager.onLlmCallCompleted(p, c, p + c, turnId = turnId)
                        }
                    }
                    else -> {}
                }
            }
        } catch (e: IncompleteStreamException) {
            Log.w(TAG, "Stream completed without End frame: ${e.message}. Executing non-streaming synthesis fallback.")
            return fallbackNonStreamingSynthesis(
                prompt = prompt,
                model = model,
                executor = executor,
                streamingManager = streamingManager,
                turnId = turnId
            )
        }

        val cleaned = ReasoningTokenSanitizer.stripReasoning(textAccumulator.toString())
        if (!streamCompleted && cleaned.isBlank()) {
            Log.w(TAG, "Stream ended without completion frame and produced blank clinical text. Executing non-streaming synthesis fallback.")
            return fallbackNonStreamingSynthesis(
                prompt = prompt,
                model = model,
                executor = executor,
                streamingManager = streamingManager,
                turnId = turnId
            )
        }

        if (!streamCompleted) {
            streamingManager.onStreamingEnd(turnId = turnId)
        }

        return cleaned to usage
    }

    private suspend fun fallbackNonStreamingSynthesis(
        prompt: Prompt,
        model: LLModel,
        executor: PromptExecutor,
        streamingManager: StreamingManager,
        turnId: String? = null
    ): Pair<String, StreamingManager.TokenUsage> {
        streamingManager.onSynthesisStarting(turnId = turnId)
        val assistantResponse: Message.Assistant = executor.execute(prompt, model, emptyList())
        val rawContent = assistantResponse.textContent()
        val meta = assistantResponse.metaInfo
        val p = meta.inputTokensCount ?: 0
        val c = meta.outputTokensCount ?: 0
        val fallbackUsage = StreamingManager.TokenUsage(p, c, p + c)

        if (rawContent.isNotBlank()) {
            streamingManager.onStreamingTextDelta(rawContent, turnId = turnId)
        }
        streamingManager.onStreamingEnd(turnId = turnId)
        streamingManager.onLlmCallCompleted(p, c, p + c, turnId = turnId)

        val cleaned = ReasoningTokenSanitizer.stripReasoning(rawContent)
        return cleaned to fallbackUsage
    }

    private data class ToolExecutionOutcome(
        val resultJson: String,
        val canonicalTool: String,
        val didPrefetch: Boolean = false,
        val needsDrugMonograph: Boolean = false,
        val satisfiedDrugMonograph: Boolean = false,
        val needsTableData: Boolean = false,
        val satisfiedTableData: Boolean = false,
        val needsAdditionalSource: Boolean = false,
        val needsRelatedTopic: Boolean = false,
        val dominantRelatedTopicId: String? = null,
        val inspectedTopicIds: Set<String> = emptySet(),
        val hasError: Boolean = false,
        val isEmptyResult: Boolean = false,
        val isEvidenceProducer: Boolean = false
    )

    private data class ChainedCandidateResult(
        val candidateId: String,
        val isTable: Boolean,
        val isDrug: Boolean,
        val isCalc: Boolean,
        val deferredCalls: List<Triple<String, String, String>>,
        val didPrefetch: Boolean,
        val isEvidenceProducer: Boolean,
        val needsDrug: Boolean,
        val needsRelatedTopic: Boolean = false,
        val needsAdditionalSource: Boolean = false,
        val hasFetchedTable: Boolean = false,
        val dominantRelatedTopic: RankedItem? = null,
        val previewSectionsMarkdown: String? = null,
        val previewTablesMarkdown: String? = null
    )

    private fun buildPrefetchedPreview(
        sectionsMarkdown: String?,
        tablesMarkdown: String?,
        needsDrugMonograph: Boolean
    ): String? = if (needsDrugMonograph) {
        val combined = listOfNotNull(
            sectionsMarkdown?.trim()?.takeIf { it.isNotBlank() },
            tablesMarkdown?.trim()?.takeIf { it.isNotBlank() }
        ).joinToString("\n\n")
        combined.take(2500).trim().ifBlank { null }
    } else {
        DecisionGates.buildPrefetchedDigest(sectionsMarkdown, tablesMarkdown)
    }

    private class TurnPrefetchBudget(private val config: DecisionConfig) {
        private val lock = Any()
        private val prefetchedIds = mutableSetOf<String>()

        fun tryAllocate(id: String): Boolean = synchronized(lock) {
            if (id in prefetchedIds) return true
            if (prefetchedIds.size >= config.maxPrefetchedTopicsPerTurn) return false
            prefetchedIds.add(id)
            true
        }

        fun release(id: String) = synchronized(lock) {
            prefetchedIds.remove(id)
        }
    }

    private class TurnToolCache {
        val searchCache = java.util.concurrent.ConcurrentHashMap<String, ToolExecutionOutcome>()
        val overviewCache = java.util.concurrent.ConcurrentHashMap<String, ToolExecutionOutcome>()
        val graphicCache = java.util.concurrent.ConcurrentHashMap<String, ToolExecutionOutcome>()
        val sectionCache = java.util.concurrent.ConcurrentHashMap<String, ToolExecutionOutcome>()
        val summaryRecSectionByTopic = java.util.concurrent.ConcurrentHashMap<String, String>()
        val summaryRecResponseByTopic = java.util.concurrent.ConcurrentHashMap<String, TopicSectionsResponse>()
        val drugTopicIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val tableDataTopicIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val matchedSectionsByTopic = java.util.concurrent.ConcurrentHashMap<String, MutableList<MatchedSectionHint>>()
        val matchedTablesByTopic = java.util.concurrent.ConcurrentHashMap<String, MutableList<MatchedTableHint>>()
        val searchQueryByTopic = java.util.concurrent.ConcurrentHashMap<String, String>()
        val queryEmbeddingByText = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
        @kotlin.concurrent.Volatile
        var lastTriage: LocalRetrievalTriage? = null
    }

    private suspend fun getOrEmbedTurnQuery(
        embedText: String,
        cache: TurnToolCache
    ): FloatArray? {
        val service = semanticRetrievalService ?: return null
        if (!service.isTier1Ready) return null
        val key = embedText.trim().lowercase()
        if (key.isEmpty()) return null
        cache.queryEmbeddingByText[key]?.let { return it }
        val vec = service.embedSearchVector768(embedText.trim()) ?: return null
        cache.queryEmbeddingByText[key] = vec
        return vec
    }

    private fun buildLocalPrefetchManifest(
        candidateTopics: List<SearchResultTopicItem>,
        prefetchedSections: List<PrefetchedSectionEntry>,
        prefetchedTables: List<PrefetchedTableEntry>,
        triage: LocalRetrievalTriage,
        excerptChars: Int
    ): String = buildString {
        appendLine("<local_prefetch_manifest>")
        appendLine("maxTopicSim=${"%.3f".format(triage.maxTopicSim)} lowConfidence=${triage.isLowConfidence} needsDrugMonograph=${triage.needsDrugMonograph} needsTableData=${triage.needsTableData && prefetchedTables.isEmpty()}")
        if (candidateTopics.isNotEmpty()) {
            appendLine("candidates:")
            candidateTopics.take(8).forEach { appendLine("- ${it.id}: ${it.title}") }
        }
        if (prefetchedSections.isNotEmpty()) {
            appendLine("prefetched_sections (already loaded for Stage 2 — do NOT re-fetch):")
            prefetchedSections.forEach { sec ->
                appendLine("- topicId=${sec.topicId} (${sec.topicTitle}) sectionId=${sec.sectionId} heading=${sec.heading}")
                if (sec.excerpt.isNotBlank()) {
                    appendLine("  excerpt: ${sec.excerpt.take(excerptChars).replace('\n', ' ')}")
                }
            }
        }
        if (prefetchedTables.isNotEmpty()) {
            appendLine("prefetched_tables (already loaded for Stage 2 — do NOT re-fetch):")
            prefetchedTables.forEach { tbl ->
                appendLine("- graphicId=${tbl.graphicId} title=${tbl.title}")
                if (tbl.excerpt.isNotBlank()) {
                    appendLine("  excerpt: ${tbl.excerpt.take(excerptChars).replace('\n', ' ')}")
                }
            }
        }
        append("</local_prefetch_manifest>")
    }

    private data class PrefetchedSectionEntry(
        val topicId: String,
        val topicTitle: String,
        val sectionId: String,
        val heading: String,
        val excerpt: String
    )

    private data class PrefetchedTableEntry(
        val graphicId: String,
        val title: String,
        val excerpt: String
    )

    private data class PreRunLocalPrefetchResult(
        val manifest: String,
        val inspectedTopicIds: Set<String>,
        val needsDrugMonograph: Boolean,
        val needsTableData: Boolean
    )

    /**
     * Extract per-section excerpts cleanly from [TopicSectionsResponse.markdown] so
     * sections 2–6 are never clipped off by a single global `.take(450)`.
     *
     * Matches `MedicalDatabaseTools`'s `=== Section: $sid ===` delimiters first (mirroring
     * `TurnContextAccumulator.extractSectionText` and Python `hybrid_retrieval.py`), stripping
     * the header even for single-section batches so subsumption stub checks always match.
     * Falls back to `### ` headings when `=== Section: ` markers are absent.
     */
    private fun extractSectionExcerpts(
        markdown: String,
        sectionIds: List<String>,
        sectionTitles: Map<String, String>
    ): Map<String, String> {
        if (sectionIds.isEmpty() || markdown.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>(sectionIds.size)

        if (markdown.contains("=== Section: ")) {
            for (sid in sectionIds) {
                val marker = "=== Section: $sid ==="
                val start = markdown.indexOf(marker)
                if (start == -1) continue
                val textStart = start + marker.length
                val next = markdown.indexOf("=== Section: ", textStart)
                val block = (if (next != -1) markdown.substring(textStart, next) else markdown.substring(textStart)).trim()
                if (block.isNotEmpty()) {
                    out[sid] = block
                }
            }
            if (out.isNotEmpty()) return out
        }

        if (sectionIds.size == 1) {
            return mapOf(sectionIds.first() to markdown.trim())
        }
        val blocks = markdown.split(Regex("""(?m)^(?=###\s+)"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        for (sid in sectionIds) {
            val title = sectionTitles[sid]?.trim().orEmpty()
            val matched = if (title.isNotEmpty()) {
                blocks.firstOrNull { it.contains(title, ignoreCase = true) }
            } else null
            if (matched != null) {
                out[sid] = matched
            }
        }
        if (out.size < sectionIds.size) {
            val used = out.values.toSet()
            val remainingBlocks = blocks.filter { it !in used }
            var cursor = 0
            for (sid in sectionIds) {
                if (sid !in out) {
                    val fallback = remainingBlocks.getOrNull(cursor++) ?: markdown.trim()
                    out[sid] = fallback
                }
            }
        }
        return out
    }

    private suspend fun preRunLocalHybridPrefetch(
        question: String,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache
    ): PreRunLocalPrefetchResult? {
        val service = semanticRetrievalService ?: return null
        if (!service.isTier1Ready || question.isBlank()) return null
        val resp = try {
            medicalDatabaseTools.searchTopics(question)
        } catch (_: Exception) {
            return null
        }
        if (!resp.error.isNullOrBlank()) return null

        val local = executeLocalHybridOffModeSearch(
            query = question,
            resp = resp,
            accumulator = accumulator,
            cache = cache
        ) ?: return null

        // Record every prefetched call directly into TurnContextAccumulator so Stage 2 sees it immediately.
        local.deferredCalls.forEachIndexed { idx, (toolName, argsJson, resJson) ->
            val callId = "local_prefetch_${idx}_${toolName}"
            accumulator.onToolCallStarting(callId, argsJson)
            accumulator.onToolCallCompleted(
                toolCallId = callId,
                toolName = toolName,
                result = resJson,
                success = true,
                toolArgs = argsJson
            )
        }
        // Cache the pre-run search result so Stage 1 doesn't re-run the exact same query.
        val searchKey = normalizeSearchCacheKey(question)
        if (searchKey.isNotBlank()) {
            cache.searchCache[searchKey] = ToolExecutionOutcome(
                resultJson = local.resultJson,
                canonicalTool = "searchTopics",
                didPrefetch = local.didPrefetch,
                needsDrugMonograph = local.outcome.triage.needsDrugMonograph,
                satisfiedDrugMonograph = local.satisfiedDrugMonograph,
                needsTableData = local.outcome.triage.needsTableData && !local.hasFetchedTable,
                satisfiedTableData = local.hasFetchedTable,
                inspectedTopicIds = local.inspectedTopicIds,
                hasError = false,
                isEmptyResult = local.isEmptyResult,
                isEvidenceProducer = local.didPrefetch
            )
        }
        return PreRunLocalPrefetchResult(
            manifest = local.manifest,
            inspectedTopicIds = local.inspectedTopicIds,
            needsDrugMonograph = local.outcome.triage.needsDrugMonograph && !local.satisfiedDrugMonograph,
            needsTableData = local.outcome.triage.needsTableData && !local.hasFetchedTable
        )
    }

    private suspend fun executeLocalHybridOffModeSearch(
        query: String,
        resp: SearchTopicsResponse,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache
    ): LocalHybridOffResult? {
        val service = semanticRetrievalService ?: return null
        if (!service.isTier1Ready) return null

        // Always embed the exact query string for this call (pre-run passes full question;
        // parallel Stage 1 calls pass distinct entity queries — zero race, zero English regexes).
        val queryVec = getOrEmbedTurnQuery(query, cache) ?: return null

        val lexicalCandidates = resp.results.map { LexicalTopicCandidate(it.id, it.title) }
        val matchType = SearchDao.SearchMatchType.entries.firstOrNull {
            it.name.equals(resp.matchType, ignoreCase = true)
        } ?: if (resp.results.isEmpty()) SearchDao.SearchMatchType.EMPTY else SearchDao.SearchMatchType.MULTI_TOKEN

        val outcome = service.rerankTopicsAndSections(
            lexical = lexicalCandidates,
            matchType = matchType,
            queryVec768 = queryVec
        )
        cache.lastTriage = outcome.triage

        // Build fused results (fall back cleanly when lexical returned EMPTY and confidence passes advisory gate).
        val titleById = resp.results.associateBy({ it.id }, { it.title })
        val fusedItems = if (resp.results.isNotEmpty() || !outcome.triage.isLowConfidence) {
            outcome.rankedTopicIds.take(DEFAULT_SEARCH_RESULTS).mapNotNull { tid ->
                val title = titleById[tid]
                    ?: outcome.topicHitsById[tid]?.title
                    ?: medicalDatabaseTools.getTopicTitle(tid)
                    ?: return@mapNotNull null
                SearchResultTopicItem(id = tid, title = title)
            }
        } else {
            emptyList()
        }

        // Merge semantic Tier-2 section hits into response hints (keeping M1 hits too).
        val mergedSections = ArrayList<MatchedSectionHint>()
        val seenSecs = HashSet<Pair<String, String>>()
        for (sec in outcome.topSections) {
            val sid = sec.sectionId ?: continue
            if (seenSecs.add(sec.topicId to sid)) {
                mergedSections.add(
                    MatchedSectionHint(
                        topicId = sec.topicId,
                        topicTitle = sec.title,
                        sectionId = sid,
                        heading = sec.heading,
                        snippet = ""
                    )
                )
            }
        }
        for (sec in resp.matchedSections) {
            if (seenSecs.add(sec.topicId to sec.sectionId)) {
                mergedSections.add(sec)
            }
        }

        // Merge M1 linked/AND tables FIRST (gated by semantic floor), then semantic 768-d tables.
        val m1TableIds = resp.matchedTables.map { it.graphicId }
        val m1TableSet = m1TableIds.toSet()
        val m1TableScores = if (m1TableIds.isNotEmpty()) service.scoreTablesById(m1TableIds, queryVec) else emptyMap()
        val filteredM1TableIds = m1TableIds.filter { gid ->
            val sc = m1TableScores[gid]
            sc != null && sc < service.config.m1TableMinSemanticScore
        }
        val selectedTableIds = HybridSearchRanker.selectPrefetchTables(
            m1MatchedTableIds = m1TableIds,
            semanticTables = outcome.topTables,
            needsTableData = outcome.triage.needsTableData,
            config = service.config,
            m1TableScores = m1TableScores
        )
        val m1TableById = resp.matchedTables.associateBy { it.graphicId }
        val semTableById = outcome.topTables.associateBy { it.id }
        val mergedTables = ArrayList<MatchedTableHint>()
        val seenTables = HashSet<String>()
        for (gid in selectedTableIds) {
            if (seenTables.add(gid)) {
                val hint = m1TableById[gid] ?: semTableById[gid]?.let {
                    MatchedTableHint(graphicId = gid, title = it.title, parentTopicId = null, parentTopicTitle = null, snippet = "")
                }
                if (hint != null) mergedTables.add(hint)
            }
        }
        for (tbl in resp.matchedTables) {
            if (seenTables.add(tbl.graphicId)) mergedTables.add(tbl)
        }

        recordFtsHintsForTopics(cache, mergedSections, mergedTables)

        // Local auto-prefetch (zero DecisionClient call) when confidence clears advisory gate.
        // Seeds sectionCache, graphicCache, inspectedTopicIds, and satisfiedDrugMonograph so Stage 1 never re-fetches!
        val deferredCalls = mutableListOf<Triple<String, String, String>>()
        val prefetchedSectionEntries = mutableListOf<PrefetchedSectionEntry>()
        val prefetchedTableEntries = mutableListOf<PrefetchedTableEntry>()
        val inspectedIds = mutableSetOf<String>()
        var satisfiedDrug = false
        var didPrefetchAny = false

        if (!outcome.triage.isLowConfidence) {
            val secGroups = outcome.topSections
                .filter { !it.sectionId.isNullOrBlank() }
                .groupBy { it.topicId }
            for ((tid, hits) in secGroups) {
                val normTid = normalizeTopicIdKey(tid)
                val sids = hits.mapNotNull { it.sectionId }.distinct()
                if (sids.isEmpty()) continue
                val secCacheKey = sectionCacheKey(normTid, sids)
                if (cache.sectionCache.containsKey(secCacheKey)) {
                    inspectedIds.add(normTid)
                    continue
                }
                val secResp = medicalDatabaseTools.getTopicSectionsText(tid, sids)
                if (secResp.error.isNullOrBlank() && secResp.markdown.isNotBlank()) {
                    val argsJson = json.encodeToString(
                        buildJsonObject {
                            put("topicId", JsonPrimitive(tid))
                            put("sectionIds", buildJsonArray { sids.forEach { add(JsonPrimitive(it)) } })
                        }
                    )
                    val encoded = json.encodeToString(secResp)
                    deferredCalls.add(Triple("getTopicSectionsText", argsJson, encoded))
                    cache.sectionCache[secCacheKey] = ToolExecutionOutcome(
                        resultJson = encoded,
                        canonicalTool = "getTopicSectionsText",
                        didPrefetch = true,
                        inspectedTopicIds = setOf(normTid),
                        isEvidenceProducer = true
                    )
                    inspectedIds.add(normTid)
                    if (hits.any { it.subtype.startsWith("drug_") }) {
                        satisfiedDrug = true
                    }
                    val excerpts = extractSectionExcerpts(secResp.markdown, sids, secResp.sectionTitles)
                    hits.distinctBy { it.sectionId }.forEach { h ->
                        val sid = h.sectionId ?: return@forEach
                        val excerptText = excerpts[sid].orEmpty()
                        // Belt-and-suspenders: omit subsumption stubs from manifest listing.
                        if (excerptText.trimStart().startsWith("(Content included in section [")) return@forEach
                        prefetchedSectionEntries.add(
                            PrefetchedSectionEntry(
                                topicId = tid,
                                topicTitle = secResp.topicTitle.ifBlank { h.title },
                                sectionId = sid,
                                heading = secResp.sectionTitles[sid] ?: h.heading,
                                excerpt = excerptText
                            )
                        )
                    }
                    didPrefetchAny = true
                }
            }
            for (gid in selectedTableIds) {
                if (cache.graphicCache.containsKey(gid)) continue
                val gfxResp = medicalDatabaseTools.getGraphicContent(gid)
                if (gfxResp.error.isNullOrBlank() && gfxResp.markdown.isNotBlank()) {
                    val argsJson = json.encodeToString(
                        buildJsonObject {
                            put("graphicId", JsonPrimitive(gid))
                        }
                    )
                    val encoded = json.encodeToString(gfxResp)
                    deferredCalls.add(Triple("getGraphicContent", argsJson, encoded))
                    cache.graphicCache[gid] = ToolExecutionOutcome(
                        resultJson = encoded,
                        canonicalTool = "getGraphicContent",
                        didPrefetch = true,
                        satisfiedTableData = true,
                        isEvidenceProducer = true
                    )
                    prefetchedTableEntries.add(
                        PrefetchedTableEntry(
                            graphicId = gid,
                            title = gfxResp.title,
                            excerpt = gfxResp.markdown.trim()
                        )
                    )
                    didPrefetchAny = true
                }
            }
        }

        val finalItems = fusedItems.ifEmpty { resp.results.take(DEFAULT_SEARCH_RESULTS) }
        val secSummary = if (prefetchedSectionEntries.isEmpty()) "none" else prefetchedSectionEntries.joinToString(", ") {
            "${it.topicId}#${it.sectionId} (${it.excerpt.length}c)"
        }
        val tblSummary = if (prefetchedTableEntries.isEmpty()) "none" else prefetchedTableEntries.joinToString(", ") {
            val tag = if (it.graphicId in m1TableSet) "[M1]" else ""
            "${it.graphicId}$tag (${it.excerpt.length}c)"
        }
        val filteredSummary = if (filteredM1TableIds.isEmpty()) "" else {
            " | filteredM1=" + filteredM1TableIds.joinToString(",") { gid ->
                "$gid(${"%.3f".format(m1TableScores[gid] ?: 0f)})"
            }
        }
        val gateNote = if (outcome.triage.isLowConfidence) " [Prefetch Gated: lowConf]" else ""
        Log.i(
            TAG,
            "[local_prefetch]$gateNote maxTopicSim=${"%.3f".format(outcome.triage.maxTopicSim)} " +
                "lowConf=${outcome.triage.isLowConfidence} drug=${outcome.triage.needsDrugMonograph} " +
                "table=${outcome.triage.needsTableData} preg=${outcome.triage.isPregnancyOrLactation} " +
                "ped=${outcome.triage.isPediatric} match=${resp.matchType} | " +
                "sections(${prefetchedSectionEntries.size})=[$secSummary] | " +
                "tables(${prefetchedTableEntries.size})=[$tblSummary]$filteredSummary"
        )
        val updatedResp = resp.copy(
            results = finalItems,
            matchedSections = mergedSections.take(8),
            matchedTables = mergedTables.take(6)
        )
        val manifest = buildLocalPrefetchManifest(
            candidateTopics = finalItems,
            prefetchedSections = prefetchedSectionEntries,
            prefetchedTables = prefetchedTableEntries,
            triage = outcome.triage,
            excerptChars = service.config.previewExcerptCharsPerItem
        )
        val baseObj = json.parseToJsonElement(json.encodeToString(updatedResp)) as JsonObject
        val enrichedObj = buildJsonObject {
            baseObj.forEach { (k, v) -> put(k, v) }
            put("autoPrefetched", JsonPrimitive(didPrefetchAny))
            put("needsDrugMonograph", JsonPrimitive(outcome.triage.needsDrugMonograph && !satisfiedDrug))
            put("needsTableData", JsonPrimitive(outcome.triage.needsTableData && prefetchedTableEntries.isEmpty()))
            put("lowConfidence", JsonPrimitive(outcome.triage.isLowConfidence))
            if (prefetchedSectionEntries.isNotEmpty() || prefetchedTableEntries.isNotEmpty()) {
                put("prefetchedPreview", JsonPrimitive(manifest))
            }
        }
        return LocalHybridOffResult(
            resultJson = json.encodeToString(JsonObject.serializer(), enrichedObj),
            manifest = manifest,
            outcome = outcome,
            deferredCalls = deferredCalls,
            inspectedTopicIds = inspectedIds,
            satisfiedDrugMonograph = satisfiedDrug,
            didPrefetch = didPrefetchAny,
            hasFetchedTable = prefetchedTableEntries.isNotEmpty(),
            isEmptyResult = updatedResp.results.isEmpty()
        )
    }

    private data class LocalHybridOffResult(
        val resultJson: String,
        val manifest: String,
        val outcome: LocalHybridOutcome,
        val deferredCalls: List<Triple<String, String, String>>,
        val inspectedTopicIds: Set<String>,
        val satisfiedDrugMonograph: Boolean,
        val didPrefetch: Boolean,
        val hasFetchedTable: Boolean,
        val isEmptyResult: Boolean
    )

    private fun normalizeTopicIdKey(rawTopicId: String): String =
        DecisionGates.normalizeTopicId(rawTopicId)

    private fun resolveTopicMatchedSections(
        topicId: String,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache
    ): List<MatchedSectionHint> {
        val normId = normalizeTopicIdKey(topicId)
        val searchQuery = cache.searchQueryByTopic[normId]
            ?: cache.searchQueryByTopic[topicId]
            ?: ""
        val scoped = medicalDatabaseTools.searchTopicSectionsFts(
            topicId = normId,
            question = accumulator.question,
            searchQuery = searchQuery
        )
        val globalRaw = cache.matchedSectionsByTopic[normId] ?: cache.matchedSectionsByTopic[topicId]
        val globalForTopic = globalRaw?.let { synchronized(it) { it.toList() } }.orEmpty()
        if (scoped.isEmpty()) return globalForTopic
        if (globalForTopic.isEmpty()) return scoped
        val merged = ArrayList<MatchedSectionHint>(scoped.size + globalForTopic.size)
        val seen = HashSet<String>()
        for (h in scoped + globalForTopic) {
            if (h.sectionId.isNotBlank() && seen.add(h.sectionId)) {
                merged.add(h)
            }
        }
        return merged
    }

    private fun sectionCacheKey(topicId: String, sectionIds: List<String>): String =
        "$topicId:${sectionIds.sorted().joinToString(",")}"

    private fun indexOverviewMetadata(
        topicId: String,
        resp: com.clinref.app.data.TopicOverviewResponse,
        cache: TurnToolCache
    ): String? {
        val isCalc = resp.topicType.equals("calc", ignoreCase = true)
        val isDrug = resp.topicType.equals("drug", ignoreCase = true)
        if (isDrug) {
            cache.drugTopicIds.add(topicId)
            return null
        }
        if (isCalc) return null
        return resp.sections.firstOrNull { DecisionGates.isSummaryAndRecommendationsTitle(it.title) }
            ?.id
            ?.takeIf { it.isNotBlank() }
            ?.also { cache.summaryRecSectionByTopic[topicId] = it }
    }

    private fun fetchSectionsReusingCachedSr(
        topicId: String,
        sectionIds: List<String>,
        cache: TurnToolCache?
    ): TopicSectionsResponse {
        val normId = normalizeTopicIdKey(topicId)
        val srId = cache?.summaryRecSectionByTopic?.get(normId) ?: cache?.summaryRecSectionByTopic?.get(topicId)
        val cachedSr = cache?.summaryRecResponseByTopic?.get(normId) ?: cache?.summaryRecResponseByTopic?.get(topicId)
        if (srId != null && cachedSr != null && srId in sectionIds) {
            val remainingIds = sectionIds.filter { it != srId }
            if (remainingIds.isEmpty()) {
                return cachedSr
            }
            val otherResp = medicalDatabaseTools.getTopicSectionsText(topicId, remainingIds)
            if (!otherResp.error.isNullOrBlank()) {
                return otherResp
            }
            return TopicSectionsResponse(
                topicId = otherResp.topicId.ifBlank { cachedSr.topicId },
                topicTitle = otherResp.topicTitle.ifBlank { cachedSr.topicTitle },
                sectionTitles = otherResp.sectionTitles + cachedSr.sectionTitles,
                markdown = listOf(otherResp.markdown, cachedSr.markdown)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n"),
                invalidSections = otherResp.invalidSections,
                omittedSections = otherResp.omittedSections
            )
        }
        return medicalDatabaseTools.getTopicSectionsText(topicId, sectionIds)
    }

    private fun fetchAndCacheSections(
        topicId: String,
        sectionIds: List<String>,
        cache: TurnToolCache
    ): ToolExecutionOutcome {
        val normId = normalizeTopicIdKey(topicId)
        val resp = fetchSectionsReusingCachedSr(topicId, sectionIds, cache)
        val encoded = json.encodeToString(resp)
        val hasError = !resp.error.isNullOrBlank()
        val isEmptyResult = resp.markdown.isBlank()
        val isEvidenceProducer = resp.markdown.isNotBlank()
        val outcome = ToolExecutionOutcome(
            resultJson = encoded,
            canonicalTool = "getTopicSectionsText",
            didPrefetch = false,
            inspectedTopicIds = if (!hasError && normId.isNotBlank()) setOf(normId) else emptySet(),
            hasError = hasError,
            isEmptyResult = isEmptyResult,
            isEvidenceProducer = isEvidenceProducer
        )
        if (!hasError) {
            cache.sectionCache[sectionCacheKey(normId, sectionIds)] = outcome
        }
        return outcome
    }

    private fun fetchAndCacheGraphic(
        graphicId: String,
        cleanGid: String,
        cache: TurnToolCache
    ): ToolExecutionOutcome {
        val resp = medicalDatabaseTools.getGraphicContent(graphicId)
        val encoded = json.encodeToString(resp)
        val hasError = !resp.error.isNullOrBlank()
        val isEmptyResult = resp.markdown.isBlank()
        val isEvidenceProducer = resp.markdown.isNotBlank()
        val outcome = ToolExecutionOutcome(
            resultJson = encoded,
            canonicalTool = "getGraphicContent",
            didPrefetch = false,
            satisfiedTableData = isEvidenceProducer,
            hasError = hasError,
            isEmptyResult = isEmptyResult,
            isEvidenceProducer = isEvidenceProducer
        )
        if (!hasError) {
            cache.graphicCache[cleanGid] = outcome
        }
        return outcome
    }

    private suspend fun executeSingleTool(
        toolCall: MessagePart.Tool.Call,
        callId: String,
        accumulator: TurnContextAccumulator,
        streamingManager: StreamingManager,
        decisionClient: DecisionClient? = null,
        decisionConfig: DecisionConfig? = null,
        onDecisionTokens: (Int) -> Unit = {},
        turnId: String? = null,
        cache: TurnToolCache = TurnToolCache(),
        prefetchBudget: TurnPrefetchBudget? = null
    ): ToolExecutionOutcome {
        val canonicalName = AiJsonUtils.normalizeToolName(toolCall.tool)
        val argsStr = toolCall.args.ifBlank { toolCall.argsJson.toString() }
        var effectiveArgs = AiJsonUtils.extractJsonString(argsStr).ifBlank { argsStr }

        accumulator.onToolCallStarting(callId, effectiveArgs)
        streamingManager.onToolCallStarting(canonicalName, effectiveArgs, callId, turnId = turnId)

        var deferredPrefetchCalls = emptyList<Triple<String, String, String>>() // toolName, argsJson, resultJson
        var didPrefetch = false
        var needsDrugMonograph = false
        var satisfiedDrugMonograph = false
        var needsTableData = false
        var satisfiedTableData = false
        var needsAdditionalSource = false
        var needsRelatedTopic = false
        var dominantRelatedTopicId: String? = null
        var inspectedTopicIds = emptySet<String>()
        var hasError = false
        var isEmptyResult = false
        var isEvidenceProducer = false

        val resultJson = try {
            when (canonicalName) {
                "searchTopics" -> {
                    val query = extractQueryArg(effectiveArgs)
                    val searchCacheKey = normalizeSearchCacheKey(query)
                    val cached = cache.searchCache[searchCacheKey]
                    if (cached != null) {
                        hasError = cached.hasError
                        isEmptyResult = cached.isEmptyResult
                        didPrefetch = cached.didPrefetch
                        isEvidenceProducer = cached.isEvidenceProducer
                        needsDrugMonograph = cached.needsDrugMonograph
                        satisfiedDrugMonograph = cached.satisfiedDrugMonograph
                        needsTableData = cached.needsTableData
                        satisfiedTableData = cached.satisfiedTableData
                        needsAdditionalSource = cached.needsAdditionalSource
                        needsRelatedTopic = cached.needsRelatedTopic
                        dominantRelatedTopicId = cached.dominantRelatedTopicId
                        inspectedTopicIds = cached.inspectedTopicIds
                        cached.resultJson
                    } else {
                        val rerankSearchActive = decisionClient != null && decisionConfig?.enableRetrievalRerank == true
                        val resp = if (rerankSearchActive) {
                            fetchSearchPool(query, RERANK_SEARCH_POOL_SIZE)
                        } else {
                            medicalDatabaseTools.searchTopics(query)
                        }
                        hasError = !resp.error.isNullOrBlank()
                        isEmptyResult = resp.results.isEmpty()
                        if (query.isNotBlank()) {
                            resp.results.forEach { item ->
                                if (item.id.isNotBlank()) {
                                    cache.searchQueryByTopic.putIfAbsent(normalizeTopicIdKey(item.id), query)
                                }
                            }
                        }

                        val finalJson = if (resp.error.isNullOrBlank() &&
                            rerankSearchActive &&
                            resp.results.isNotEmpty()
                        ) {
                            val expandedPool = expandCandidatesWithSuggestions(query, resp)
                            expandedPool.candidates.forEach { item ->
                                if (item.id.isNotBlank() && query.isNotBlank()) {
                                    cache.searchQueryByTopic.putIfAbsent(normalizeTopicIdKey(item.id), query)
                                }
                            }
                            recordFtsHintsForTopics(cache, expandedPool.matchedSections, expandedPool.matchedTables)
                            val candidatePool = expandedPool.candidates
                            val rerank = DecisionGates.rankSearchCandidates(
                                client = decisionClient,
                                question = accumulator.question,
                                patientProfileText = accumulator.getPatientProfile()?.toSystemBlock().orEmpty(),
                                query = query,
                                candidates = candidatePool,
                                config = decisionConfig,
                                matchedSections = expandedPool.matchedSections,
                                matchedTables = expandedPool.matchedTables
                            )
                            onDecisionTokens(rerank.usage.totalInputTokens)
                            if (rerank.requiresTableData) {
                                val tableTargets = rerank.topTopics.map { it.id }
                                    .ifEmpty { candidatePool.take(5).map { it.id } }
                                tableTargets.forEach { tid ->
                                    cache.tableDataTopicIds.add(normalizeTopicIdKey(tid))
                                }
                            }

                            val rerankedResults = if (rerank.ok && rerank.rankedTopics.isNotEmpty()) {
                                val byId = candidatePool.associateBy { it.id }
                                val ordered = rerank.rankedTopics.mapNotNull { byId[it.id] }
                                val orderedIds = ordered.mapTo(HashSet()) { it.id }
                                val remainder = candidatePool.filter { it.id !in orderedIds }
                                (ordered + remainder).take(RERANK_SEARCH_RESULTS)
                            } else {
                                resp.results.take(RERANK_SEARCH_RESULTS)
                            }
                            val rawJson = json.encodeToString(resp.copy(results = rerankedResults))

                            // Check for high-confidence Round 1 chaining using 3-tier rule
                            val top1 = rerank.topTopics.getOrNull(0)
                            val top2 = rerank.topTopics.getOrNull(1)
                            val top3 = rerank.topTopics.getOrNull(2)

                            val score1 = top1?.score ?: 0.0
                            val score2 = top2?.score ?: 0.0
                            val score3 = top3?.score ?: 0.0

                            // Tier 1: Clear single winner
                            val isTier1SingleWinner = top1 != null && score1 >= 2.5 && (
                                top2 == null || score2 < 2.2 || (score1 - score2) >= 0.5
                            )

                            // Tier 2: 2 complementary co-winners (e.g. Diagnosis + Treatment or Medical + Drug)
                            val isTier2CoWinners = !isTier1SingleWinner && top1 != null && top2 != null &&
                                score1 >= 2.5 && score2 >= 2.3 && (
                                    top3 == null || score3 < 2.2 || (score2 - score3) >= 0.3
                                )

                            val candidatesToChain = when {
                                isTier1SingleWinner -> listOfNotNull(top1)
                                isTier2CoWinners -> listOfNotNull(top1, top2)
                                else -> emptyList()
                            }

                            val alreadyChainedIds = candidatesToChain.map { it.id }.toSet()

                            if (candidatesToChain.isNotEmpty() && decisionConfig.autoPrefetch) {
                                val chainResults = coroutineScope {
                                    candidatesToChain.map { cand ->
                                        async {
                                            chainSingleCandidate(
                                                cand = cand,
                                                rerank = rerank,
                                                accumulator = accumulator,
                                                cache = cache,
                                                decisionClient = decisionClient,
                                                decisionConfig = decisionConfig,
                                                onDecisionTokens = onDecisionTokens,
                                                alreadyChainedIds = alreadyChainedIds,
                                                prefetchBudget = prefetchBudget
                                            )
                                        }
                                    }.awaitAll()
                                }

                                val allPrefetched = chainResults.isNotEmpty() && chainResults.all { it.didPrefetch }
                                val anyDrugSatisfied = chainResults.any { it.isDrug && it.didPrefetch }
                                val anyNeedsDrug = chainResults.any { it.needsDrug }
                                val effectiveDrugNeeded = if (anyDrugSatisfied) false else anyNeedsDrug
                                val anyNeedsRelatedTopic = chainResults.any { it.needsRelatedTopic }
                                val anyTableFetched = chainResults.any { it.hasFetchedTable } || accumulator.getFetchedGraphics().isNotEmpty()
                                val effectiveTableNeeded = rerank.requiresTableData && !anyTableFetched && !anyDrugSatisfied
                                val anyNeedsAdditionalSource = chainResults.any { it.needsAdditionalSource }
                                val prefetchedIds = chainResults.filter { it.didPrefetch }.map { it.candidateId }
                                val dominantRelated = chainResults.firstOrNull { it.needsRelatedTopic }?.dominantRelatedTopic
                                val promisingRelatedSummary = dominantRelated?.let {
                                    "${it.id} (${it.title})"
                                }

                                deferredPrefetchCalls = chainResults.flatMap { it.deferredCalls }
                                didPrefetch = allPrefetched
                                isEvidenceProducer = chainResults.any { it.isEvidenceProducer }
                                needsDrugMonograph = effectiveDrugNeeded
                                satisfiedDrugMonograph = anyDrugSatisfied
                                needsTableData = effectiveTableNeeded
                                satisfiedTableData = anyTableFetched
                                needsAdditionalSource = anyNeedsAdditionalSource
                                needsRelatedTopic = anyNeedsRelatedTopic
                                dominantRelatedTopicId = dominantRelated?.id
                                inspectedTopicIds = chainResults.filter { !it.isTable }.map { normalizeTopicIdKey(it.candidateId) }.toSet()

                                val combinedPreview = if (prefetchedIds.isNotEmpty()) {
                                    val allSecMd = chainResults.mapNotNull { it.previewSectionsMarkdown?.trim() }
                                        .filter { it.isNotBlank() }
                                        .joinToString("\n\n")
                                        .ifBlank { null }
                                    val allTblMd = chainResults.mapNotNull { it.previewTablesMarkdown?.trim() }
                                        .filter { it.isNotBlank() }
                                        .joinToString("\n\n")
                                        .ifBlank { null }
                                    buildPrefetchedPreview(allSecMd, allTblMd, effectiveDrugNeeded)
                                } else null

                                DecisionGates.injectSearchRerankIntoJson(
                                    toolJson = rawJson,
                                    rerank = rerank,
                                    json = json,
                                    autoChainedTopicId = candidatesToChain.first().id,
                                    autoChainedTopicIds = candidatesToChain.map { it.id },
                                    autoPrefetchedTopicIds = prefetchedIds,
                                    autoPrefetched = allPrefetched,
                                    needsDrugMonograph = effectiveDrugNeeded,
                                    needsRelatedTopic = anyNeedsRelatedTopic,
                                    needsAdditionalSource = anyNeedsAdditionalSource,
                                    needsTableData = effectiveTableNeeded,
                                    promisingRelatedSummary = promisingRelatedSummary,
                                    prefetchedPreview = combinedPreview
                                )
                            } else {
                                needsDrugMonograph = rerank.requiresDrugMonograph
                                needsTableData = rerank.requiresTableData && accumulator.getFetchedGraphics().isEmpty()
                                DecisionGates.injectSearchRerankIntoJson(
                                    toolJson = rawJson,
                                    rerank = rerank,
                                    json = json,
                                    needsTableData = needsTableData
                                )
                            }
                        } else {
                            if (resp.error.isNullOrBlank()) {
                                val localHybrid = executeLocalHybridOffModeSearch(query, resp, accumulator, cache)
                                if (localHybrid != null) {
                                    deferredPrefetchCalls = localHybrid.deferredCalls
                                    didPrefetch = localHybrid.didPrefetch
                                    isEvidenceProducer = localHybrid.didPrefetch
                                    isEmptyResult = localHybrid.isEmptyResult
                                    inspectedTopicIds = localHybrid.inspectedTopicIds
                                    satisfiedDrugMonograph = localHybrid.satisfiedDrugMonograph
                                    needsDrugMonograph = localHybrid.outcome.triage.needsDrugMonograph && !localHybrid.satisfiedDrugMonograph
                                    satisfiedTableData = localHybrid.hasFetchedTable
                                    needsTableData = localHybrid.outcome.triage.needsTableData && !localHybrid.hasFetchedTable
                                    localHybrid.resultJson
                                } else {
                                    recordFtsHintsForTopics(cache, resp.matchedSections, resp.matchedTables)
                                    json.encodeToString(
                                        if (resp.results.size > DEFAULT_SEARCH_RESULTS) {
                                            resp.copy(results = resp.results.take(DEFAULT_SEARCH_RESULTS))
                                        } else {
                                            resp
                                        }
                                    )
                                }
                            } else {
                                json.encodeToString(
                                    if (resp.results.size > DEFAULT_SEARCH_RESULTS) {
                                        resp.copy(results = resp.results.take(DEFAULT_SEARCH_RESULTS))
                                    } else {
                                        resp
                                    }
                                )
                            }
                        }
                        if (resp.error.isNullOrBlank()) {
                            cache.searchCache[searchCacheKey] = ToolExecutionOutcome(
                                resultJson = finalJson,
                                canonicalTool = "searchTopics",
                                didPrefetch = didPrefetch,
                                needsDrugMonograph = needsDrugMonograph,
                                satisfiedDrugMonograph = satisfiedDrugMonograph,
                                needsTableData = needsTableData,
                                satisfiedTableData = satisfiedTableData,
                                needsAdditionalSource = needsAdditionalSource,
                                needsRelatedTopic = needsRelatedTopic,
                                dominantRelatedTopicId = dominantRelatedTopicId,
                                inspectedTopicIds = inspectedTopicIds,
                                hasError = hasError,
                                isEmptyResult = isEmptyResult,
                                isEvidenceProducer = isEvidenceProducer
                            )
                        }
                        finalJson
                    }
                }
                "getTopicOverview" -> {
                    val rawTopicId = extractTopicIdArg(effectiveArgs)
                    val cacheKey = normalizeTopicIdKey(rawTopicId)
                    val cached = cache.overviewCache[cacheKey] ?: cache.overviewCache[rawTopicId]
                    if (cached != null) {
                        hasError = cached.hasError
                        isEmptyResult = cached.isEmptyResult
                        didPrefetch = cached.didPrefetch
                        isEvidenceProducer = cached.isEvidenceProducer
                        needsDrugMonograph = cached.needsDrugMonograph
                        satisfiedDrugMonograph = cached.satisfiedDrugMonograph
                        needsTableData = cached.needsTableData
                        satisfiedTableData = cached.satisfiedTableData
                        needsAdditionalSource = cached.needsAdditionalSource
                        needsRelatedTopic = cached.needsRelatedTopic
                        dominantRelatedTopicId = cached.dominantRelatedTopicId
                        inspectedTopicIds = cached.inspectedTopicIds
                        cached.resultJson
                    } else {
                        val resp = medicalDatabaseTools.getTopicOverview(rawTopicId)
                        val canonicalTopicId = normalizeTopicIdKey(resp.topicId.ifBlank { rawTopicId })
                        val rawJson = json.encodeToString(resp)
                        hasError = !resp.error.isNullOrBlank()
                        if (!hasError) {
                            inspectedTopicIds = setOf(canonicalTopicId)
                            indexOverviewMetadata(canonicalTopicId, resp, cache)
                        }

                        val finalJson = if (resp.error.isNullOrBlank() &&
                            decisionClient != null &&
                            decisionConfig?.enableRetrievalRerank == true
                        ) {
                            val processed = rerankAndPrefetchOverview(
                                topicId = canonicalTopicId,
                                resp = resp,
                                rawJson = rawJson,
                                decisionClient = decisionClient,
                                decisionConfig = decisionConfig,
                                accumulator = accumulator,
                                cache = cache,
                                onDecisionTokens = onDecisionTokens,
                                prefetchBudget = prefetchBudget,
                                searchRequiresTableData = canonicalTopicId in cache.tableDataTopicIds ||
                                    normalizeTopicIdKey(rawTopicId) in cache.tableDataTopicIds
                            )
                            deferredPrefetchCalls = processed.prefetch?.recordedCalls.orEmpty()
                            didPrefetch = processed.outcome.didPrefetch
                            isEvidenceProducer = processed.outcome.isEvidenceProducer
                            needsDrugMonograph = processed.outcome.needsDrugMonograph
                            satisfiedDrugMonograph = processed.outcome.satisfiedDrugMonograph
                            needsTableData = processed.outcome.needsTableData
                            satisfiedTableData = processed.outcome.satisfiedTableData
                            needsAdditionalSource = processed.outcome.needsAdditionalSource
                            needsRelatedTopic = processed.outcome.needsRelatedTopic
                            dominantRelatedTopicId = processed.outcome.dominantRelatedTopicId
                            cache.overviewCache[canonicalTopicId] = processed.outcome
                            processed.outcome.resultJson
                        } else {
                            val isCalc = resp.topicType.equals("calc", ignoreCase = true)
                            if (isCalc && decisionClient != null && decisionConfig?.autoPrefetch == true) {
                                didPrefetch = true
                                isEvidenceProducer = true
                            }
                            val offJson = if (resp.error.isNullOrBlank() && !isCalc) {
                                val topicMatchedSections = resolveTopicMatchedSections(canonicalTopicId, accumulator, cache)
                                val semanticRecSecIds = if (semanticRetrievalService?.isTier2Ready == true) {
                                    val qVec = getOrEmbedTurnQuery(accumulator.question, cache)
                                    if (qVec != null) {
                                        semanticRetrievalService.rankSectionsInTopic(canonicalTopicId, qVec, limit = 6)
                                            .mapNotNull { it.sectionId }
                                    } else emptyList()
                                } else {
                                    emptyList()
                                }
                                DecisionGates.enrichOverviewForOffMode(
                                    toolJson = rawJson,
                                    overview = resp,
                                    matchedSections = topicMatchedSections,
                                    recommendedSectionIds = semanticRecSecIds,
                                    json = json
                                )
                            } else {
                                rawJson
                            }
                            if (resp.error.isNullOrBlank()) {
                                cache.overviewCache[canonicalTopicId] = ToolExecutionOutcome(
                                    resultJson = offJson,
                                    canonicalTool = "getTopicOverview",
                                    didPrefetch = didPrefetch,
                                    needsDrugMonograph = needsDrugMonograph,
                                    satisfiedDrugMonograph = satisfiedDrugMonograph,
                                    needsRelatedTopic = needsRelatedTopic,
                                    dominantRelatedTopicId = dominantRelatedTopicId,
                                    inspectedTopicIds = inspectedTopicIds,
                                    hasError = hasError,
                                    isEmptyResult = isEmptyResult,
                                    isEvidenceProducer = isEvidenceProducer
                                )
                            }
                            offJson
                        }
                        finalJson
                    }
                }
                "getTopicSectionsText" -> {
                    val (rawTopicId, rawSectionIds) = extractSectionsArg(effectiveArgs)
                    val normTopicId = normalizeTopicIdKey(rawTopicId)
                    val srId = cache.summaryRecSectionByTopic[normTopicId]
                        ?: cache.summaryRecSectionByTopic[rawTopicId]
                    val hasFullOrAll = rawSectionIds.any {
                        it.equals("FULL", ignoreCase = true) || it.equals("ALL", ignoreCase = true)
                    }
                    val shouldAppendSummaryRec = rawSectionIds.isNotEmpty() &&
                        !hasFullOrAll &&
                        srId != null &&
                        srId !in rawSectionIds &&
                        !accumulator.hasFetchedSection(rawTopicId, srId) &&
                        (normTopicId == rawTopicId || !accumulator.hasFetchedSection(normTopicId, srId)) &&
                        rawSectionIds.size < com.clinref.app.data.MAX_SECTIONS_PER_CALL
                    val sectionIds = if (shouldAppendSummaryRec) rawSectionIds + srId else rawSectionIds
                    if (shouldAppendSummaryRec) {
                        effectiveArgs = buildPrefetchSectionsArgs(rawTopicId, sectionIds)
                    }
                    val cacheKey = sectionCacheKey(normTopicId, sectionIds)
                    val cached = cache.sectionCache[cacheKey]
                    val outcome = if (cached != null) {
                        cached
                    } else if (sectionIds.isNotEmpty() && sectionIds.all { sid ->
                            accumulator.hasFetchedSection(rawTopicId, sid) ||
                                (normTopicId != rawTopicId && accumulator.hasFetchedSection(normTopicId, sid))
                        }
                    ) {
                        val fetchedForTopic = accumulator.getFetchedSections().filter {
                            normalizeTopicIdKey(it.topicId) == normTopicId
                        }
                        val matchingSections = sectionIds.mapNotNull { sid ->
                            fetchedForTopic.firstOrNull { it.sectionId == sid || it.sectionId.equals("FULL", ignoreCase = true) }
                        }
                        if (matchingSections.size == sectionIds.size) {
                            val md = matchingSections.joinToString("\n\n") { sec ->
                                val body = sec.contentSnippet
                                if (sec.sectionId.equals("FULL", ignoreCase = true) &&
                                    (body.startsWith("=== Section:") || body.startsWith("=== Calculator:"))
                                ) {
                                    body
                                } else {
                                    "=== Section: ${sec.sectionId} ===\n$body"
                                }
                            }
                            val titles = matchingSections.associate { it.sectionId to it.sectionTitle }
                            val resp = TopicSectionsResponse(
                                topicId = rawTopicId,
                                topicTitle = matchingSections.firstOrNull()?.topicTitle.orEmpty(),
                                sectionTitles = titles,
                                markdown = md
                            )
                            val encoded = json.encodeToString(resp)
                            val isEmpty = md.isBlank()
                            ToolExecutionOutcome(
                                resultJson = encoded,
                                canonicalTool = "getTopicSectionsText",
                                didPrefetch = false,
                                inspectedTopicIds = if (normTopicId.isNotBlank()) setOf(normTopicId) else emptySet(),
                                hasError = false,
                                isEmptyResult = isEmpty,
                                isEvidenceProducer = md.isNotBlank()
                            ).also { cache.sectionCache[cacheKey] = it }
                        } else {
                            fetchAndCacheSections(rawTopicId, sectionIds, cache)
                        }
                    } else {
                        fetchAndCacheSections(rawTopicId, sectionIds, cache)
                    }
                    hasError = outcome.hasError
                    isEmptyResult = outcome.isEmptyResult
                    isEvidenceProducer = outcome.isEvidenceProducer
                    inspectedTopicIds = outcome.inspectedTopicIds
                    outcome.resultJson
                }
                "getGraphicContent" -> {
                    val graphicId = extractGraphicIdArg(effectiveArgs)
                    val cleanGid = AiJsonUtils.cleanGraphicId(graphicId)
                    val cached = cache.graphicCache[cleanGid]
                    val outcome = if (cached != null) {
                        cached
                    } else if (accumulator.hasFetchedGraphic(cleanGid)) {
                        val matchingGraphic = accumulator.getFetchedGraphics().firstOrNull { it.graphicId == cleanGid }
                        if (matchingGraphic != null && matchingGraphic.markdown.isNotBlank()) {
                            val resp = GraphicContentResponse(
                                graphicId = cleanGid,
                                title = matchingGraphic.title,
                                markdown = matchingGraphic.markdown
                            )
                            val encoded = json.encodeToString(resp)
                            ToolExecutionOutcome(
                                resultJson = encoded,
                                canonicalTool = "getGraphicContent",
                                didPrefetch = false,
                                satisfiedTableData = true,
                                hasError = false,
                                isEmptyResult = false,
                                isEvidenceProducer = true
                            ).also { cache.graphicCache[cleanGid] = it }
                        } else {
                            fetchAndCacheGraphic(graphicId, cleanGid, cache)
                        }
                    } else {
                        fetchAndCacheGraphic(graphicId, cleanGid, cache)
                    }
                    hasError = outcome.hasError
                    isEmptyResult = outcome.isEmptyResult
                    isEvidenceProducer = outcome.isEvidenceProducer
                    satisfiedTableData = outcome.satisfiedTableData
                    outcome.resultJson
                }
                else -> {
                    hasError = true
                    """{"error":"Unknown tool: ${toolCall.tool}"}"""
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Tool execution error for ${toolCall.tool}: ${e.message}")
            hasError = true
            """{"error":"Execution failed: ${e.message}"}"""
        }

        accumulator.onToolCallCompleted(callId, canonicalName, resultJson, success = !hasError, toolArgs = effectiveArgs)
        streamingManager.onToolCallCompleted(canonicalName, resultJson, callId, turnId = turnId)

        // Record prefetched sections/tables AFTER getTopicOverview so topic/section/graphic metadata is indexed first.
        deferredPrefetchCalls.forEachIndexed { idx, (prefetchTool, prefetchArgs, prefetchResult) ->
            val prefetchCallId = if (callId.isNotBlank()) {
                "${callId}_prefetch_$idx"
            } else {
                "prefetch_${kotlin.random.Random.nextLong().toString(16)}_$idx"
            }
            accumulator.onToolCallStarting(prefetchCallId, prefetchArgs)
            streamingManager.onToolCallStarting(prefetchTool, prefetchArgs, prefetchCallId, turnId = turnId)
            accumulator.onToolCallCompleted(
                toolCallId = prefetchCallId,
                toolName = prefetchTool,
                result = prefetchResult,
                success = true,
                toolArgs = prefetchArgs
            )
            streamingManager.onToolCallCompleted(prefetchTool, prefetchResult, prefetchCallId, turnId = turnId)
        }

        streamingManager.onWaitingForLlm(turnId = turnId)

        if (canonicalName == "getTopicSectionsText" && !hasError && isEvidenceProducer) {
            val tid = extractSectionsArg(effectiveArgs).first
            val normTid = normalizeTopicIdKey(tid)
            if (tid in cache.drugTopicIds || normTid in cache.drugTopicIds) {
                satisfiedDrugMonograph = true
            }
        }

        return ToolExecutionOutcome(
            resultJson = resultJson,
            canonicalTool = canonicalName,
            didPrefetch = didPrefetch,
            needsDrugMonograph = needsDrugMonograph,
            satisfiedDrugMonograph = satisfiedDrugMonograph,
            needsTableData = needsTableData,
            satisfiedTableData = satisfiedTableData,
            needsAdditionalSource = needsAdditionalSource,
            needsRelatedTopic = needsRelatedTopic,
            dominantRelatedTopicId = dominantRelatedTopicId,
            inspectedTopicIds = inspectedTopicIds,
            hasError = hasError,
            isEmptyResult = isEmptyResult,
            isEvidenceProducer = isEvidenceProducer
        )
    }

    private suspend fun chainSingleCandidate(
        cand: RankedItem,
        rerank: SearchRerankResult,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache,
        decisionClient: DecisionClient,
        decisionConfig: DecisionConfig,
        onDecisionTokens: (Int) -> Unit,
        alreadyChainedIds: Set<String> = emptySet(),
        prefetchBudget: TurnPrefetchBudget? = null
    ): ChainedCandidateResult {
        val candId = cand.id
        val isTable = cand.kind.equals("table", ignoreCase = true)

        if (isTable) {
            val canPrefetchTable = prefetchBudget?.tryAllocate(candId) ?: true
            if (!canPrefetchTable) {
                return ChainedCandidateResult(
                    candidateId = candId,
                    isTable = true,
                    isDrug = false,
                    isCalc = false,
                    deferredCalls = emptyList(),
                    didPrefetch = false,
                    isEvidenceProducer = false,
                    needsDrug = rerank.requiresDrugMonograph
                )
            }
            val gfxResp = medicalDatabaseTools.getGraphicContent(candId)
            val encoded = json.encodeToString(gfxResp)
            return if (gfxResp.error.isNullOrBlank() && gfxResp.markdown.isNotBlank()) {
                val cleanGid = AiJsonUtils.cleanGraphicId(candId)
                cache.graphicCache[cleanGid] = ToolExecutionOutcome(
                    resultJson = encoded,
                    canonicalTool = "getGraphicContent",
                    didPrefetch = false,
                    satisfiedTableData = true,
                    hasError = false,
                    isEmptyResult = false,
                    isEvidenceProducer = true
                )
                accumulator.recordGraphicScore(candId, cand.score)
                val gfxArgs = json.encodeToString(buildJsonObject { put("graphicId", candId) })
                ChainedCandidateResult(
                    candidateId = candId,
                    isTable = true,
                    isDrug = false,
                    isCalc = false,
                    deferredCalls = listOf(Triple("getGraphicContent", gfxArgs, encoded)),
                    didPrefetch = true,
                    isEvidenceProducer = true,
                    needsDrug = rerank.requiresDrugMonograph,
                    hasFetchedTable = true,
                    previewTablesMarkdown = gfxResp.markdown
                )
            } else {
                prefetchBudget?.release(candId)
                ChainedCandidateResult(
                    candidateId = candId,
                    isTable = true,
                    isDrug = false,
                    isCalc = false,
                    deferredCalls = emptyList(),
                    didPrefetch = false,
                    isEvidenceProducer = false,
                    needsDrug = rerank.requiresDrugMonograph
                )
            }
        } else {
            val normCandId = normalizeTopicIdKey(candId)
            val overviewResp = medicalDatabaseTools.getTopicOverview(candId)
            val rawOverviewJson = json.encodeToString(overviewResp)
            return if (overviewResp.error.isNullOrBlank()) {
                val processed = rerankAndPrefetchOverview(
                    topicId = normCandId,
                    resp = overviewResp,
                    rawJson = rawOverviewJson,
                    decisionClient = decisionClient,
                    decisionConfig = decisionConfig,
                    accumulator = accumulator,
                    cache = cache,
                    onDecisionTokens = onDecisionTokens,
                    prefetchBudget = prefetchBudget,
                    searchRequiresTableData = rerank.requiresTableData,
                    alreadyChainedIds = alreadyChainedIds,
                    calcScoreOverride = cand.score.takeIf { it > 0.0 },
                    fallbackDrugNeeded = rerank.requiresDrugMonograph
                )
                cache.overviewCache[normCandId] = processed.outcome

                val chainedCalls = mutableListOf<Triple<String, String, String>>()
                val overviewArgs = json.encodeToString(
                    buildJsonObject { put("topicId", candId) }
                )
                chainedCalls.add(Triple("getTopicOverview", overviewArgs, processed.outcome.resultJson))
                if (processed.prefetch != null) {
                    chainedCalls.addAll(processed.prefetch.recordedCalls)
                }

                ChainedCandidateResult(
                    candidateId = candId,
                    isTable = false,
                    isDrug = processed.isDrug,
                    isCalc = processed.isCalc,
                    deferredCalls = chainedCalls,
                    didPrefetch = processed.outcome.didPrefetch,
                    isEvidenceProducer = processed.outcome.isEvidenceProducer,
                    needsDrug = processed.outcome.needsDrugMonograph,
                    needsRelatedTopic = processed.outcome.needsRelatedTopic,
                    needsAdditionalSource = processed.outcome.needsAdditionalSource,
                    hasFetchedTable = processed.outcome.satisfiedTableData,
                    dominantRelatedTopic = processed.dominantRelatedTopic,
                    previewSectionsMarkdown = processed.prefetch?.sectionsMarkdown,
                    previewTablesMarkdown = processed.prefetch?.tablesMarkdown
                )
            } else {
                ChainedCandidateResult(
                    candidateId = candId,
                    isTable = false,
                    isDrug = false,
                    isCalc = false,
                    deferredCalls = emptyList(),
                    didPrefetch = false,
                    isEvidenceProducer = false,
                    needsDrug = rerank.requiresDrugMonograph
                )
            }
        }
    }

    private data class OverviewProcessingResult(
        val outcome: ToolExecutionOutcome,
        val prefetch: AutoPrefetchOutcome?,
        val dominantRelatedTopic: RankedItem?,
        val isDrug: Boolean,
        val isCalc: Boolean
    )

    private suspend fun rerankAndPrefetchOverview(
        topicId: String,
        resp: com.clinref.app.data.TopicOverviewResponse,
        rawJson: String,
        decisionClient: DecisionClient,
        decisionConfig: DecisionConfig,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache,
        onDecisionTokens: (Int) -> Unit,
        prefetchBudget: TurnPrefetchBudget?,
        searchRequiresTableData: Boolean,
        alreadyChainedIds: Set<String> = emptySet(),
        calcScoreOverride: Double? = null,
        fallbackDrugNeeded: Boolean = false
    ): OverviewProcessingResult {
        val isCalc = resp.topicType.equals("calc", ignoreCase = true)
        val isDrug = resp.topicType.equals("drug", ignoreCase = true)
        val srId = indexOverviewMetadata(topicId, resp, cache)
        val prefetchedSrResp = if (srId != null && !accumulator.hasFetchedSection(topicId, srId)) {
            try {
                medicalDatabaseTools.getTopicSectionsText(topicId, listOf(srId))
                    .takeIf { it.error.isNullOrBlank() && it.markdown.isNotBlank() }
                    ?.also { cache.summaryRecResponseByTopic[topicId] = it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val topicMatchedSections = resolveTopicMatchedSections(topicId, accumulator, cache)
        val normTopicId = normalizeTopicIdKey(topicId)
        val topicMatchedTables = (cache.matchedTablesByTopic[normTopicId] ?: cache.matchedTablesByTopic[topicId])
            ?.let { synchronized(it) { it.toList() } }
            .orEmpty()
        val rerank = DecisionGates.rankOverviewItems(
            client = decisionClient,
            question = accumulator.question,
            patientProfileText = accumulator.getPatientProfile()?.toSystemBlock().orEmpty(),
            overview = resp,
            config = decisionConfig,
            searchRequiresTableData = searchRequiresTableData,
            summaryContent = prefetchedSrResp?.markdown,
            matchedSections = topicMatchedSections,
            matchedTables = topicMatchedTables
        )
        onDecisionTokens(rerank.usage.totalInputTokens)
        rerank.rankedSections.forEach { sec ->
            val finalScore = if (isCalc && sec.id == "FULL" && calcScoreOverride != null) calcScoreOverride else sec.score
            accumulator.recordSectionScore(topicId, sec.id, finalScore)
        }
        rerank.rankedGraphics.forEach { gfx ->
            accumulator.recordGraphicScore(gfx.id, gfx.score)
        }
        val normTopicKey = normalizeTopicIdKey(topicId)
        val normChainedIds = alreadyChainedIds.mapTo(HashSet()) { normalizeTopicIdKey(it) }
        val uninspectedRelated = rerank.rankedRelatedTopics
            .filter { it.score >= decisionConfig.topicScoreThreshold }
            .firstOrNull { rel ->
                val normRelId = normalizeTopicIdKey(rel.id)
                normRelId != normTopicKey &&
                    normRelId !in normChainedIds &&
                    !accumulator.hasInspectedTopic(normRelId) &&
                    !cache.overviewCache.containsKey(normRelId)
            }
        val bestSectionScore = rerank.rankedSections.firstOrNull()?.score ?: 0.0
        val effectiveRelatedNeeded = uninspectedRelated != null &&
            uninspectedRelated.score >= 2.6 &&
            (uninspectedRelated.score > bestSectionScore || uninspectedRelated.score >= 2.8)
        if (effectiveRelatedNeeded && searchRequiresTableData) {
            cache.tableDataTopicIds.add(normalizeTopicIdKey(uninspectedRelated.id))
        }

        val allowAutoPrefetch = rerank.ok && decisionConfig.autoPrefetch && !isCalc &&
            (prefetchBudget?.tryAllocate(topicId) ?: true)
        val prefetch = if (allowAutoPrefetch) {
            executeAutoPrefetch(
                topicId = topicId,
                rerank = rerank,
                accumulator = accumulator,
                cache = cache
            ).also { outcome ->
                if (!outcome.didPrefetch) {
                    prefetchBudget?.release(topicId)
                }
            }
        } else null

        val actuallyPrefetched = (prefetch?.didPrefetch == true) || isCalc
        val effectiveDrugNeeded = when {
            isDrug -> false
            rerank.ok -> rerank.needsDrugMonograph
            else -> fallbackDrugNeeded
        }
        val previewExcerpt = if (actuallyPrefetched) {
            buildPrefetchedPreview(prefetch?.sectionsMarkdown, prefetch?.tablesMarkdown, effectiveDrugNeeded)
        } else null

        val enrichedJson = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = rawJson,
            rerank = rerank,
            autoPrefetched = actuallyPrefetched,
            prefetchedSectionsMarkdown = null,
            prefetchedTablesMarkdown = null,
            prefetchedSectionsChars = prefetch?.sectionsMarkdown?.length ?: 0,
            prefetchedTablesChars = prefetch?.tablesMarkdown?.length ?: 0,
            prefetchedPreview = previewExcerpt,
            needsRelatedTopic = effectiveRelatedNeeded,
            json = json
        )
        val dominantRelated = if (effectiveRelatedNeeded) uninspectedRelated else null
        val hasFetchedTable = !(prefetch?.tablesMarkdown.isNullOrBlank())
        val outcome = ToolExecutionOutcome(
            resultJson = enrichedJson,
            canonicalTool = "getTopicOverview",
            didPrefetch = actuallyPrefetched,
            needsDrugMonograph = effectiveDrugNeeded,
            satisfiedDrugMonograph = isDrug && actuallyPrefetched,
            needsTableData = searchRequiresTableData && !hasFetchedTable && !isDrug,
            satisfiedTableData = hasFetchedTable,
            needsAdditionalSource = rerank.ok && rerank.needsAdditionalSource,
            needsRelatedTopic = effectiveRelatedNeeded,
            dominantRelatedTopicId = dominantRelated?.id?.let { normalizeTopicIdKey(it) },
            inspectedTopicIds = setOf(normTopicKey),
            hasError = false,
            isEmptyResult = false,
            isEvidenceProducer = actuallyPrefetched
        )
        return OverviewProcessingResult(
            outcome = outcome,
            prefetch = prefetch,
            dominantRelatedTopic = dominantRelated,
            isDrug = isDrug,
            isCalc = isCalc
        )
    }

    private data class AutoPrefetchOutcome(
        val didPrefetch: Boolean,
        val sectionsMarkdown: String? = null,
        val tablesMarkdown: String? = null,
        val recordedCalls: List<Triple<String, String, String>> = emptyList()
    )

    private suspend fun executeAutoPrefetch(
        topicId: String,
        rerank: OverviewRerankResult,
        accumulator: TurnContextAccumulator,
        cache: TurnToolCache? = null
    ): AutoPrefetchOutcome {
        val recSecIds = rerank.recommendedSectionIds.filter { sid ->
            sid.isNotBlank() && !accumulator.hasFetchedSection(topicId, sid)
        }
        val recGfxIds = rerank.recommendedGraphicIds.filter { gid ->
            gid.isNotBlank() && !accumulator.hasFetchedGraphic(gid)
        }
        if (recSecIds.isEmpty() && recGfxIds.isEmpty()) {
            return AutoPrefetchOutcome(didPrefetch = false)
        }

        val recorded = mutableListOf<Triple<String, String, String>>()
        var sectionsMd: String? = null
        var tablesMd: String? = null

        coroutineScope {
            val secDeferred = if (recSecIds.isNotEmpty()) {
                async {
                    val args = buildPrefetchSectionsArgs(topicId, recSecIds)
                    val resp = fetchSectionsReusingCachedSr(topicId, recSecIds, cache)
                    val encoded = json.encodeToString(resp)
                    args to (resp to encoded)
                }
            } else null

            val gfxDeferreds = recGfxIds.map { gid ->
                async {
                    val args = buildPrefetchGraphicArgs(gid)
                    val resp = medicalDatabaseTools.getGraphicContent(gid)
                    val encoded = json.encodeToString(resp)
                    args to (resp to encoded)
                }
            }

            secDeferred?.await()?.let { (args, pair) ->
                val (resp, encoded) = pair
                recorded.add(Triple("getTopicSectionsText", args, encoded))
                if (resp.error.isNullOrBlank() && resp.markdown.isNotBlank()) {
                    sectionsMd = resp.markdown
                    if (!resp.omittedSections.isNullOrEmpty()) {
                        Log.w(TAG, "Auto-prefetch for topic $topicId omitted sections: ${resp.omittedSections}")
                    }
                    if (cache != null) {
                        val cacheKey = sectionCacheKey(topicId, recSecIds)
                        cache.sectionCache[cacheKey] = ToolExecutionOutcome(
                            resultJson = encoded,
                            canonicalTool = "getTopicSectionsText",
                            didPrefetch = false,
                            inspectedTopicIds = setOf(normalizeTopicIdKey(topicId)),
                            hasError = false,
                            isEmptyResult = false,
                            isEvidenceProducer = true
                        )
                    }
                }
            }

            val gfxResults = gfxDeferreds.awaitAll()
            val tableBlocks = mutableListOf<String>()
            gfxResults.forEach { (args, pair) ->
                val (resp, encoded) = pair
                recorded.add(Triple("getGraphicContent", args, encoded))
                if (resp.error.isNullOrBlank() && resp.markdown.isNotBlank()) {
                    tableBlocks.add(resp.markdown.trim())
                    if (cache != null) {
                        val cleanGid = AiJsonUtils.cleanGraphicId(extractGraphicIdArg(args))
                        if (cleanGid.isNotBlank()) {
                            cache.graphicCache[cleanGid] = ToolExecutionOutcome(
                                resultJson = encoded,
                                canonicalTool = "getGraphicContent",
                                didPrefetch = false,
                                satisfiedTableData = true,
                                hasError = false,
                                isEmptyResult = false,
                                isEvidenceProducer = true
                            )
                        }
                    }
                }
            }
            if (tableBlocks.isNotEmpty()) {
                tablesMd = tableBlocks.joinToString("\n\n")
            }
        }

        val actuallyLoaded = !sectionsMd.isNullOrBlank() || !tablesMd.isNullOrBlank()
        return AutoPrefetchOutcome(
            didPrefetch = actuallyLoaded,
            sectionsMarkdown = sectionsMd,
            tablesMarkdown = tablesMd,
            recordedCalls = recorded
        )
    }

    private fun buildPrefetchSectionsArgs(topicId: String, sectionIds: List<String>): String =
        json.encodeToString(
            buildJsonObject {
                put("topicId", topicId)
                put("sectionIds", buildJsonArray { sectionIds.forEach { add(JsonPrimitive(it)) } })
            }
        )

    private fun buildPrefetchGraphicArgs(graphicId: String): String =
        json.encodeToString(
            buildJsonObject {
                put("graphicId", graphicId)
            }
        )

    private fun buildPromptWithHistory(
        id: String,
        finalUserContent: String,
        chatHistory: List<MessageEntity>,
        providerParams: LLMParams?,
        isAnthropic: Boolean,
        patientProfile: PatientProfile? = null,
        systemInstruction: String = SystemPrompt.RETRIEVAL_SYSTEM_PROMPT,
        maxHistoryTurns: Int = MAX_CHAT_HISTORY_TURNS,
        truncateAssistantHistoryChars: Int? = null,
        includePatientInSystem: Boolean = true
    ): Prompt {
        val cache = if (isAnthropic) AnthropicCacheControl.Default else null
        val patientBlock = if (includePatientInSystem && patientProfile != null) SystemPrompt.patientContextBlock(patientProfile) else ""

        // Pair filtering: only include user messages that are followed by a valid (non-error, non-cancelled) assistant reply.
        // This prevents orphaned user messages from failed turns from causing consecutive user messages in the prompt.
        val validHistory = mutableListOf<MessageEntity>()
        var pendingUser: MessageEntity? = null
        for (msg in chatHistory) {
            when {
                msg.role == "user" && !msg.isError -> {
                    pendingUser = msg
                }
                msg.role == "assistant" && !msg.isError && msg.role != "cancelled" -> {
                    if (pendingUser != null) {
                        validHistory.add(pendingUser)
                        validHistory.add(msg)
                        pendingUser = null
                    }
                }
                else -> {
                    // Encountered an error, cancellation, or unexpected role -> discard pending user message
                    pendingUser = null
                }
            }
        }

        val historyTurns = validHistory.takeLast(maxHistoryTurns)

        return prompt(id = id, params = providerParams ?: LLMParams()) {
            system(systemInstruction, cache = cache)
            if (includePatientInSystem && patientBlock.isNotBlank()) {
                system(patientBlock)
            }
            historyTurns.forEach { msg ->
                if (msg.role == "user") {
                    user(msg.content)
                } else {
                    val content = if (truncateAssistantHistoryChars != null && msg.content.length > truncateAssistantHistoryChars) {
                        msg.content.take(truncateAssistantHistoryChars) + "…"
                    } else {
                        msg.content
                    }
                    assistant(content)
                }
            }
            user(finalUserContent)
        }
    }

    private fun buildInitialRetrievalPrompt(
        question: String,
        patientProfile: PatientProfile,
        chatHistory: List<MessageEntity>,
        providerParams: LLMParams?,
        isAnthropic: Boolean,
        rerankActive: Boolean = false
    ): Prompt = buildPromptWithHistory(
        id = "clinref-retrieval",
        finalUserContent = question,
        chatHistory = chatHistory,
        providerParams = providerParams,
        isAnthropic = isAnthropic,
        patientProfile = patientProfile,
        systemInstruction = if (rerankActive) {
            SystemPrompt.RETRIEVAL_RERANK_SYSTEM_PROMPT
        } else {
            SystemPrompt.RETRIEVAL_SYSTEM_PROMPT
        },
        maxHistoryTurns = 4,
        truncateAssistantHistoryChars = 300
    )

    private fun buildSynthesisPrompt(
        synthesisDirective: String,
        chatHistory: List<MessageEntity>,
        providerParams: LLMParams?,
        isAnthropic: Boolean
    ): Prompt = buildPromptWithHistory(
        id = "clinref-synthesis",
        finalUserContent = synthesisDirective,
        chatHistory = chatHistory,
        providerParams = providerParams,
        isAnthropic = isAnthropic,
        patientProfile = null,
        systemInstruction = SystemPrompt.SYNTHESIS_SYSTEM_PROMPT,
        maxHistoryTurns = 4,
        truncateAssistantHistoryChars = 300,
        includePatientInSystem = false
    )

    private fun extractQueryArg(argsStr: String): String {
        return try {
            val element = json.parseToJsonElement(argsStr)
            if (element is JsonObject) {
                element["query"]?.jsonPrimitive?.contentOrNull
                    ?: element["search_query"]?.jsonPrimitive?.contentOrNull
                    ?: element["searchQuery"]?.jsonPrimitive?.contentOrNull
                    ?: ""
            } else argsStr
        } catch (_: Exception) {
            argsStr
        }
    }

    private fun extractTopicIdArg(argsStr: String): String {
        return try {
            val element = json.parseToJsonElement(argsStr)
            if (element is JsonObject) {
                element["topicId"]?.jsonPrimitive?.contentOrNull
                    ?: element["topic_id"]?.jsonPrimitive?.contentOrNull
                    ?: ""
            } else {
                TOPIC_ID_NUM_REGEX.find(argsStr)?.value ?: ""
            }
        } catch (_: Exception) {
            TOPIC_ID_NUM_REGEX.find(argsStr)?.value ?: ""
        }
    }

    private fun extractSectionsArg(argsStr: String): Pair<String, List<String>> {
        return try {
            val element = json.parseToJsonElement(argsStr) as? JsonObject ?: return "" to emptyList()
            val topicId = (element["topicId"] as? JsonPrimitive)?.contentOrNull
                ?: (element["topic_id"] as? JsonPrimitive)?.contentOrNull
                ?: ""

            fun parseIds(el: kotlinx.serialization.json.JsonElement?): List<String>? = when (el) {
                is kotlinx.serialization.json.JsonArray ->
                    el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotEmpty() }
                is JsonPrimitive ->
                    el.contentOrNull?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                else -> null
            }

            val sectionIds = parseIds(element["sectionIds"])
                ?: parseIds(element["section_ids"])
                ?: emptyList()

            topicId to sectionIds
        } catch (_: Exception) {
            "" to emptyList()
        }
    }

    private fun extractGraphicIdArg(argsStr: String): String {
        return try {
            val element = json.parseToJsonElement(argsStr)
            if (element is JsonObject) {
                element["graphicId"]?.jsonPrimitive?.contentOrNull
                    ?: element["graphic_id"]?.jsonPrimitive?.contentOrNull
                    ?: ""
            } else argsStr
        } catch (_: Exception) {
            argsStr
        }
    }
}

