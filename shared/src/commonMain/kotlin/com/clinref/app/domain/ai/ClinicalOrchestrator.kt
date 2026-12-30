package com.clinref.app.domain.ai

import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicCacheControl
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.IncompleteStreamException
import ai.koog.prompt.streaming.StreamFrame
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.local.entity.MessageEntity
import com.clinref.app.domain.embeddings.PlannedCandidateSection
import com.clinref.app.domain.embeddings.PlannedCandidateTable
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import com.clinref.shared.platform.PlatformLogger as Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

/**
 * Planned clinical inquiry orchestrator.
 *
 * Single deterministic pipeline (zero user-query wordlists):
 * - Stage 0: Small-talk classifier (immediate canned reply; zero LLM calls).
 * - Stage 1: Plan -> Subtype-Aware Parallel Hybrid/Lexical Fan-Out -> Fast-Path (single-entity
 *   exact match) OR Opaque-Key Listwise Selector (`S1..Sn` / `T1..Tm`) + optional 1-pass Gap-Fill.
 * - Stage 2: Budget-capped (`256 KB` flat water-filling) closed-book clinical synthesis
 *   with live word-by-word streaming, transient-error retry, and strictly synced UI citations.
 */
class ClinicalOrchestrator(
    private val medicalDatabaseTools: MedicalDatabaseTools,
    private val secureLogger: SecureLogger? = null,
    private val semanticRetrievalService: SemanticRetrievalService? = null
) {
    companion object {
        private const val TAG = "ClinicalOrchestrator"
        const val MAX_CHAT_HISTORY_TURNS = 100
        private val EXACT_MATCH_TYPES = setOf("exact", "normalized")
    }

    data class ExecutionResult(
        val content: String,
        val topicRefs: List<TopicRef> = emptyList(),
        val graphicRefs: List<GraphicRef> = emptyList(),
        val tokenUsage: StreamingManager.TokenUsage = StreamingManager.TokenUsage()
    )

    suspend fun runTurn(
        question: String,
        patientProfile: PatientProfile,
        chatHistory: List<MessageEntity>,
        executor: PromptExecutor,
        model: LLModel,
        providerParams: LLMParams?,
        streamingManager: StreamingManager,
        isAnthropic: Boolean = false,
        turnId: String? = null,
        plannerExecutor: PromptExecutor? = null,
        plannerModel: LLModel? = null,
        plannerParams: LLMParams? = null,
        maxEvidenceChars: Int = PlannedRetrieval.DEFAULT_MAX_EVIDENCE_CHARS,
        maxSynthesisSections: Int? = null,
        maxSynthesisTables: Int? = null
    ): ExecutionResult {
        val trimmedQuestion = question.trim()

        // STAGE 0: Small-talk gating (zero LLM calls)
        if (QuestionRouter.smallTalk(trimmedQuestion)) {
            Log.d(TAG, "Small talk detected: returning canned reply with zero LLM calls")
            val canned = QuestionRouter.CANNED_FALLBACK_REPLY
            streamingManager.onStreamingTextDelta(canned, turnId = turnId)
            val usage = StreamingManager.TokenUsage()
            streamingManager.onCompleted(canned, emptyList(), emptyList(), usage, turnId = turnId)
            return ExecutionResult(canned, emptyList(), emptyList(), usage)
        }

        val effPlannerExec = plannerExecutor ?: executor
        val effPlannerModel = plannerModel ?: model
        val effPlannerParams = plannerParams ?: providerParams
        val cache = if (isAnthropic) AnthropicCacheControl.Default else null
        val patientBlock = SystemPrompt.patientContextBlock(patientProfile)
        val historyBlock = PlannedRetrieval.formatRecentHistory(
            chatHistory = chatHistory,
            currentQuestion = trimmedQuestion,
            maxTurns = 4
        )
        var totalPromptTokens = 0
        var totalCompletionTokens = 0

        fun recordUsage(msg: Message.Assistant) {
            val p = msg.metaInfo.inputTokensCount ?: 0
            val c = msg.metaInfo.outputTokensCount ?: 0
            totalPromptTokens += p
            totalCompletionTokens += c
            streamingManager.onLlmCallCompleted(p, c, p + c, turnId = turnId)
        }

        // 1. Planner (LLM Call #1 — strict JSON)
        streamingManager.onPlannedStepStarting(
            stepId = "step_plan",
            title = "Plan Queries",
            liveStatus = "Planning searches…",
            turnId = turnId
        )
        val plannerPrompt = prompt(id = "clinref-planner", params = effPlannerParams ?: LLMParams()) {
            system(PlannedRetrieval.PLANNER_SYSTEM_PROMPT, cache = cache)
            user(PlannedRetrieval.formatPlannerUserPrompt(trimmedQuestion, patientBlock, historyBlock))
        }
        val planReply = executeWithRetry(effPlannerExec, plannerPrompt, effPlannerModel)
        recordUsage(planReply)
        val plan = PlannedRetrieval.parseRetrievalPlan(
            raw = planReply.textContent(),
            fallbackQuery = trimmedQuestion,
            maxQueries = 5
        )
        streamingManager.onPlannedStepCompleted(
            stepId = "step_plan",
            detail = pluralize(plan.queries.size, "query", "queries"),
            turnId = turnId
        )
        Log.i(TAG, "[planned] plan ok=${plan.rawOk} intent=${plan.intent} queries=${plan.queries.size} facets=${plan.facets.size} needCalc=${plan.needCalculator}")

        // 2. Parallel Local Hybrid Fan-Out (or FTS5 lexical fallback when embeddings unavailable)
        streamingManager.onPlannedStepStarting(
            stepId = "step_search",
            title = "Search UpToDate",
            detail = if (plan.queries.size > 1) "${plan.queries.size} queries" else null,
            liveStatus = if (plan.queries.size == 1) "Searching UpToDate…" else "Searching UpToDate (${plan.queries.size} queries)…",
            turnId = turnId
        )
        val pool = runFanOut(
            plan.queries,
            plan.intent,
            plan.needCalculator,
            maxSecs = PlannedRetrieval.candidateSectionsForPlan(plan.intent, plan.queries.size),
            maxTbls = PlannedRetrieval.DEFAULT_CANDIDATE_TABLES
        )
        streamingManager.onPlannedStepCompleted(
            stepId = "step_search",
            detail = evidenceCountsLabel(pool.sections.size, pool.tables.size, emptyLabel = "No matches"),
            turnId = turnId
        )
        Log.i(
            TAG,
            "[planned] fanout mode=${pool.mode} ms=${pool.totalMs} cands=${pool.sections.size}s/${pool.tables.size}t " +
                "filtered=(handouts:${pool.filteredHandouts}, drugs:${pool.filteredDrugs})"
        )

        val (effMaxSections, effMaxTables, effMaxGaps) = PlannedRetrieval.synthesisCapsForPlan(
            intent = plan.intent,
            queryCount = plan.queries.size,
            configuredMaxSections = maxSynthesisSections,
            configuredMaxTables = maxSynthesisTables
        )
        val pickedSections = ArrayList<PlannedCandidateSection>(effMaxSections)
        val pickedTables = ArrayList<PlannedCandidateTable>(effMaxTables)
        val seenSecPairs = HashSet<Pair<String, String>>()
        val seenGids = HashSet<String>()

        fun addSection(sec: PlannedCandidateSection): Boolean {
            if (!seenSecPairs.add(sec.topicId to sec.sectionId)) return false
            pickedSections.add(sec)
            return true
        }

        fun addTable(tbl: PlannedCandidateTable): Boolean {
            val cleanGid = AiJsonUtils.cleanGraphicId(tbl.graphicId)
            if (!seenGids.add(cleanGid)) return false
            pickedTables.add(tbl)
            return true
        }

        // Fast-path for high-confidence single-query lookups (skips Selector -> 2 LLM calls total)
        val pq0 = pool.perQuery.firstOrNull()
        val isExact0 = pq0?.matchType?.lowercase() in EXACT_MATCH_TYPES
        val fastPath = plan.queries.size == 1 &&
            !plan.intent.equals("ddx", ignoreCase = true) &&
            pool.sections.isNotEmpty() &&
            if (pool.mode == "hybrid") (pq0?.maxTopicSim ?: 0f) >= 0.86f else isExact0

        if (fastPath) {
            pool.sections.take(minOf(12, effMaxSections)).forEach(::addSection)
            pool.tables.take(minOf(4, effMaxTables)).forEach(::addTable)
            Log.i(TAG, "[planned] fast-path skipped selector -> ${pickedSections.size}s/${pickedTables.size}t")
        } else if (pool.sections.isNotEmpty() || pool.tables.isNotEmpty()) {
            // 3. Listwise Selector (opaque keys S1..Sn / T1..Tm; factual tags instead of raw cosine floats)
            val secEntries = pool.sections.map { s ->
                val tag = when {
                    s.queryOrigin == "relatedCalculator" -> " [linked_calc]"
                    s.topicSubtype.startsWith("calc_") || s.sectionId == "FULL" -> " [calc]"
                    else -> ""
                }
                s.key to "${s.topicTitle} (${s.topicSubtype}) > ${s.heading}$tag | ${s.excerpt}"
            }
            val tblEntries = pool.tables.map { t ->
                val tag = if (t.fromM1) " [linked_in_text]" else ""
                t.key to "${t.title}$tag | ${t.excerpt}"
            }
            val selectorPrompt = prompt(id = "clinref-selector", params = effPlannerParams ?: LLMParams()) {
                system(PlannedRetrieval.SELECTOR_SYSTEM_PROMPT, cache = cache)
                user(
                    PlannedRetrieval.formatSelectorUserPrompt(
                        question = trimmedQuestion,
                        plan = plan,
                        sectionEntries = secEntries,
                        tableEntries = tblEntries,
                        patientBlock = patientBlock,
                        historyBlock = historyBlock,
                        maxSections = effMaxSections,
                        maxTables = effMaxTables,
                        maxGaps = effMaxGaps
                    )
                )
            }
            streamingManager.onPlannedStepStarting(
                stepId = "step_select",
                title = "Select Evidence",
                liveStatus = "Selecting best evidence…",
                turnId = turnId
            )
            val selReply = executeWithRetry(effPlannerExec, selectorPrompt, effPlannerModel)
            recordUsage(selReply)

            val secByKey = pool.sections.associateBy { it.key }
            val tblByKey = pool.tables.associateBy { it.key }
            val decision = PlannedRetrieval.parseSelectionDecision(
                raw = selReply.textContent(),
                validSectionKeys = secByKey.keys,
                validTableKeys = tblByKey.keys,
                maxSections = effMaxSections,
                maxTables = effMaxTables,
                maxGaps = effMaxGaps,
                defaultGapScope = PlannedRetrieval.defaultScopeForIntent(plan.intent)
            )
            val plannedQueryKeys = plan.queries.mapTo(HashSet()) { it.q.trim().lowercase() to it.scope }
            val maxTopicSimAcrossPlan = pool.perQuery.maxOfOrNull { it.maxTopicSim } ?: 0f
            val suppressGapOnLowSimEmptyKeep = pool.mode == "hybrid" &&
                decision.rawOk &&
                decision.keepSections.isEmpty() &&
                decision.keepTables.isEmpty() &&
                maxTopicSimAcrossPlan < 0.76f
            val dedupedGapQueries = if (suppressGapOnLowSimEmptyKeep) {
                emptyList()
            } else {
                decision.gapQueries.filter {
                    (it.q.trim().lowercase() to it.scope) !in plannedQueryKeys
                }
            }
            val shouldFallback = !decision.rawOk ||
                (!suppressGapOnLowSimEmptyKeep &&
                    decision.keepSections.isEmpty() && decision.keepTables.isEmpty() &&
                    decision.gapQueries.isNotEmpty() && dedupedGapQueries.isEmpty())
            if (shouldFallback) {
                pool.sections.take(effMaxSections).forEach(::addSection)
                pool.tables.take(effMaxTables).forEach(::addTable)
                Log.w(TAG, "[planned] selector fallback -> ${pickedSections.size}s/${pickedTables.size}t")
            } else {
                decision.keepSections.mapNotNull { secByKey[it] }.forEach(::addSection)
                decision.keepTables.mapNotNull { tblByKey[it] }.forEach(::addTable)
                Log.i(TAG, "[planned] select ok=true kept=${pickedSections.size}s/${pickedTables.size}t gaps=${dedupedGapQueries.size}")
            }
            streamingManager.onPlannedStepCompleted(
                stepId = "step_select",
                detail = evidenceCountsLabel(pickedSections.size, pickedTables.size, emptyLabel = "None selected"),
                turnId = turnId
            )

            // 4. Optional 1-Pass Gap-Fill (strictly bounded append; never evicts Selector picks)
            if (dedupedGapQueries.isNotEmpty()) {
                streamingManager.onPlannedStepStarting(
                    stepId = "step_gap",
                    title = "Follow-up Search",
                    detail = pluralize(dedupedGapQueries.size, "query", "queries"),
                    liveStatus = "Checking missing details…",
                    turnId = turnId
                )
                val gapPool = runFanOut(
                    queries = dedupedGapQueries,
                    intent = plan.intent,
                    needCalculator = false,
                    maxSecs = dedupedGapQueries.size * 2,
                    maxTbls = dedupedGapQueries.size,
                    maxPerTopicOverride = 1,
                    allowDeferredBackfill = false,
                    strictTableCap = true
                )

                val existingTopics = pickedSections.mapTo(HashSet()) { it.topicId }
                val sameTopicAdded = HashSet<String>()
                var addedGapSecs = 0
                var addedGapTbls = 0
                for (gs in gapPool.sections) {
                    if (gs.topicId !in existingTopics && addSection(gs)) addedGapSecs++
                }
                for (gs in gapPool.sections) {
                    if (gs.topicId in existingTopics && gs.topicId !in sameTopicAdded && addSection(gs)) {
                        sameTopicAdded.add(gs.topicId)
                        addedGapSecs++
                    }
                }
                for (gt in gapPool.tables) {
                    if (addTable(gt)) addedGapTbls++
                }
                streamingManager.onPlannedStepCompleted(
                    stepId = "step_gap",
                    detail = evidenceCountsLabel(addedGapSecs, addedGapTbls, emptyLabel = "No additions"),
                    turnId = turnId
                )
            }
        }

        if (pickedSections.isEmpty() && pickedTables.isEmpty()) {
            val abstention = SystemPrompt.CANONICAL_ABSTENTION
            streamingManager.onStreamingTextDelta(abstention, turnId = turnId)
            val usage = StreamingManager.TokenUsage(totalPromptTokens, totalCompletionTokens, totalPromptTokens + totalCompletionTokens)
            streamingManager.onCompleted(abstention, emptyList(), emptyList(), usage, turnId = turnId)
            return ExecutionResult(abstention, emptyList(), emptyList(), usage)
        }

        // 5. Stage 2 Evidence Budget (flat 256 KB water-filling across all selected items)
        val knownTopicTitles = HashMap<String, String>(pickedSections.size)
        pickedSections.forEach { s ->
            if (s.topicId.isNotBlank() && s.topicTitle.isNotBlank()) {
                knownTopicTitles.putIfAbsent(s.topicId, s.topicTitle)
            }
        }
        val rawSections = pickedSections.map { s ->
            FetchedSection(
                topicId = s.topicId,
                topicTitle = s.topicTitle,
                sectionId = s.sectionId,
                sectionTitle = s.heading,
                contentSnippet = s.fullMarkdown,
                relevanceScore = s.score.toDouble()
            )
        }
        val rawGraphics = pickedTables.map { t ->
            val pid = t.parentTopicId.trim()
            val parentTopicTitle = if (pid.isNotEmpty()) {
                knownTopicTitles.getOrPut(pid) { medicalDatabaseTools.getTopicTitle(pid).orEmpty() }
            } else {
                ""
            }
            FetchedGraphic(
                graphicId = AiJsonUtils.cleanGraphicId(t.graphicId),
                title = t.title,
                markdown = t.fullMarkdown,
                topicId = pid,
                topicTitle = parentTopicTitle,
                relevanceScore = t.score.toDouble()
            )
        }
        val (cappedSecs, cappedTbls, budgetStats) = PlannedRetrieval.packEvidenceBudget(
            sections = rawSections,
            graphics = rawGraphics,
            maxTotalChars = maxEvidenceChars,
            maxSections = maxOf(effMaxSections, rawSections.size),
            maxTables = maxOf(effMaxTables, rawGraphics.size)
        )
        Log.i(TAG, "[planned] budget ${budgetStats.sectionsOut}/${budgetStats.sectionsIn}s ${budgetStats.tablesOut}/${budgetStats.tablesIn}t ${budgetStats.totalChars} chars")

        // 6. Stage 2 Closed-Book Streaming Synthesis (zero tools, strict <retrieved_evidence>)
        streamingManager.onPlannedEvidenceSelected(
            sources = buildDiscoveredSources(cappedSecs, cappedTbls),
            sectionKeys = cappedSecs.map { it.topicId to it.sectionId },
            graphicIds = cappedTbls.map { AiJsonUtils.cleanGraphicId(it.graphicId) },
            turnId = turnId
        )
        streamingManager.onSynthesisStarting(turnId = turnId)
        val budgetedCtx = TurnContext(
            patientProfile = patientProfile,
            fetchedSections = cappedSecs,
            fetchedGraphics = cappedTbls,
            graphicIds = cappedTbls.map { it.graphicId }.toSet()
        )
        val followupContext = if (historyBlock.isNotBlank()) {
            plan.resolvedQuestion.trim().takeIf { it.isNotEmpty() && !it.equals(trimmedQuestion, ignoreCase = true) }.orEmpty()
        } else {
            ""
        }
        val synthesisDirective = SystemPrompt.formatSynthesisPrompt(trimmedQuestion, budgetedCtx, followupContext)
        val synthesisPrompt = prompt(id = "clinref-synthesis", params = providerParams ?: LLMParams()) {
            system(SystemPrompt.SYNTHESIS_SYSTEM_PROMPT, cache = cache)
            user(synthesisDirective)
        }

        var (draftText, stage2Usage) = try {
            streamSynthesisCall(synthesisPrompt, model, executor, streamingManager, turnId = turnId)
        } catch (e: Exception) {
            if (!PlannedRetrieval.isTransientError(e)) throw e
            Log.w(TAG, "Stage 2 streaming transient error (${e.message}); falling back with retry.")
            delay(3_000L)
            fallbackNonStreamingSynthesis(synthesisPrompt, model, executor, streamingManager, turnId = turnId)
        }
        totalPromptTokens += stage2Usage.promptTokens
        totalCompletionTokens += stage2Usage.completionTokens

        if (draftText.isBlank()) {
            draftText = SystemPrompt.CANONICAL_ABSTENTION
            streamingManager.onStreamingTextDelta(draftText, turnId = turnId)
        }

        // Citations are ALWAYS deterministically derived from the exact budgeted evidence sent to Stage 2.
        val topicRefs = buildBudgetedTopicRefs(cappedSecs)
        val graphicRefs = cappedTbls.map { g ->
            GraphicRef(
                graphicId = AiJsonUtils.cleanGraphicId(g.graphicId),
                label = g.title.ifBlank { "Table ${g.graphicId}" },
                topicId = g.topicId.takeIf { it.isNotBlank() }
            )
        }
        val totalUsage = StreamingManager.TokenUsage(totalPromptTokens, totalCompletionTokens, totalPromptTokens + totalCompletionTokens)
        streamingManager.onCompleted(draftText, topicRefs, graphicRefs, totalUsage, turnId = turnId)
        return ExecutionResult(draftText, topicRefs, graphicRefs, totalUsage)
    }

    private suspend fun runFanOut(
        queries: List<PlannedQuery>,
        intent: String,
        needCalculator: Boolean,
        maxSecs: Int,
        maxTbls: Int,
        maxPerTopicOverride: Int? = null,
        allowDeferredBackfill: Boolean = true,
        strictTableCap: Boolean = false
    ) = if (semanticRetrievalService?.isTier1Ready == true) {
        semanticRetrievalService.searchHybridBatch(
            queries = queries,
            tools = medicalDatabaseTools,
            intent = intent,
            needCalculator = needCalculator,
            maxCandidateSections = maxSecs,
            maxCandidateTables = maxTbls,
            maxSectionsPerTopic = maxPerTopicOverride ?: if (queries.size > 1) 2 else 3,
            allowDeferredBackfill = allowDeferredBackfill,
            strictTableCap = strictTableCap
        )
    } else {
        SemanticRetrievalService.fanoutLexicalOnly(
            queries = queries,
            tools = medicalDatabaseTools,
            intent = intent,
            needCalculator = needCalculator,
            maxCandidateSections = maxSecs,
            maxCandidateTables = maxTbls,
            maxSectionsPerTopic = maxPerTopicOverride ?: if (queries.size > 1) 2 else 3,
            allowDeferredBackfill = allowDeferredBackfill,
            strictTableCap = strictTableCap
        )
    }

    private suspend fun executeWithRetry(
        executor: PromptExecutor,
        prompt: Prompt,
        model: LLModel,
        maxRetries: Int = 2,
        backoffMs: Long = 3_000L
    ): Message.Assistant {
        var attempt = 0
        while (true) {
            try {
                return executor.execute(prompt, model, emptyList())
            } catch (e: Exception) {
                if (attempt >= maxRetries || !PlannedRetrieval.isTransientError(e)) throw e
                attempt++
                val delayMs = backoffMs * (1L shl (attempt - 1))
                Log.w(TAG, "Transient LLM error (${e.message}); retry $attempt/$maxRetries in ${delayMs}ms")
                delay(delayMs)
            }
        }
    }

    private fun buildDiscoveredSources(
        sections: List<FetchedSection>,
        graphics: List<FetchedGraphic>
    ): List<StreamingManager.DiscoveredSource> {
        val topicTitles = LinkedHashMap<String, String>()
        val topicSectionCounts = LinkedHashMap<String, LinkedHashSet<String>>()
        for (sec in sections) {
            if (sec.topicId.isBlank()) continue
            topicTitles.putIfAbsent(sec.topicId, sec.topicTitle.ifBlank { sec.topicId })
            topicSectionCounts.getOrPut(sec.topicId) { LinkedHashSet() }.add(sec.sectionId)
        }
        val out = ArrayList<StreamingManager.DiscoveredSource>(topicTitles.size + graphics.size)
        for ((tid, title) in topicTitles) {
            out.add(
                StreamingManager.DiscoveredSource(
                    topicId = tid,
                    title = title,
                    isGraphic = false,
                    sectionsRead = topicSectionCounts[tid]?.size ?: 0
                )
            )
        }
        for (gfx in graphics) {
            val gid = AiJsonUtils.cleanGraphicId(gfx.graphicId)
            if (gid.isBlank()) continue
            out.add(
                StreamingManager.DiscoveredSource(
                    topicId = gid,
                    title = gfx.title.ifBlank { "Table $gid" },
                    isGraphic = true
                )
            )
        }
        return out
    }

    private fun pluralize(count: Int, singular: String, plural: String): String =
        "$count ${if (count == 1) singular else plural}"

    private fun evidenceCountsLabel(sections: Int, tables: Int, emptyLabel: String): String {
        val parts = buildList {
            if (sections > 0) add(pluralize(sections, "section", "sections"))
            if (tables > 0) add(pluralize(tables, "table", "tables"))
        }
        return if (parts.isEmpty()) emptyLabel else parts.joinToString(" · ")
    }

    private fun buildBudgetedTopicRefs(
        sections: List<FetchedSection>
    ): List<TopicRef> {
        val out = ArrayList<TopicRef>(sections.size)
        val seenPairs = HashSet<Pair<String, String>>()
        for (sec in sections) {
            if (!seenPairs.add(sec.topicId to sec.sectionId)) continue
            val cleanSecId = if (sec.sectionId.equals("FULL", ignoreCase = true)) "" else sec.sectionId
            val label = sec.sectionTitle.trimStart('-', '–', '—', ' ').trim()
                .ifBlank { sec.topicTitle.ifBlank { sec.topicId } }
            out.add(
                TopicRef(
                    topicId = sec.topicId,
                    sectionId = cleanSecId,
                    label = label,
                    topicTitle = sec.topicTitle,
                    isGraphic = false
                )
            )
        }
        return out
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
            return fallbackNonStreamingSynthesis(prompt, model, executor, streamingManager, turnId = turnId)
        }

        val cleaned = ReasoningTokenSanitizer.stripReasoning(textAccumulator.toString())
        if (!streamCompleted && cleaned.isBlank()) {
            Log.w(TAG, "Stream ended without completion frame and produced blank clinical text. Executing non-streaming synthesis fallback.")
            return fallbackNonStreamingSynthesis(prompt, model, executor, streamingManager, turnId = turnId)
        }
        if (!streamCompleted) streamingManager.onStreamingEnd(turnId = turnId)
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
        val assistantResponse: Message.Assistant = executeWithRetry(executor, prompt, model)
        val rawContent = assistantResponse.textContent()
        val p = assistantResponse.metaInfo.inputTokensCount ?: 0
        val c = assistantResponse.metaInfo.outputTokensCount ?: 0
        val fallbackUsage = StreamingManager.TokenUsage(p, c, p + c)
        if (rawContent.isNotBlank()) streamingManager.onStreamingTextDelta(rawContent, turnId = turnId)
        streamingManager.onStreamingEnd(turnId = turnId)
        streamingManager.onLlmCallCompleted(p, c, p + c, turnId = turnId)
        return ReasoningTokenSanitizer.stripReasoning(rawContent) to fallbackUsage
    }
}
