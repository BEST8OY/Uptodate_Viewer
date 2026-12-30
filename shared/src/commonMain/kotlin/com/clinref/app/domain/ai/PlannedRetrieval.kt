package com.clinref.app.domain.ai

import com.clinref.app.data.local.entity.MessageEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Scope controlling UpToDate `topic_subtype` gating during planned hybrid retrieval.
 *
 * Uses pure database metadata (`medical_*` vs `drug_*`), zero English user-query wordlists.
 */
enum class QueryScope(val wireName: String) {
    MEDICAL("medical"),
    DRUG("drug"),
    BOTH("both");

    companion object {
        fun fromWire(raw: String?, default: QueryScope = BOTH): QueryScope =
            when (raw?.trim()?.lowercase()) {
                "medical" -> MEDICAL
                "drug" -> DRUG
                "both" -> BOTH
                else -> default
            }
    }
}

data class PlannedQuery(
    val q: String,
    val scope: QueryScope = QueryScope.BOTH,
    val wantTables: Boolean = true
)

data class RetrievalPlan(
    val intent: String = "general",
    val facets: List<String> = emptyList(),
    val queries: List<PlannedQuery> = emptyList(),
    val needCalculator: Boolean = false,
    val resolvedQuestion: String = "",
    val rawOk: Boolean = true
)

data class SelectionDecision(
    val keepSections: List<String> = emptyList(),
    val keepTables: List<String> = emptyList(),
    val gapQueries: List<PlannedQuery> = emptyList(),
    val rawOk: Boolean = true
)

data class EvidenceBudgetStats(
    val sectionsIn: Int,
    val sectionsOut: Int,
    val sectionsTrimmed: Int,
    val tablesIn: Int,
    val tablesOut: Int,
    val tablesTrimmed: Int,
    val totalChars: Int,
    val droppedStubs: Int
)

/**
 * Pure Kotlin helpers for ClinRef's Plan -> Fan-Out -> Listwise Select / 1-Pass Gap-Fill ->
 * Budgeted Closed-Book Synthesis pipeline.
 *
 * Mirrors `python_prototype/src/clinref/agent/planner.py` with zero user-query wordlists.
 */
object PlannedRetrieval {
    const val DEFAULT_CANDIDATE_SECTIONS = 36
    const val EXPANDED_CANDIDATE_SECTIONS = 48
    const val DEFAULT_CANDIDATE_TABLES = 16
    const val DEFAULT_MAX_INLINE_TABLES = 8
    const val DEFAULT_MAX_EVIDENCE_CHARS = 256_000
    const val DEFAULT_MAX_SYNTHESIS_SECTIONS = 12
    const val COMPLEX_MAX_SYNTHESIS_SECTIONS = 16
    const val DEFAULT_MAX_SYNTHESIS_TABLES = 6
    const val COMPLEX_MAX_SYNTHESIS_TABLES = 8
    const val DEFAULT_MAX_GAPS = 2
    const val COMPLEX_MAX_GAPS = 3

    private const val SUBSUMED_MARKER = "(Content included in section ["
    private val CODE_FENCE_REGEX = Regex("""(?is)```(?:json)?\s*([\s\S]*?)\s*```""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val VALID_INTENTS = setOf(
        "ddx",
        "diagnosis",
        "workup",
        "treatment",
        "dosing",
        "interaction",
        "adverse_effect",
        "contraindication",
        "monitoring",
        "calculator",
        "general"
    )

    private val TRANSIENT_MARKERS = listOf(
        "server disconnected",
        "remoteprotocolerror",
        "connection reset",
        "connection aborted",
        "temporarily unavailable",
        "service unavailable",
        "resource_exhausted",
        "rate limit",
        "too many requests",
        "bad gateway",
        "gateway timeout",
        "internal server error",
        "timed out",
        "timeout",
        "readerror"
    )
    private val TRANSIENT_HTTP_STATUS_REGEX = Regex(
        """(?i)(?:(?:http|status|code|error|returned|response)[^\n\d]{0,12}\b(?:429|500|502|503|504)\b|\b(?:429|500|502|503|504)\s+(?:too many requests|internal server error|bad gateway|service unavailable|gateway timeout)\b)"""
    )

    val PLANNER_SYSTEM_PROMPT: String = """You are ClinRef's clinical retrieval planner for an offline UpToDate database.
Do NOT answer the medical question. Return strict JSON only (no prose or markdown outside JSON).

Schema:
{
  "intent": "ddx|diagnosis|workup|treatment|dosing|interaction|adverse_effect|contraindication|monitoring|calculator|general",
  "resolved_question": "",
  "facets": ["2-6 concise clinical facets covering key findings, risk factors, life stage, constraints, and urgent exclusions"],
  "queries": [
    {"q": "1-5 canonical English UpToDate keywords", "scope": "medical|drug|both", "want_tables": true}
  ],
  "need_calculator": false
}

Rules:
1. Normalize abbreviations, lay wording, typos, and non-English text into canonical English keywords. Strip filler words and irrelevant exact ages/sex—keep qualifiers that change guidance (e.g., neonate, pediatric, adolescent, pregnant, postpartum, lactation, elderly, immunocompromised, renal/hepatic impairment).
2. Emit 1-5 focused subqueries, each <=5 words—never combine unrelated entities or paste a vignette:
   - Bare single drug or disease name: 1 short query (1-3 words; do not add filler qualifiers).
   - Single-entity question: 1 focused query.
   - Drug-drug interaction or multi-drug lookup: 1 scope="drug" query per drug.
   - Comparing multiple drugs for a condition: 1 scope="medical" query for the condition guideline plus 1 scope="drug" query per drug (within the 5-query limit).
   - Score, calculator, or formula alongside a drug/condition: add 1 dedicated subquery (want_tables=false).
   - Broad DDx or complex multi-system vignette: 3-5 queries covering primary presentation, key etiologic buckets, population context, and urgent mimics.
3. Scope: "medical" for clinical reviews (DDx, diagnosis, workup, guidelines, management); "drug" for standalone drug monographs and drug-drug interactions; "both" when pairing a drug with a condition or when unsure.
4. Set need_calculator=true when the inquiry asks for a clinical score, risk calculator, severity score, or equation/formula.
5. If `<recent_conversation>` is absent, always leave `resolved_question` as "". Otherwise, if the inquiry depends on prior context, rewrite it as a self-contained question in the inquiry's language, carrying forward only needed constraints/diagnoses/medications."""

    val SELECTOR_SYSTEM_PROMPT: String = """You are ClinRef's clinical evidence selector. Given the inquiry, facets, and UpToDate candidate sections (S1..Sn) and tables (T1..Tm), choose the most relevant, non-redundant bundle for synthesis.
Do NOT answer the medical question. Return strict JSON only.

Schema:
{
  "keep_sections": ["S1", "S4"],
  "keep_tables": ["T1", "T2"],
  "gap_queries": [
    {"q": "1-5 canonical English keywords for a missing clinical facet", "scope": "medical|drug|both", "want_tables": true}
  ]
}

Rules:
1. Rank `keep_sections` most-relevant first (respect `max_sections` in `<limits>`). Fewer is better when fewer suffice; drop off-topic or duplicate noise ruthlessly.
2. Rank `keep_tables` most-relevant first (respect `max_tables` in `<limits>`). Keep only tables that directly answer the inquiry; skip staging/scoring tables unless grading or scoring is asked.
3. Cover all relevant clinical facets, including life-stage constraints, key differential categories (when DDx), and urgent exclusions.
4. Emit `gap_queries` (0 to `max_gaps` in `<limits>`) only if a major clinical facet, named drug, population guideline, or urgent mimic is genuinely absent. Each `gap_query` must be <=5 canonical English keywords (no filler words like `drugs`, `choices`, or `management`). Do NOT emit `gap_queries` for non-clinical details outside a medical reference. Otherwise set `"gap_queries": []`.
5. Use only exact keys listed in `<candidate_evidence>` (e.g., "S3", "T2"). Never invent keys."""

    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isComplexQuery(intent: String, queryCount: Int = 1): Boolean =
        intent.trim().equals("ddx", ignoreCase = true) || queryCount >= 4

    /** Returns default [QueryScope] implied by a planner [intent]. */
    fun defaultScopeForIntent(intent: String): QueryScope =
        when (intent.trim().lowercase()) {
            "ddx", "diagnosis", "workup" -> QueryScope.MEDICAL
            "dosing", "interaction" -> QueryScope.DRUG
            else -> QueryScope.BOTH
        }

    /** Returns Stage 1 candidate section cap: 48 for DDx or >=3 subqueries, 36 otherwise. */
    fun candidateSectionsForPlan(intent: String, queryCount: Int = 1): Int =
        if (intent.trim().equals("ddx", ignoreCase = true) || queryCount >= 3) {
            EXPANDED_CANDIDATE_SECTIONS
        } else {
            DEFAULT_CANDIDATE_SECTIONS
        }

    /** Returns `(maxSections, maxTables, maxGaps)` scaled up for broad DDx or multi-query plans. */
    fun synthesisCapsForPlan(
        intent: String,
        queryCount: Int = 1,
        configuredMaxSections: Int? = null,
        configuredMaxTables: Int? = null
    ): Triple<Int, Int, Int> {
        val isComplex = isComplexQuery(intent, queryCount)
        val secs = configuredMaxSections ?: if (isComplex) COMPLEX_MAX_SYNTHESIS_SECTIONS else DEFAULT_MAX_SYNTHESIS_SECTIONS
        val tbls = configuredMaxTables ?: if (isComplex) COMPLEX_MAX_SYNTHESIS_TABLES else DEFAULT_MAX_SYNTHESIS_TABLES
        val gaps = if (isComplex) COMPLEX_MAX_GAPS else DEFAULT_MAX_GAPS
        return Triple(secs, tbls, gaps)
    }

    fun parseJsonObject(raw: String): JsonObject? {
        val cleaned = ReasoningTokenSanitizer.stripReasoning(raw).trim()
        if (cleaned.isEmpty()) return null
        val candidates = ArrayList<String>(3)
        CODE_FENCE_REGEX.findAll(cleaned).forEach { match ->
            val fenced = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (fenced.isNotEmpty()) candidates.add(fenced)
        }
        candidates.add(cleaned)
        for (cand in candidates) {
            try {
                val parsed = jsonParser.parseToJsonElement(cand)
                if (parsed is JsonObject) return parsed
            } catch (_: Exception) {
                // Fall through to balanced object extraction.
            }
            val balanced = extractBalancedJsonObject(cand) ?: continue
            try {
                val parsed = jsonParser.parseToJsonElement(balanced)
                if (parsed is JsonObject) return parsed
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private fun extractBalancedJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start == -1) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (idx in start until text.length) {
            val ch = text[idx]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, idx + 1)
                }
            }
        }
        return null
    }

    private fun cleanPlannedQueries(
        rawElement: JsonElement?,
        maxQueries: Int,
        defaultScope: QueryScope
    ): List<PlannedQuery> {
        val arr = rawElement as? JsonArray ?: return emptyList()
        val out = ArrayList<PlannedQuery>(minOf(maxQueries, arr.size))
        val seen = HashSet<Pair<String, QueryScope>>()
        for (item in arr) {
            val (qRaw, scope, wantTables) = when (item) {
                is JsonPrimitive -> Triple(item.contentOrNull.orEmpty(), defaultScope, true)
                is JsonObject -> {
                    val qText = (item["q"] as? JsonPrimitive)?.contentOrNull
                        ?: (item["query"] as? JsonPrimitive)?.contentOrNull
                        ?: ""
                    val sc = QueryScope.fromWire((item["scope"] as? JsonPrimitive)?.contentOrNull, defaultScope)
                    val wt = (item["want_tables"] as? JsonPrimitive)?.booleanOrNull
                        ?: (item["wantTables"] as? JsonPrimitive)?.booleanOrNull
                        ?: true
                    Triple(qText, sc, wt)
                }
                else -> continue
            }
            val cleanQ = qRaw.trim().replace(WHITESPACE_REGEX, " ")
            if (cleanQ.isEmpty()) continue
            val key = cleanQ.lowercase() to scope
            if (seen.add(key)) {
                out.add(PlannedQuery(q = cleanQ, scope = scope, wantTables = wantTables))
                if (out.size >= maxQueries) break
            }
        }
        return out
    }

    fun parseRetrievalPlan(
        raw: String,
        fallbackQuery: String,
        maxQueries: Int = 5
    ): RetrievalPlan {
        val fallback = fallbackQuery.trim()
        val obj = parseJsonObject(raw) ?: return RetrievalPlan(
            intent = "general",
            facets = if (fallback.isNotEmpty()) listOf(fallback.take(120)) else emptyList(),
            queries = if (fallback.isNotEmpty()) listOf(PlannedQuery(fallback, QueryScope.BOTH, true)) else emptyList(),
            rawOk = false
        )

        val rawIntent = (obj["intent"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
        val intent = if (rawIntent in VALID_INTENTS) rawIntent else "general"

        val facets = buildList {
            val rawFacets = obj["facets"] as? JsonArray
            rawFacets?.forEach { el ->
                val f = (el as? JsonPrimitive)?.contentOrNull?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty()
                if (f.isNotEmpty() && f !in this && size < 8) add(f)
            }
        }

        val defaultScope = defaultScopeForIntent(intent)
        val queries = cleanPlannedQueries(obj["queries"], maxQueries = maxQueries, defaultScope = defaultScope)
            .ifEmpty {
                if (fallback.isNotEmpty()) listOf(PlannedQuery(fallback, defaultScope, true)) else emptyList()
            }

        val needCalc = (obj["need_calculator"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["needCalculator"] as? JsonPrimitive)?.booleanOrNull
            ?: false
        val resolvedQuestion = ((obj["resolved_question"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["resolvedQuestion"] as? JsonPrimitive)?.contentOrNull)
            ?.trim()
            ?.replace(WHITESPACE_REGEX, " ")
            .orEmpty()

        return RetrievalPlan(
            intent = intent,
            facets = facets,
            queries = queries,
            needCalculator = needCalc,
            resolvedQuestion = resolvedQuestion,
            rawOk = true
        )
    }

    fun parseSelectionDecision(
        raw: String,
        validSectionKeys: Set<String>,
        validTableKeys: Set<String>,
        maxSections: Int = DEFAULT_MAX_SYNTHESIS_SECTIONS,
        maxTables: Int = DEFAULT_MAX_SYNTHESIS_TABLES,
        maxGaps: Int = DEFAULT_MAX_GAPS,
        defaultGapScope: QueryScope = QueryScope.BOTH
    ): SelectionDecision {
        val obj = parseJsonObject(raw) ?: return SelectionDecision(rawOk = false)

        fun filterKeys(el: JsonElement?, allowed: Set<String>, limit: Int): List<String> {
            val arr = el as? JsonArray ?: return emptyList()
            val out = ArrayList<String>(minOf(limit, arr.size))
            val seen = HashSet<String>()
            for (item in arr) {
                val key = (item as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (key in allowed && seen.add(key)) {
                    out.add(key)
                    if (out.size >= limit) break
                }
            }
            return out
        }

        return SelectionDecision(
            keepSections = filterKeys(obj["keep_sections"] ?: obj["keepSections"], validSectionKeys, maxSections),
            keepTables = filterKeys(obj["keep_tables"] ?: obj["keepTables"], validTableKeys, maxTables),
            gapQueries = cleanPlannedQueries(obj["gap_queries"] ?: obj["gapQueries"], maxGaps, defaultGapScope),
            rawOk = true
        )
    }

    /**
     * Format the last [maxTurns] prior user/assistant pairs for Planner/Selector context ONLY.
     * Stage 2 Synthesis stays strictly closed-book on `<retrieved_evidence>`.
     */
    fun formatRecentHistory(
        chatHistory: List<MessageEntity>,
        currentQuestion: String = "",
        maxTurns: Int = 4,
        maxAssistantChars: Int = 400,
        maxUserChars: Int = 300
    ): String {
        val filtered = mutableListOf<Pair<String, String>>()
        for (msg in chatHistory) {
            if (msg.isError) continue
            val role = msg.role.lowercase()
            if (role != "user" && role != "assistant") continue
            val text = ReasoningTokenSanitizer.stripReasoning(msg.content)
                .trim()
                .replace(WHITESPACE_REGEX, " ")
            if (text.isEmpty()) continue
            filtered.add(role to text)
        }
        val curNorm = currentQuestion.trim().replace(WHITESPACE_REGEX, " ")
        if (filtered.isNotEmpty() && filtered.last().first == "user" && (curNorm.isEmpty() || filtered.last().second == curNorm)) {
            filtered.removeAt(filtered.lastIndex)
        }
        if (filtered.isEmpty()) return ""
        val window = filtered.takeLast(maxTurns.coerceAtLeast(1) * 2)
        return window.joinToString("\n") { (role, text) ->
            val cap = if (role == "user") maxUserChars else maxAssistantChars
            val clipped = if (text.length <= cap) text else text.take((cap - 3).coerceAtLeast(0)).trimEnd() + "..."
            val label = if (role == "user") "Clinician" else "Assistant"
            "$label: $clipped"
        }
    }

    fun formatPlannerUserPrompt(
        question: String,
        patientBlock: String = "",
        historyBlock: String = ""
    ): String = buildString {
        if (patientBlock.isNotBlank()) {
            appendLine("<active_patient_profile>")
            appendLine(patientBlock.trim())
            appendLine("</active_patient_profile>")
            appendLine()
        }
        if (historyBlock.isNotBlank()) {
            appendLine("<recent_conversation>")
            appendLine(historyBlock.trim())
            appendLine("</recent_conversation>")
            appendLine()
        }
        appendLine("<clinical_inquiry>")
        appendLine(question.trim())
        append("</clinical_inquiry>")
    }

    fun formatSelectorUserPrompt(
        question: String,
        plan: RetrievalPlan,
        sectionEntries: List<Pair<String, String>>,
        tableEntries: List<Pair<String, String>>,
        patientBlock: String = "",
        historyBlock: String = "",
        maxSections: Int = DEFAULT_MAX_SYNTHESIS_SECTIONS,
        maxTables: Int = DEFAULT_MAX_SYNTHESIS_TABLES,
        maxGaps: Int = DEFAULT_MAX_GAPS
    ): String = buildString {
        if (patientBlock.isNotBlank()) {
            appendLine("<active_patient_profile>")
            appendLine(patientBlock.trim())
            appendLine("</active_patient_profile>")
            appendLine()
        }
        if (historyBlock.isNotBlank()) {
            appendLine("<recent_conversation>")
            appendLine(historyBlock.trim())
            appendLine("</recent_conversation>")
            appendLine()
        }
        appendLine("<clinical_inquiry>")
        appendLine(question.trim())
        appendLine("</clinical_inquiry>")
        appendLine()
        appendLine("<intent>${plan.intent}</intent>")
        appendLine("<limits>max_sections=$maxSections, max_tables=$maxTables, max_gaps=$maxGaps</limits>")
        appendLine("<facets>")
        plan.facets.forEach { appendLine("- $it") }
        appendLine("</facets>")
        appendLine()
        appendLine("<candidate_evidence>")
        if (sectionEntries.isNotEmpty()) {
            appendLine("SECTIONS:")
            sectionEntries.forEach { (key, desc) -> appendLine("[$key] $desc") }
        }
        if (tableEntries.isNotEmpty()) {
            appendLine("TABLES:")
            tableEntries.forEach { (key, desc) -> appendLine("[$key] $desc") }
        }
        if (sectionEntries.isEmpty() && tableEntries.isEmpty()) {
            appendLine("(no candidates found)")
        }
        append("</candidate_evidence>")
    }

    private fun trimAtBoundary(text: String, limit: Int): Pair<String, Boolean> {
        val s = text.trim()
        if (limit <= 0) return "" to s.isNotEmpty()
        if (s.length <= limit) return s to false
        val nlMarker = "\n[... truncated for evidence budget ...]"
        val spMarker = " [... truncated for evidence budget ...]"
        val markerLen = maxOf(nlMarker.length, spMarker.length)
        if (limit <= markerLen) {
            return s.take(limit) to true
        }
        val innerLimit = limit - markerLen
        val head = s.take(innerLimit)
        val minCut = (innerLimit * 0.70).toInt()
        val nl = head.lastIndexOf('\n').takeIf { it >= minCut } ?: -1
        if (nl != -1) {
            return (head.substring(0, nl).trimEnd() + nlMarker) to true
        }
        val sent = maxOf(
            head.lastIndexOf(". ").takeIf { it >= minCut } ?: -1,
            head.lastIndexOf("; ").takeIf { it >= minCut } ?: -1
        )
        if (sent != -1) {
            return (head.substring(0, sent + 1).trimEnd() + spMarker) to true
        }
        val ws = head.lastIndexOf(' ').takeIf { it >= minCut } ?: -1
        val cut = if (ws != -1) ws else innerLimit
        return (head.substring(0, cut).trimEnd() + spMarker) to true
    }

    private fun waterFillCaps(lengths: List<Int>, maxTotalChars: Int): IntArray {
        val caps = IntArray(lengths.size)
        if (lengths.isEmpty() || maxTotalChars <= 0) return caps
        var total = 0L
        for (len in lengths) total += len
        if (total <= maxTotalChars) {
            for (i in lengths.indices) caps[i] = lengths[i]
            return caps
        }
        val order = lengths.indices.sortedBy { lengths[it] }
        var remainingBudget = maxTotalChars
        var remainingCount = order.size
        var k = 0
        while (k < order.size) {
            val idx = order[k]
            val fairShare = remainingBudget / remainingCount
            if (lengths[idx] <= fairShare) {
                caps[idx] = lengths[idx]
                remainingBudget -= lengths[idx]
                remainingCount--
                k++
            } else {
                break
            }
        }
        if (remainingCount > 0) {
            val base = remainingBudget / remainingCount
            var extra = remainingBudget % remainingCount
            while (k < order.size) {
                val idx = order[k]
                caps[idx] = base + if (extra > 0) 1 else 0
                if (extra > 0) extra--
                k++
            }
        }
        return caps
    }

    /**
     * Packs selected sections and tables under [maxTotalChars] using equal max-min fair
     * ("water-filling") allocation so short items stay untouched, free budget is never wasted,
     * and all selected facets survive without fixed per-section/table caps.
     */
    fun packEvidenceBudget(
        sections: List<FetchedSection>,
        graphics: List<FetchedGraphic>,
        maxTotalChars: Int = DEFAULT_MAX_EVIDENCE_CHARS,
        maxSections: Int = DEFAULT_MAX_SYNTHESIS_SECTIONS,
        maxTables: Int = DEFAULT_MAX_SYNTHESIS_TABLES
    ): Triple<List<FetchedSection>, List<FetchedGraphic>, EvidenceBudgetStats> {
        val hasReal = sections.any { !it.contentSnippet.trimStart().startsWith(SUBSUMED_MARKER) }
        var droppedStubs = 0
        val realSections = sections.filter { sec ->
            if (hasReal && sec.contentSnippet.trimStart().startsWith(SUBSUMED_MARKER)) {
                droppedStubs++
                false
            } else {
                true
            }
        }
        val keepSecs = realSections.take(maxSections)
        val keepTbls = graphics.take(maxTables)

        val secTexts = keepSecs.map { it.contentSnippet.trim() }
        val tblTexts = keepTbls.map { it.markdown.trim() }
        val caps = waterFillCaps(secTexts.map { it.length } + tblTexts.map { it.length }, maxTotalChars)

        var usedChars = 0
        var trimmedSecs = 0
        var trimmedTbls = 0
        val outSecs = ArrayList<FetchedSection>(keepSecs.size)
        val outTbls = ArrayList<FetchedGraphic>(keepTbls.size)

        for (i in keepSecs.indices) {
            val (snippet, trimmed) = trimAtBoundary(secTexts[i], caps[i])
            if (trimmed) trimmedSecs++
            outSecs.add(keepSecs[i].copy(contentSnippet = snippet))
            usedChars += snippet.length
        }

        val secCount = keepSecs.size
        for (i in keepTbls.indices) {
            val (md, trimmed) = trimAtBoundary(tblTexts[i], caps[secCount + i])
            if (trimmed) trimmedTbls++
            outTbls.add(keepTbls[i].copy(markdown = md))
            usedChars += md.length
        }

        return Triple(
            outSecs,
            outTbls,
            EvidenceBudgetStats(
                sectionsIn = sections.size,
                sectionsOut = outSecs.size,
                sectionsTrimmed = trimmedSecs,
                tablesIn = graphics.size,
                tablesOut = outTbls.size,
                tablesTrimmed = trimmedTbls,
                totalChars = usedChars,
                droppedStubs = droppedStubs
            )
        )
    }

    fun isTransientError(error: Throwable): Boolean {
        if (error is kotlinx.coroutines.CancellationException) return false
        val name = (error::class.simpleName ?: "").lowercase()
        if ("timeout" in name || "connection" in name || "eof" in name || "socket" in name) return true
        val msg = (error.message ?: "").lowercase()
        return TRANSIENT_MARKERS.any { it in msg } || TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)
    }
}
