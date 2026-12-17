package com.clinref.app.domain.ai

import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.OutlineGraphicItem
import com.clinref.app.data.OutlineSectionItem
import com.clinref.app.data.RelatedTopicItem
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.TopicOverviewResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
enum class DecisionMode {
    OFF,
    RERANK
}

@Serializable
data class DecisionConfig(
    val enableRetrievalRerank: Boolean = true,
    val autoPrefetch: Boolean = false,
    val sectionScoreThreshold: Double = DEFAULT_SECTION_THRESHOLD,
    val tableScoreThreshold: Double = DEFAULT_TABLE_THRESHOLD,
    val topicScoreThreshold: Double = DEFAULT_TOPIC_THRESHOLD,
    val topKSections: Int = DEFAULT_TOP_K_SECTIONS,
    val topKTables: Int = DEFAULT_TOP_K_TABLES,
    val topKTopics: Int = DEFAULT_TOP_K_TOPICS,
    val searchDrugMonographThreshold: Double = DEFAULT_SEARCH_DRUG_THRESHOLD,
    val overviewDrugMonographThreshold: Double = DEFAULT_OVERVIEW_DRUG_THRESHOLD,
    val tableDataThreshold: Double = DEFAULT_TABLE_DATA_THRESHOLD,
    val maxPrefetchedTopicsPerTurn: Int = DEFAULT_MAX_PREFETCHED_TOPICS_PER_TURN
) {
    companion object {
        const val MAX_OUTLINE_SECTIONS_TO_SCORE = 250
        const val MAX_TABLE_GRAPHICS_TO_SCORE = 25
        const val MAX_RELATED_TOPICS_TO_SCORE = 25
        const val DEFAULT_SECTION_THRESHOLD = 1.8
        const val DEFAULT_TABLE_THRESHOLD = 1.7
        const val DEFAULT_TOPIC_THRESHOLD = 1.5
        const val DEFAULT_TOP_K_SECTIONS = 10
        const val DEFAULT_MAX_OVERFLOW_SECTIONS = 12
        const val DEFAULT_TOP_K_TABLES = 4
        const val DEFAULT_TOP_K_TOPICS = 5
        const val DEFAULT_SEARCH_DRUG_THRESHOLD = 0.70
        const val DEFAULT_OVERVIEW_DRUG_THRESHOLD = 0.75
        const val DEFAULT_TABLE_DATA_THRESHOLD = 0.70
        const val DEFAULT_ADDITIONAL_SOURCE_THRESHOLD = 0.70
        const val DEFAULT_MAX_PREFETCHED_TOPICS_PER_TURN = 3
    }
}

@Serializable
data class RankedItem(
    val id: String,
    val title: String,
    val score: Double,
    val confidence: Double = 0.0,
    val kind: String = "",
    val topLevel: Int = 0
)

@Serializable
data class SearchRerankResult(
    val rankedTopics: List<RankedItem> = emptyList(),
    val topTopics: List<RankedItem> = emptyList(),
    val requiresDrugMonograph: Boolean = false,
    val drugMonographProb: Double = 0.0,
    val requiresTableData: Boolean = false,
    val tableDataProb: Double = 0.0,
    val ok: Boolean = true,
    val error: String? = null,
    val usage: DecisionUsage = DecisionUsage(),
    val latencyMs: Double = 0.0
)

@Serializable
data class OverviewRerankResult(
    val topicId: String,
    val topicTitle: String,
    val rankedSections: List<RankedItem> = emptyList(),
    val rankedGraphics: List<RankedItem> = emptyList(),
    val rankedRelatedTopics: List<RankedItem> = emptyList(),
    val recommendedSectionIds: List<String> = emptyList(),
    val recommendedGraphicIds: List<String> = emptyList(),
    val recommendedRelatedTopics: List<RankedItem> = emptyList(),
    val overflowSectionIds: List<RankedItem> = emptyList(),
    val needsDrugMonograph: Boolean = false,
    val drugMonographProb: Double = 0.0,
    val needsAdditionalSource: Boolean = false,
    val additionalSourceProb: Double = 0.0,
    val ok: Boolean = true,
    val error: String? = null,
    val usage: DecisionUsage = DecisionUsage(),
    val latencyMs: Double = 0.0
)

/**
 * Phase-1 retrieval reranking and triage gates powered by Gemini Decisions (`gemini-decision-2`).
 */
object DecisionGates {

    private val SECTION_SPLIT_REGEX = Regex("(?m)(?=^===\\s*Section:)")
    private val TABLE_SPLIT_REGEX = Regex("(?m)(?=^###\\s*Graphic Table:)")
    private val COLLAPSE_WS_REGEX = Regex("\\s+")

    val RELEVANCE_RUBRIC: List<String> = listOf(
        "Irrelevant.",
        "Tangential: background only or wrong patient population.",
        "Supporting: secondary detail or indirect context.",
        "Essential: directly answers the inquiry (rule, dose, workup, monitoring, or criteria) for this patient."
    )

    val RELATED_TOPIC_RUBRIC: List<String> = listOf(
        "Irrelevant.",
        "Redundant: already covered by the open topic, or background only.",
        "Supplemental: useful extra context beyond the open topic.",
        "Essential missing source: specifically answers the question or patient population better than the open topic."
    )

    private val BOILERPLATE_SECTION_TITLES = setOf(
        "references",
        "literature review",
        "contributor disclosures",
        "author and editor disclosures",
        "author",
        "authors",
        "contributors",
        "section editor",
        "section editors",
        "deputy editor",
        "deputy editors",
        "acknowledgment",
        "acknowledgments",
        "society guideline links",
        "society guidelines links",
        "information for patients",
        "information for patients and families",
        "patient information",
        "topic outline"
    )

    fun isBoilerplateSection(title: String, level: Int = 1): Boolean {
        val clean = title.trim().lowercase()
        if (clean == "disclosures" && level == 1) return true
        return clean in BOILERPLATE_SECTION_TITLES
    }

    /**
     * Builds full ancestor breadcrumb paths (`Level 1 > Level 2 > Level 3 > ...`) for every section ID,
     * with cycle protection.
     */
    fun normalizeTopicId(rawTopicId: String?): String {
        val trimmed = rawTopicId?.trim().orEmpty()
        val stripped = trimmed.removePrefix("Topic-").removePrefix("topic-")
        return if (stripped.isNotEmpty() && stripped.all { it.isDigit() }) stripped else trimmed
    }

    fun buildSectionBreadcrumbs(sections: List<OutlineSectionItem>): Map<String, String> {
        val byId = sections.filter { it.id.isNotBlank() }.associateBy { it.id }
        val out = LinkedHashMap<String, String>(byId.size)
        for (sec in sections) {
            if (sec.id.isBlank()) continue
            val parts = ArrayList<String>(4)
            val visited = HashSet<String>(6)
            var cur: OutlineSectionItem? = sec
            while (cur != null && visited.add(cur.id)) {
                val t = cur.title.trim()
                if (t.isNotEmpty()) parts.add(t)
                cur = cur.parentId?.let { byId[it] }
            }
            out[sec.id] = parts.asReversed().joinToString(" > ").ifEmpty { sec.title.trim() }
        }
        return out
    }

    /**
     * Computes all nested descendant IDs (`level > sec.level` up to next `level <= sec.level`)
     * for each section ID in outline order.
     */
    fun computeDescendantsMap(sections: List<OutlineSectionItem>): Map<String, List<OutlineSectionItem>> {
        val out = LinkedHashMap<String, List<OutlineSectionItem>>(sections.size)
        for (i in sections.indices) {
            val sec = sections[i]
            if (sec.id.isBlank()) continue
            val desc = mutableListOf<OutlineSectionItem>()
            for (j in (i + 1) until sections.size) {
                val next = sections[j]
                if (next.level <= sec.level) break
                if (next.id.isNotBlank()) desc.add(next)
            }
            out[sec.id] = desc
        }
        return out
    }

    fun computeDescendantCounts(sections: List<OutlineSectionItem>): Map<String, Int> =
        computeDescendantsMap(sections).mapValues { (_, list) -> list.size }

    data class SectionFtsMaps(
        val directSnippets: Map<String, String>,
        val descendantNotes: Map<String, Pair<String, String>>,
        val digestLines: List<String>
    )

    /**
     * Maps FTS5 section hits onto both exact section IDs and their ancestor headings so
     * empty parent headings still receive subsection FTS evidence.
     */
    fun buildSectionFtsMaps(
        topicId: String,
        sections: List<OutlineSectionItem>,
        matchedSections: List<MatchedSectionHint>
    ): SectionFtsMaps {
        val normTopicId = normalizeTopicId(topicId)
        val byId = sections.filter { it.id.isNotBlank() }.associateBy { it.id }
        val direct = LinkedHashMap<String, String>()
        val descendantNotes = LinkedHashMap<String, Pair<String, String>>()
        val digestLines = mutableListOf<String>()

        for (sec in matchedSections) {
            if (normalizeTopicId(sec.topicId) != normTopicId || sec.sectionId.isBlank()) continue
            if (direct.containsKey(sec.sectionId)) continue
            val matchedItem = byId[sec.sectionId]
            if (matchedItem != null && isBoilerplateSection(matchedItem.title, matchedItem.level)) continue

            val snip = clipSnippetHint(sec.snippet, maxChars = 110)
            direct[sec.sectionId] = snip
            if (digestLines.size < 5) {
                val snipNote = if (snip.isNotEmpty()) ": \"$snip\"" else ""
                digestLines.add("- section [${sec.sectionId}] ${sec.heading}$snipNote")
            }

            // Roll descendant FTS match up to ancestor headings
            val leafTitle = matchedItem?.title?.takeIf { it.isNotBlank() }
                ?: sec.heading.substringAfterLast('>').trim()
            var pId = matchedItem?.parentId
            val visited = HashSet<String>(6)
            while (pId != null && visited.add(pId)) {
                val parent = byId[pId] ?: break
                descendantNotes.putIfAbsent(parent.id, leafTitle to snip)
                pId = parent.parentId
            }
        }
        return SectionFtsMaps(direct, descendantNotes, digestLines)
    }

    private fun formatSectionFtsHint(
        sectionId: String,
        ftsMaps: SectionFtsMaps
    ): String {
        val direct = ftsMaps.directSnippets[sectionId]
        if (direct != null) {
            return if (direct.isNotEmpty()) " [FTS match: \"$direct\"]" else " [FTS match]"
        }
        val first = ftsMaps.descendantNotes[sectionId] ?: return ""
        return if (first.second.isNotEmpty()) {
            " [FTS match in '${first.first}': \"${first.second}\"]"
        } else {
            " [FTS match in '${first.first}']"
        }
    }

    fun isSummaryAndRecommendationsTitle(title: String): Boolean {
        val normalized = title.trim().lowercase()
            .replace("&", "and")
            .replace(COLLAPSE_WS_REGEX, " ")
        return normalized == "summary and recommendations" || normalized == "summary and recommendation"
    }

    /**
     * Eliminates redundant parent/child section pairs from candidate section IDs.
     * When an ancestor or descendant is already chosen, skips duplicate coverage.
     */
    fun filterSubsumedSections(
        candidateSectionIds: List<String>,
        allSections: List<OutlineSectionItem>,
        precomputedDescendants: Map<String, List<OutlineSectionItem>>? = null
    ): List<String> {
        if (candidateSectionIds.size <= 1) return candidateSectionIds
        val levelDescendants = precomputedDescendants ?: computeDescendantsMap(allSections)
        val parentMap = allSections.associate { it.id to it.parentId }
        val descendantsIdsByParent = HashMap<String, MutableSet<String>>(allSections.size)
        for ((pid, items) in levelDescendants) {
            if (items.isNotEmpty()) {
                descendantsIdsByParent.getOrPut(pid) { HashSet() }.addAll(items.map { it.id })
            }
        }
        for (sec in allSections) {
            if (sec.id.isBlank()) continue
            var p = sec.parentId
            val seen = HashSet<String>(6)
            while (p != null && seen.add(p)) {
                descendantsIdsByParent.getOrPut(p) { HashSet() }.add(sec.id)
                p = parentMap[p]
            }
        }
        val ancestorsIdsByChild = HashMap<String, MutableSet<String>>(allSections.size)
        for ((pid, children) in descendantsIdsByParent) {
            for (cid in children) {
                ancestorsIdsByChild.getOrPut(cid) { HashSet() }.add(pid)
            }
        }

        val result = mutableListOf<String>()
        val resultSet = HashSet<String>(candidateSectionIds.size)
        for (sid in candidateSectionIds) {
            val ancestors = ancestorsIdsByChild[sid]
            if (ancestors != null && ancestors.any { it in resultSet }) continue
            val descendants = descendantsIdsByParent[sid]
            if (descendants != null && descendants.any { it in resultSet }) continue
            result.add(sid)
            resultSet.add(sid)
        }
        return result
    }

    suspend fun rankSearchCandidates(
        client: DecisionClient,
        question: String,
        patientProfileText: String,
        query: String,
        candidates: List<SearchResultTopicItem>,
        config: DecisionConfig = DecisionConfig(),
        matchedSections: List<MatchedSectionHint> = emptyList(),
        matchedTables: List<MatchedTableHint> = emptyList()
    ): SearchRerankResult {
        if (!config.enableRetrievalRerank || candidates.isEmpty()) {
            return SearchRerankResult(ok = true)
        }

        val topicHintMap = buildTopicMatchHintMap(matchedSections, matchedTables)
        val candidateLines = candidates.take(DecisionClient.MAX_QUESTIONS_PER_REQUEST - 2)
            .joinToString("\n") { cand ->
                val hint = topicHintMap[cand.id]?.let { " — $it" }.orEmpty()
                "- [${cand.id}] ${cand.title} (${cand.type})$hint"
            }
        val taskInstruction = "TASK: Score each candidate's relevance to answering QUESTION" +
            if (patientProfileText.isNotBlank()) " for PATIENT PROFILE." else "."
        val blocks = makeTextBlocks(
            listOfNotNull(
                "QUESTION:\n${question.trim()}",
                patientProfileText.takeIf { it.isNotBlank() }?.let { "PATIENT PROFILE:\n${it.trim()}" },
                "SEARCH QUERY:\n${query.trim()}",
                "SEARCH CANDIDATES:\n$candidateLines",
                taskInstruction
            )
        )

        val questions = LinkedHashMap<String, DecisionQuestion>(candidates.size + 2)
        questions["requires_drug_monograph"] = noulQuestion(
            instructions = "Does answering this clinical question accurately require consulting a dedicated drug dosing / Lexidrug monograph topic?",
            trueDescription = "Directly asks about a specific drug, or requires monograph-level details (renal/hepatic dose adjustment, pediatric weight dosing, formulation, boxed warnings, contraindications, or drug-drug interactions).",
            falseDescription = "Disease diagnosis, workup, or standard first-line management/regimens normally covered inside a clinical disease topic."
        )
        questions["requires_table_data"] = noulQuestion(
            instructions = "Does answering this question require checking structured clinical tables (e.g., risk scores, grading criteria, comparative regimens, diagnostic thresholds, or composition/reference lists)?",
            trueDescription = "Structured comparison tables, dosing tables, classification criteria, diagnostic scorecards, or specific reference value lists are important.",
            falseDescription = "Narrative section prose alone is sufficient without table lookup."
        )

        val keyToCandidate = ArrayList<Pair<String, SearchResultTopicItem>>(candidates.size)
        val maxCandidateQuestions = DecisionClient.MAX_QUESTIONS_PER_REQUEST - 2
        candidates.take(maxCandidateQuestions).forEachIndexed { idx, candidate ->
            val key = uniqueKey(
                existing = questions,
                raw = "topic_${idx}_${candidate.id}",
                prefix = "topic",
                index = idx
            )
            keyToCandidate.add(key to candidate)
            val hintSuffix = topicHintMap[candidate.id]?.let { " ($it)" }.orEmpty()
            questions[key] = scoreQuestion(
                instructions = "Relevance of topic '${candidate.title}' (id=${candidate.id}, type=${candidate.type})$hintSuffix to answering QUESTION.",
                criteria = RELEVANCE_RUBRIC
            )
        }

        val batch = client.decide(input = blocks, questions = questions)
        if (!batch.ok) {
            return SearchRerankResult(
                ok = false,
                error = batch.error,
                usage = batch.usage,
                latencyMs = batch.latencyMs
            )
        }

        val drugProb = batch.getNoul("requires_drug_monograph")?.noul ?: 0.0
        val tableProb = batch.getNoul("requires_table_data")?.noul ?: 0.0

        val ranked = keyToCandidate.mapNotNull { (key, candidate) ->
            val scoreAns = batch.getScore(key) ?: return@mapNotNull null
            RankedItem(
                id = candidate.id,
                title = candidate.title,
                score = scoreAns.score,
                confidence = scoreAns.confidence,
                kind = candidate.type,
                topLevel = scoreAns.topLevel.first
            )
        }.sortedWith(compareByDescending<RankedItem> { it.score }.thenByDescending { it.confidence })

        val topTopics = ranked
            .filter { it.score >= config.topicScoreThreshold }
            .take(config.topKTopics)

        return SearchRerankResult(
            rankedTopics = ranked,
            topTopics = topTopics,
            requiresDrugMonograph = drugProb >= config.searchDrugMonographThreshold,
            drugMonographProb = drugProb,
            requiresTableData = tableProb >= config.tableDataThreshold,
            tableDataProb = tableProb,
            ok = true,
            usage = batch.usage,
            latencyMs = batch.latencyMs
        )
    }

    private fun clipSnippetHint(snippet: String, maxChars: Int = 90): String {
        val cleaned = snippet.replace("\u0001", "").replace("\u0002", "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return ""
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars).trimEnd() + "…"
    }

    private fun buildTopicMatchHintMap(
        matchedSections: List<MatchedSectionHint>,
        matchedTables: List<MatchedTableHint>
    ): Map<String, String> {
        if (matchedSections.isEmpty() && matchedTables.isEmpty()) return emptyMap()
        val perTopic = HashMap<String, MutableList<String>>()
        for (tbl in matchedTables) {
            val pid = tbl.parentTopicId?.takeIf { it.isNotBlank() } ?: continue
            val snip = clipSnippetHint(tbl.snippet)
            val snipPart = if (snip.isNotEmpty()) " (\"$snip\")" else ""
            perTopic.getOrPut(pid) { mutableListOf() }
                .add("table [${tbl.graphicId}] ${tbl.title}$snipPart")
        }
        for (sec in matchedSections) {
            if (sec.topicId.isBlank() || sec.sectionId.isBlank()) continue
            val snip = clipSnippetHint(sec.snippet)
            val snipPart = if (snip.isNotEmpty()) " (\"$snip\")" else ""
            perTopic.getOrPut(sec.topicId) { mutableListOf() }
                .add("section [${sec.sectionId}] ${sec.heading}$snipPart")
        }
        return perTopic.mapValues { (_, items) -> items.distinct().take(3).joinToString("; ") }
    }

    suspend fun rankOverviewItems(
        client: DecisionClient,
        question: String,
        patientProfileText: String,
        overview: TopicOverviewResponse,
        config: DecisionConfig = DecisionConfig(),
        searchRequiresTableData: Boolean = false,
        summaryContent: String? = null,
        matchedSections: List<MatchedSectionHint> = emptyList(),
        matchedTables: List<MatchedTableHint> = emptyList()
    ): OverviewRerankResult {
        if (!config.enableRetrievalRerank) {
            return OverviewRerankResult(
                topicId = overview.topicId,
                topicTitle = overview.title,
                ok = true
            )
        }

        if (overview.topicType.equals("calc", ignoreCase = true)) {
            val calcTitle = overview.title.ifBlank { "Calculator Tool Content" }
            return OverviewRerankResult(
                topicId = overview.topicId,
                topicTitle = overview.title,
                rankedSections = listOf(
                    RankedItem(
                        id = "FULL",
                        title = calcTitle,
                        score = 3.0,
                        confidence = 1.0,
                        kind = "section"
                    )
                ),
                ok = true
            )
        }

        val sectionsToScore = overview.sections
            .filter { it.id.isNotBlank() && !isBoilerplateSection(it.title, it.level) }
            .take(DecisionConfig.MAX_OUTLINE_SECTIONS_TO_SCORE)
        val tableGraphicsToScore = overview.graphics
            .filter { it.id.isNotBlank() && it.isTable }
            .take(DecisionConfig.MAX_TABLE_GRAPHICS_TO_SCORE)
        val relatedToScore = overview.relatedTopics
            .filter { it.id.isNotBlank() }
            .take(DecisionConfig.MAX_RELATED_TOPICS_TO_SCORE)

        if (sectionsToScore.isEmpty() && tableGraphicsToScore.isEmpty()) {
            return OverviewRerankResult(
                topicId = overview.topicId,
                topicTitle = overview.title,
                ok = true
            )
        }

        val h1Headings = overview.sections.filter { it.level == 1 }.take(100)
        val h1Digest = if (h1Headings.isNotEmpty()) {
            "\n\nMajor Heading Outline:\n" + h1Headings.joinToString("\n") { "- ${it.title}" }
        } else ""
        val tableDigest = if (tableGraphicsToScore.isNotEmpty()) {
            "\n\nAvailable Tables:\n" + tableGraphicsToScore.joinToString("\n") { "- ${it.title}" }
        } else ""
        val cleanSummary = summaryContent?.trim()
            ?.let { raw ->
                if (raw.startsWith("=== Section:")) raw.substringAfter("\n").trim() else raw
            }
            ?.takeIf { it.isNotBlank() }
        val summaryDigest = if (cleanSummary != null) {
            "\n\nSummary and Recommendations:\n$cleanSummary"
        } else ""

        val normTopicId = normalizeTopicId(overview.topicId)
        val overviewGraphicIds = tableGraphicsToScore.mapTo(HashSet()) { it.id }
        val ftsMaps = buildSectionFtsMaps(overview.topicId, overview.sections, matchedSections)
        val ftsTableSnippets = HashMap<String, String>()
        val ftsMatchLines = ftsMaps.digestLines.toMutableList()
        var ftsTableLines = 0
        for (tbl in matchedTables) {
            if (tbl.graphicId.isBlank()) continue
            if (normalizeTopicId(tbl.parentTopicId) != normTopicId && tbl.graphicId !in overviewGraphicIds) continue
            if (ftsTableSnippets.containsKey(tbl.graphicId)) continue
            val snip = clipSnippetHint(tbl.snippet, maxChars = 110)
            ftsTableSnippets[tbl.graphicId] = snip
            if (ftsTableLines < 4) {
                val snipNote = if (snip.isNotEmpty()) ": \"$snip\"" else ""
                ftsMatchLines.add("- table [${tbl.graphicId}] ${tbl.title}$snipNote")
                ftsTableLines++
            }
        }
        val ftsDigest = if (ftsMatchLines.isNotEmpty()) {
            "\n\nFTS Query Matches Inside This Topic:\n" + ftsMatchLines.joinToString("\n")
        } else ""

        val overviewDigest = "OPEN TOPIC:\n[${overview.topicId}] ${overview.title} (type=${overview.topicType.ifBlank { "topic" }})$h1Digest$tableDigest$ftsDigest$summaryDigest"
        val taskInstruction = "TASK: Score each item's relevance to answering QUESTION" +
            if (patientProfileText.isNotBlank()) " for PATIENT PROFILE." else "."

        val blocks = makeTextBlocks(
            listOfNotNull(
                "QUESTION:\n${question.trim()}",
                patientProfileText.takeIf { it.isNotBlank() }?.let { "PATIENT PROFILE:\n${it.trim()}" },
                overviewDigest,
                taskInstruction
            )
        )

        val questions = LinkedHashMap<String, DecisionQuestion>()
        questions["is_topic_relevant"] = noulQuestion(
            instructions = "Is topic '${overview.title}' relevant to answering the clinical question?",
            trueDescription = "This topic contains clinical information pertinent to the inquiry.",
            falseDescription = "This topic is unrelated, off-target, or covers the wrong patient population."
        )

        val isDrugTopic = overview.topicType.equals("drug", ignoreCase = true)
        if (!isDrugTopic) {
            questions["needs_drug_monograph"] = noulQuestion(
                instructions = "While inspecting topic '${overview.title}', does the question also require a separate dedicated drug dosing monograph (renal dosing, interactions, formulation, or pediatric weight dosing)?",
                trueDescription = "A dedicated drug monograph is needed in addition to this disease/management topic.",
                falseDescription = "This topic (or its sections/tables) likely contains sufficient information without an external drug monograph."
            )
        }
        questions["needs_additional_source"] = noulQuestion(
            instructions = "Does answering QUESTION require an additional topic or table search beyond what is in '${overview.title}'?",
            trueDescription = "Yes — another topic or table search is needed to cover a separate clinical aspect, reference table, or cross-referenced topic not in this outline.",
            falseDescription = "No — this topic's sections and tables cover the full inquiry."
        )

        val breadcrumbs = buildSectionBreadcrumbs(overview.sections)
        val secKeyToItem = ArrayList<Pair<String, OutlineSectionItem>>(sectionsToScore.size)
        sectionsToScore.forEachIndexed { idx, sec ->
            val key = uniqueKey(questions, "sec_${idx}_${sec.id}", "sec", idx)
            secKeyToItem.add(key to sec)
            val hierarchicalLabel = breadcrumbs[sec.id] ?: sec.title
            val ftsHint = formatSectionFtsHint(sec.id, ftsMaps)
            questions[key] = scoreQuestion(
                instructions = "Relevance of section '$hierarchicalLabel'$ftsHint to answering QUESTION.",
                criteria = RELEVANCE_RUBRIC
            )
        }

        val gfxKeyToItem = ArrayList<Pair<String, OutlineGraphicItem>>(tableGraphicsToScore.size)
        tableGraphicsToScore.forEachIndexed { idx, gfx ->
            val key = uniqueKey(questions, "gfx_${idx}_${gfx.id}", "gfx", idx)
            gfxKeyToItem.add(key to gfx)
            val ftsHint = ftsTableSnippets[gfx.id]?.let { snip ->
                if (snip.isNotEmpty()) " [FTS match: \"$snip\"]" else " [FTS match]"
            }.orEmpty()
            questions[key] = scoreQuestion(
                instructions = "Relevance of table '${gfx.title}'$ftsHint to answering QUESTION.",
                criteria = RELEVANCE_RUBRIC
            )
        }

        val relKeyToItem = ArrayList<Pair<String, RelatedTopicItem>>(relatedToScore.size)
        relatedToScore.forEachIndexed { idx, rel ->
            val key = uniqueKey(questions, "rel_${idx}_${rel.id}", "rel", idx)
            relKeyToItem.add(key to rel)
            questions[key] = scoreQuestion(
                instructions = "Relevance of linked topic '${rel.title}' to answering QUESTION.",
                criteria = RELATED_TOPIC_RUBRIC
            )
        }

        val batch = client.decide(input = blocks, questions = questions)
        if (!batch.ok) {
            return OverviewRerankResult(
                topicId = overview.topicId,
                topicTitle = overview.title,
                ok = false,
                error = batch.error,
                usage = batch.usage,
                latencyMs = batch.latencyMs
            )
        }

        val isTopicRelevant = batch.getNoul("is_topic_relevant")?.noul ?: 1.0

        val drugProb = if (!isDrugTopic) {
            batch.getNoul("needs_drug_monograph")?.noul ?: 0.0
        } else {
            0.0
        }
        val additionalSourceProb = batch.getNoul("needs_additional_source")?.noul ?: 0.0

        val rankedSections = extractRankedItems(secKeyToItem, batch, kind = "section") { it.id to it.title }
        val rankedGraphics = extractRankedItems(gfxKeyToItem, batch, kind = "table") { it.id to it.title }
        val rankedRelated = extractRankedItems(relKeyToItem, batch, kind = "related_topic") { it.id to it.title }

        // Leaf-first parent penalty:
        // - Always penalize root (level 1) ancestors when any descendant passes threshold.
        // - Penalize level 2+ parents whenever any descendant passes threshold so only the exact qualifying
        //   leaf subsections are fetched (ancestor lead-in context is injected automatically by getTopicSectionsText),
        //   unless >= 75% of direct children pass sectionScoreThreshold.
        val sectionLevelMap = overview.sections.associate { it.id to it.level }
        val descendantsMap = computeDescendantsMap(overview.sections)
        val directChildrenMap = overview.sections
            .filter { it.id.isNotBlank() && !it.parentId.isNullOrBlank() }
            .groupBy { it.parentId!! }
        val scoreById = rankedSections.associate { it.id to it.score }

        val penalizedParents = HashSet<String>()
        val retainedParents = HashSet<String>()

        for (sec in rankedSections) {
            if (sec.score < config.sectionScoreThreshold) continue
            val descendants = descendantsMap[sec.id].orEmpty()
            if (descendants.isEmpty()) continue
            val descScores = descendants.mapNotNull { d -> scoreById[d.id]?.let { d to it } }
            val qualifyingDesc = descScores.filter { it.second >= config.sectionScoreThreshold }
            if (qualifyingDesc.isEmpty()) continue

            val level = sectionLevelMap[sec.id] ?: 1
            if (level == 1) {
                penalizedParents.add(sec.id)
                continue
            }

            val directChildren = directChildrenMap[sec.id].orEmpty().ifEmpty { descendants }
            val directPassingCount = directChildren.count { (scoreById[it.id] ?: 0.0) >= config.sectionScoreThreshold }
            val mostlyAllChildrenPass = directChildren.isNotEmpty() &&
                directPassingCount * 4 >= directChildren.size * 3
            if (mostlyAllChildrenPass) {
                retainedParents.add(sec.id)
            } else {
                penalizedParents.add(sec.id)
            }
        }

        // Guard-railed all-leaf parent roll-up: when any multi-child parent (level >= 1) has
        // descendants that are ALL direct leaf children (level = parent.level + 1, count >= 2) and
        // >= 75% pass sectionScoreThreshold, emit the parent once at the highest child's position
        // so sibling leaves don't exhaust topKSections/overflow (e.g., L3 "Other micronutrients" -> 5 L4 leaves).
        val rollupChildToParent = HashMap<String, String>()
        val rollupParentIds = HashSet<String>()
        val rollupBestChildScore = HashMap<String, Double>()
        val rankedSectionIdSet = rankedSections.mapTo(HashSet()) { it.id }
        for (sec in overview.sections) {
            if (sec.level < 1 || sec.id.isBlank() || sec.id !in rankedSectionIdSet) continue
            if (isSummaryAndRecommendationsTitle(sec.title)) continue
            val descendants = descendantsMap[sec.id].orEmpty()
            if (descendants.isEmpty()) continue
            val directChildren = directChildrenMap[sec.id].orEmpty()
            if (directChildren.size < 2 || descendants.size != directChildren.size) continue
            val allDirectLeaves = descendants.all { desc ->
                desc.id.isNotBlank() &&
                    desc.level == sec.level + 1 &&
                    desc.parentId == sec.id &&
                    descendantsMap[desc.id].orEmpty().isEmpty()
            }
            if (!allDirectLeaves) continue
            val directIds = directChildren.map { it.id }.filter { it.isNotBlank() }
            if (directIds.size < 2 || directIds.size != directChildren.size) continue
            val directPassingCount = directIds.count { (scoreById[it] ?: 0.0) >= config.sectionScoreThreshold }
            if (directPassingCount * 4 >= directIds.size * 3) {
                rollupParentIds.add(sec.id)
                rollupBestChildScore[sec.id] = directIds.maxOf { scoreById[it] ?: 0.0 }
                directIds.forEach { childId -> rollupChildToParent[childId] = sec.id }
            }
        }

        fun applyLeafGroupRollup(sortedPassingIds: List<String>): List<String> {
            if (rollupChildToParent.isEmpty() && rollupParentIds.isEmpty()) return sortedPassingIds
            val result = mutableListOf<String>()
            val emittedParents = HashSet<String>()
            for (sid in sortedPassingIds) {
                val targetParent = rollupChildToParent[sid]
                if (targetParent != null) {
                    if (emittedParents.add(targetParent)) result.add(targetParent)
                    continue
                }
                if (sid in rollupParentIds) {
                    if (emittedParents.add(sid)) result.add(sid)
                    continue
                }
                result.add(sid)
            }
            return result
        }

        val rawSectionsPassing = rankedSections
            .filter { it.score >= config.sectionScoreThreshold }
            .sortedWith(
                compareByDescending<RankedItem> { item ->
                    val level = sectionLevelMap[item.id] ?: 1
                    val specificityBonus = when {
                        item.id in retainedParents -> 0.26
                        level <= 1 -> 0.0
                        level == 2 -> 0.20
                        level == 3 -> 0.22
                        else -> 0.24
                    }
                    val ancestorPenalty = if (item.id in penalizedParents) -1.25 else 0.0
                    item.score + specificityBonus + ancestorPenalty
                }.thenByDescending { it.confidence }
            )
            .map { it.id }
        val sectionsPassing = applyLeafGroupRollup(rawSectionsPassing)

        val summaryRecItem = if (!isDrugTopic && isTopicRelevant >= 0.50) {
            rankedSections.firstOrNull { isSummaryAndRecommendationsTitle(it.title) }
        } else {
            null
        }
        val sectionsPassingWithoutSr = if (summaryRecItem != null) {
            applyLeafGroupRollup(rawSectionsPassing.filter { it != summaryRecItem.id })
        } else {
            sectionsPassing
        }
        val deduplicatedPassingWithoutSr = filterSubsumedSections(sectionsPassingWithoutSr, overview.sections, descendantsMap)
        val deduplicatedPassing = deduplicatedPassingWithoutSr
            .take(config.topKSections)
            .ifEmpty {
                filterSubsumedSections(sectionsPassing, overview.sections, descendantsMap).take(config.topKSections)
            }

        val baseRecommendedSectionIds = if (deduplicatedPassing.isNotEmpty()) {
            deduplicatedPassing
        } else if (isTopicRelevant >= 0.35 && rankedSections.firstOrNull()?.let { it.score >= 1.0 && it.confidence >= 0.50 } == true) {
            val fallbackCandidates = rankedSections.take(minOf(3, rankedSections.size)).map { it.id }
            filterSubsumedSections(fallbackCandidates, overview.sections, descendantsMap)
        } else {
            emptyList()
        }

        val recommendedSectionIds = if (
            summaryRecItem != null &&
            baseRecommendedSectionIds.isNotEmpty() &&
            summaryRecItem.id !in baseRecommendedSectionIds &&
            (summaryRecItem.score >= 0.8 || rankedSections.any { it.score >= 1.0 })
        ) {
            filterSubsumedSections(baseRecommendedSectionIds + summaryRecItem.id, overview.sections, descendantsMap)
        } else {
            baseRecommendedSectionIds
        }

        val effectiveTableThreshold = if (searchRequiresTableData) {
            maxOf(1.0, config.tableScoreThreshold - 0.3)
        } else {
            config.tableScoreThreshold
        }

        val recommendedGraphicIds = rankedGraphics
            .filter { it.score >= effectiveTableThreshold }
            .take(config.topKTables)
            .map { it.id }

        val recommendedRelated = rankedRelated
            .filter { it.score >= config.topicScoreThreshold }
            .take(config.topKTopics)

        val rankedSectionById = rankedSections.associateBy { it.id }
        val overflowSectionIds = deduplicatedPassingWithoutSr
            .drop(config.topKSections)
            .mapNotNull { sid ->
                rankedSectionById[sid]?.let { item ->
                    val boostedScore = rollupBestChildScore[sid]
                    if (boostedScore != null && boostedScore > item.score) item.copy(score = boostedScore) else item
                }
            }
            .filter { !isSummaryAndRecommendationsTitle(it.title) }
            .take(DecisionConfig.DEFAULT_MAX_OVERFLOW_SECTIONS)

        return OverviewRerankResult(
            topicId = overview.topicId,
            topicTitle = overview.title,
            rankedSections = rankedSections,
            rankedGraphics = rankedGraphics,
            rankedRelatedTopics = rankedRelated,
            recommendedSectionIds = recommendedSectionIds,
            recommendedGraphicIds = recommendedGraphicIds,
            recommendedRelatedTopics = recommendedRelated,
            overflowSectionIds = overflowSectionIds,
            needsDrugMonograph = !isDrugTopic && drugProb >= config.overviewDrugMonographThreshold,
            drugMonographProb = drugProb,
            needsAdditionalSource = additionalSourceProb >= DecisionConfig.DEFAULT_ADDITIONAL_SOURCE_THRESHOLD,
            additionalSourceProb = additionalSourceProb,
            ok = true,
            usage = batch.usage,
            latencyMs = batch.latencyMs
        )
    }

    /**
     * Attaches `decisionRerank` hints to a serialized `searchTopics` JSON payload.
     */
    fun injectSearchRerankIntoJson(
        toolJson: String,
        rerank: SearchRerankResult,
        json: Json = AiJsonUtils.json,
        autoChainedTopicId: String? = null,
        autoChainedTopicIds: List<String> = emptyList(),
        autoPrefetchedTopicIds: List<String> = emptyList(),
        autoPrefetched: Boolean = false,
        needsDrugMonograph: Boolean = false,
        needsRelatedTopic: Boolean = false,
        needsAdditionalSource: Boolean = false,
        needsTableData: Boolean = false,
        promisingRelatedSummary: String? = null,
        prefetchedPreview: String? = null,
        overflowByTopic: Map<String, List<RankedItem>> = emptyMap()
    ): String {
        if (!rerank.ok || (rerank.topTopics.isEmpty() && rerank.rankedTopics.isEmpty())) {
            return toolJson
        }
        val obj = parseSuccessObject(toolJson, json) ?: return toolJson

        val topSummary = rerank.topTopics.joinToString(", ") {
            "${it.id} ('${it.title}', score=${formatScore(it.score)})"
        }
        val hintParts = mutableListOf<String>()
        if (topSummary.isNotEmpty()) {
            hintParts.add("Decisions API top topics: $topSummary.")
        } else if (rerank.rankedTopics.isNotEmpty()) {
            hintParts.add("No search candidates passed relevance threshold; refine searchTopics or check relatedTopics.")
        }

        val chainedIds = when {
            autoChainedTopicIds.isNotEmpty() -> autoChainedTopicIds
            autoChainedTopicId != null -> listOf(autoChainedTopicId)
            else -> emptyList()
        }
        val isChained = chainedIds.isNotEmpty()

        val prefetchedIds = when {
            autoPrefetchedTopicIds.isNotEmpty() -> autoPrefetchedTopicIds
            autoPrefetched -> chainedIds
            else -> emptyList()
        }
        val unprefetchedIds = chainedIds.filter { it !in prefetchedIds }

        if (isChained) {
            val idsStr = chainedIds.joinToString(", ")
            val previewNote = previewHintNote(prefetchedPreview, needsDrugMonograph)
            when {
                autoPrefetched -> {
                    hintParts.add("Auto-chained overview and prefetched top evidence for topic(s) $idsStr; evidence is already in context.$previewNote")
                }
                prefetchedIds.isNotEmpty() -> {
                    val prefStr = prefetchedIds.joinToString(", ")
                    val remStr = unprefetchedIds.joinToString(", ")
                    hintParts.add("Auto-prefetched top evidence for topic(s) $prefStr; call getTopicOverview for remaining topic(s) $remStr.$previewNote")
                }
                else -> {
                    hintParts.add("Auto-chained overview for topic(s) $idsStr; call getTopicOverview to inspect outline sections.")
                }
            }
        }
        val effectiveDrugNeeded = if (isChained) {
            needsDrugMonograph
        } else {
            rerank.requiresDrugMonograph
        }
        if (effectiveDrugNeeded) {
            hintParts.add("Dedicated drug dosing monograph likely needed.")
        }
        if (needsRelatedTopic) {
            val note = if (!promisingRelatedSummary.isNullOrBlank()) ": $promisingRelatedSummary" else ""
            hintParts.add("Dedicated specialty related topic likely needed$note.")
        }
        if (needsAdditionalSource) {
            hintParts.add("Current topic does not fully cover all parts of the question; run another searchTopics or getGraphicContent call for missing details.")
        }
        if (needsTableData) {
            hintParts.add("Structured table data still needed (not yet retrieved—search for the relevant table or call getGraphicContent).")
        } else if (rerank.requiresTableData) {
            hintParts.add("Structured table data likely needed.")
        }
        val nonEmptyOverflow = overflowByTopic.filterValues { it.isNotEmpty() }
        if (nonEmptyOverflow.isNotEmpty()) {
            val overflowSummary = nonEmptyOverflow.entries.joinToString("; ") { (tid, items) ->
                "$tid: ${items.joinToString(", ") { it.id }}"
            }
            hintParts.add("Additional relevant sections (overflowSectionIds): $overflowSummary.")
        }

        val finalRequiresDrug = if (isChained && autoPrefetched && !needsDrugMonograph) {
            false
        } else {
            rerank.requiresDrugMonograph || needsDrugMonograph
        }

        val rerankObj = buildJsonObject {
            put(
                "topTopics",
                buildJsonArray {
                    rerank.topTopics.forEach { item ->
                        add(
                            buildJsonObject {
                                put("id", item.id)
                                put("title", item.title)
                                put("score", formatScore(item.score).toDouble())
                            }
                        )
                    }
                }
            )
            put("requiresDrugMonograph", finalRequiresDrug)
            put("requiresTableData", rerank.requiresTableData)
            if (isChained) {
                put("autoChainedTopicId", chainedIds.first())
                if (chainedIds.size > 1) {
                    put("autoChainedTopicIds", buildJsonArray { chainedIds.forEach { add(JsonPrimitive(it)) } })
                }
                put("autoPrefetched", autoPrefetched)
                if (prefetchedIds.isNotEmpty() && !autoPrefetched) {
                    put("autoPrefetchedTopicIds", buildJsonArray { prefetchedIds.forEach { add(JsonPrimitive(it)) } })
                }
                put("needsDrugMonograph", needsDrugMonograph)
                put("needsRelatedTopic", needsRelatedTopic)
                put("needsAdditionalSource", needsAdditionalSource)
                put("needsTableData", needsTableData)
                if (nonEmptyOverflow.isNotEmpty()) {
                    put(
                        "overflowSectionIds",
                        buildJsonArray {
                            nonEmptyOverflow.forEach { (tid, items) ->
                                items.forEach { item ->
                                    add(
                                        buildJsonObject {
                                            put("topicId", tid)
                                            put("id", item.id)
                                            put("title", item.title)
                                            put("score", formatScore(item.score).toDouble())
                                        }
                                    )
                                }
                            }
                        }
                    )
                }
                if (!prefetchedPreview.isNullOrBlank()) {
                    put("prefetchedPreview", prefetchedPreview)
                }
            }
            put("hint", hintParts.joinToString(" "))
        }

        return encodeWithRerank(obj, rerankObj, json)
    }

    /**
     * Attaches `decisionRerank` recommendations (and optional prefetched markdown) to a
     * serialized `getTopicOverview` JSON payload.
     */
    fun injectOverviewRerankIntoJson(
        toolJson: String,
        rerank: OverviewRerankResult,
        autoPrefetched: Boolean = false,
        prefetchedSectionsMarkdown: String? = null,
        prefetchedTablesMarkdown: String? = null,
        prefetchedSectionsChars: Int = prefetchedSectionsMarkdown?.length ?: 0,
        prefetchedTablesChars: Int = prefetchedTablesMarkdown?.length ?: 0,
        pruneLowScoringSections: Boolean = true,
        prefetchedPreview: String? = null,
        needsRelatedTopic: Boolean = false,
        json: Json = AiJsonUtils.json
    ): String {
        if (!rerank.ok) return toolJson
        val obj = parseSuccessObject(toolJson, json) ?: return toolJson

        val hasAnyRecommendation = rerank.recommendedSectionIds.isNotEmpty() ||
            rerank.recommendedGraphicIds.isNotEmpty() ||
            (needsRelatedTopic && rerank.recommendedRelatedTopics.isNotEmpty()) ||
            rerank.needsDrugMonograph ||
            rerank.overflowSectionIds.isNotEmpty()
        if (!hasAnyRecommendation && !autoPrefetched) {
            return toolJson
        }

        val effectiveSecChars = if (prefetchedSectionsChars > 0) prefetchedSectionsChars else (prefetchedSectionsMarkdown?.length ?: 0)
        val effectiveGfxChars = if (prefetchedTablesChars > 0) prefetchedTablesChars else (prefetchedTablesMarkdown?.length ?: 0)

        val hintParts = mutableListOf<String>()
        if (rerank.recommendedSectionIds.isNotEmpty()) {
            val secPrefix = if (autoPrefetched) {
                "Auto-prefetched top sections"
            } else {
                "Recommended sectionIds for getTopicSectionsText"
            }
            hintParts.add("$secPrefix: ${rerank.recommendedSectionIds.joinToString(", ")}.")
        } else if (rerank.rankedSections.isNotEmpty() && rerank.rankedSections.all { it.score < 1.0 }) {
            hintParts.add("All sections in this topic scored low relevance (<1.0); check relatedTopics or refine searchTopics.")
        }
        if (rerank.overflowSectionIds.isNotEmpty()) {
            hintParts.add(
                "Additional relevant sections (overflowSectionIds): ${rerank.overflowSectionIds.joinToString(", ") { it.id }}."
            )
        }
        if (rerank.recommendedGraphicIds.isNotEmpty()) {
            val gfxPrefix = if (autoPrefetched) {
                "Auto-prefetched tables"
            } else {
                "Recommended graphicIds for getGraphicContent"
            }
            hintParts.add("$gfxPrefix: ${rerank.recommendedGraphicIds.joinToString(", ")}.")
        }
        if (needsRelatedTopic && rerank.recommendedRelatedTopics.isNotEmpty()) {
            val relSummary = rerank.recommendedRelatedTopics.joinToString(", ") {
                "${it.id} (${it.title})"
            }
            hintParts.add("Promising related topics: $relSummary.")
        }
        if (rerank.needsDrugMonograph) {
            hintParts.add("Consider checking a dedicated Lexidrug monograph if exact dosing is required.")
        }
        if (rerank.needsAdditionalSource) {
            hintParts.add("Current topic leaves part of the question uncovered; run another searchTopics or getGraphicContent call for missing details.")
        }
        if (needsRelatedTopic) {
            hintParts.add("Dedicated specialty related topic likely needed.")
        }
        if (autoPrefetched) {
            val charInfo = if (effectiveSecChars > 0 || effectiveGfxChars > 0) {
                " ($effectiveSecChars chars text, $effectiveGfxChars chars tables)"
            } else ""
            val previewNote = previewHintNote(prefetchedPreview, rerank.needsDrugMonograph)
            hintParts.add("Auto-prefetched evidence$charInfo is already added to retrieved evidence; only fetch additional sections if a gap remains.$previewNote")
        }

        val exposedRelated = if (needsRelatedTopic) rerank.recommendedRelatedTopics else emptyList()
        val rerankObj = buildJsonObject {
            put(
                "recommendedSectionIds",
                buildJsonArray { rerank.recommendedSectionIds.forEach { add(JsonPrimitive(it)) } }
            )
            put(
                "recommendedGraphicIds",
                buildJsonArray { rerank.recommendedGraphicIds.forEach { add(JsonPrimitive(it)) } }
            )
            put(
                "recommendedRelatedTopics",
                buildJsonArray {
                    exposedRelated.forEach { item ->
                        add(
                            buildJsonObject {
                                put("id", item.id)
                                put("title", item.title)
                                put("score", formatScore(item.score).toDouble())
                            }
                        )
                    }
                }
            )
            put(
                "overflowSectionIds",
                buildJsonArray {
                    rerank.overflowSectionIds.forEach { item ->
                        add(
                            buildJsonObject {
                                put("id", item.id)
                                put("title", item.title)
                                put("score", formatScore(item.score).toDouble())
                            }
                        )
                    }
                }
            )
            put("needsDrugMonograph", rerank.needsDrugMonograph)
            put("needsRelatedTopic", needsRelatedTopic)
            put("needsAdditionalSource", rerank.needsAdditionalSource)
            if (autoPrefetched) {
                put("autoPrefetched", true)
                prefetchedSectionsMarkdown?.let { put("prefetchedSectionsMarkdown", it) }
                prefetchedTablesMarkdown?.let { put("prefetchedTablesMarkdown", it) }
                put("prefetchedSectionsChars", effectiveSecChars)
                put("prefetchedTablesChars", effectiveGfxChars)
                if (!prefetchedPreview.isNullOrBlank()) {
                    put("prefetchedPreview", prefetchedPreview)
                }
            }
            put("hint", hintParts.joinToString(" "))
        }

        val baseObj = if (pruneLowScoringSections && rerank.rankedSections.isNotEmpty() && obj.containsKey("sections")) {
            val sectionsArr = obj["sections"] as? kotlinx.serialization.json.JsonArray
            if (sectionsArr != null && sectionsArr.size > 15) {
                val keptSectionIds = rerank.recommendedSectionIds.toSet() +
                    rerank.overflowSectionIds.map { it.id }.toSet() +
                    rerank.rankedSections.filter { it.score >= 1.0 }.map { it.id }.toSet()
                if (keptSectionIds.isNotEmpty()) {
                    val prunedArr = buildJsonArray {
                        sectionsArr.forEach { secEl ->
                            val sid = (secEl as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                            if (sid == null || sid in keptSectionIds) {
                                add(secEl)
                            }
                        }
                    }
                    buildJsonObject {
                        obj.forEach { (k, v) ->
                            if (k == "sections") put(k, prunedArr) else put(k, v)
                        }
                    }
                } else {
                    obj
                }
            } else {
                obj
            }
        } else {
            obj
        }

        return encodeWithRerank(baseObj, rerankObj, json)
    }

    /**
     * Enriches `getTopicOverview` JSON for `DecisionMode.OFF` so the Stage-1 LLM receives
     * boilerplate-free outlines, full breadcrumbs, descendant counts, and topic-scoped FTS5 hints.
     */
    fun enrichOverviewForOffMode(
        toolJson: String,
        overview: TopicOverviewResponse,
        matchedSections: List<MatchedSectionHint> = emptyList(),
        json: Json = AiJsonUtils.json
    ): String {
        if (overview.topicType.equals("calc", ignoreCase = true) || overview.sections.isEmpty()) {
            return toolJson
        }
        val obj = parseSuccessObject(toolJson, json) ?: return toolJson
        val sectionsArr = obj["sections"] as? kotlinx.serialization.json.JsonArray ?: return toolJson

        val descendantCounts = computeDescendantCounts(overview.sections)
        val ftsMaps = buildSectionFtsMaps(overview.topicId, overview.sections, matchedSections)
        val levelById = overview.sections.associate { it.id to it.level }
        val titleById = overview.sections.associate { it.id to it.title }

        val enrichedSections = buildJsonArray {
            sectionsArr.forEach { el ->
                val secObj = el as? JsonObject ?: return@forEach
                val sid = secObj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val title = secObj["title"]?.jsonPrimitive?.contentOrNull ?: titleById[sid].orEmpty()
                val level = levelById[sid] ?: 1
                if (sid.isNotBlank() && isBoilerplateSection(title, level)) return@forEach

                val descCount = descendantCounts[sid] ?: 0
                val directSnip = ftsMaps.directSnippets[sid]
                val childNote = ftsMaps.descendantNotes[sid]

                add(
                    buildJsonObject {
                        secObj.forEach { (k, v) -> put(k, v) }
                        if (descCount > 0) {
                            put("descendantCount", descCount)
                        }
                        if (directSnip != null) {
                            put("ftsMatch", directSnip.ifEmpty { "matched" })
                        } else if (childNote != null) {
                            val noteText = if (childNote.second.isNotEmpty()) {
                                "in '${childNote.first}': ${childNote.second}"
                            } else {
                                "in '${childNote.first}'"
                            }
                            put("ftsMatch", noteText)
                        }
                    }
                )
            }
        }

        val updated = buildJsonObject {
            obj.forEach { (k, v) ->
                if (k == "sections") {
                    put("sections", enrichedSections)
                } else {
                    put(k, v)
                }
            }
        }
        return json.encodeToString(JsonObject.serializer(), updated)
    }

    private fun <T> extractRankedItems(
        keyToItem: List<Pair<String, T>>,
        batch: DecisionBatchResult,
        kind: String,
        identity: (T) -> Pair<String, String>
    ): List<RankedItem> =
        keyToItem.mapNotNull { (key, item) ->
            val scoreAns = batch.getScore(key) ?: return@mapNotNull null
            val (id, title) = identity(item)
            RankedItem(
                id = id,
                title = title,
                score = scoreAns.score,
                confidence = scoreAns.confidence,
                kind = kind,
                topLevel = scoreAns.topLevel.first
            )
        }.sortedWith(compareByDescending<RankedItem> { it.score }.thenByDescending { it.confidence })

    private fun uniqueKey(
        existing: Map<String, DecisionQuestion>,
        raw: String,
        prefix: String,
        index: Int
    ): String {
        val base = sanitizeQuestionKey(raw, prefix = prefix, index = index)
        if (base !in existing) return base
        val suffix = "_$index"
        val candidate = base.take(DecisionClient.MAX_QUESTION_KEY_LEN - suffix.length) + suffix
        if (candidate !in existing) return candidate
        var counter = 0
        while (true) {
            val s = "_$counter"
            val alt = base.take(DecisionClient.MAX_QUESTION_KEY_LEN - s.length) + s
            if (alt !in existing) return alt
            counter++
        }
    }

    private fun parseSuccessObject(toolJson: String, json: Json): JsonObject? {
        return try {
            val obj = json.parseToJsonElement(toolJson) as? JsonObject ?: return null
            val error = obj["error"]?.jsonPrimitive?.contentOrNull
            if (!error.isNullOrBlank()) null else obj
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeWithRerank(
        original: JsonObject,
        rerankObj: JsonObject,
        json: Json
    ): String {
        val updated = buildJsonObject {
            original.forEach { (k, v) ->
                if (k != "decisionRerank") put(k, v)
            }
            put("decisionRerank", rerankObj)
        }
        return json.encodeToString(JsonObject.serializer(), updated)
    }

    private fun previewHintNote(prefetchedPreview: String?, needsDrugMonograph: Boolean): String =
        if (!prefetchedPreview.isNullOrBlank()) {
            if (needsDrugMonograph) {
                " Regimen excerpt included in 'prefetchedPreview' to identify drug monographs."
            } else {
                " Prefetched evidence digest included in 'prefetchedPreview'."
            }
        } else {
            ""
        }

    /**
     * Builds a compact digest of auto-prefetched sections and tables for Stage 1 visibility
     * so the retrieval LLM can verify coverage without duplicating full markdown.
     */
    fun buildPrefetchedDigest(
        sectionsMarkdown: String?,
        tablesMarkdown: String?,
        maxChars: Int = 2000
    ): String? {
        val entries = mutableListOf<String>()
        val secRaw = sectionsMarkdown?.trim().orEmpty()
        if (secRaw.isNotEmpty()) {
            val blocks = secRaw.split(SECTION_SPLIT_REGEX).filter { it.isNotBlank() }
            for (block in blocks) {
                val lines = block.trim().lines()
                val header = lines.firstOrNull().orEmpty().trim()
                val body = lines.drop(1).joinToString(" ").replace(COLLAPSE_WS_REGEX, " ").trim()
                val snippet = if (body.length > 180) body.take(180).trimEnd() + "…" else body
                val line = if (header.startsWith("===") && snippet.isNotEmpty()) {
                    "$header $snippet"
                } else {
                    val flat = block.replace(COLLAPSE_WS_REGEX, " ").trim()
                    if (flat.length > 200) flat.take(200).trimEnd() + "…" else flat
                }
                if (line.isNotEmpty()) entries.add(line)
            }
        }
        val tblRaw = tablesMarkdown?.trim().orEmpty()
        if (tblRaw.isNotEmpty()) {
            val blocks = tblRaw.split(TABLE_SPLIT_REGEX).filter { it.isNotBlank() }
            for (block in blocks) {
                val lines = block.trim().lines().filter { it.isNotBlank() }.take(3)
                val summary = lines.joinToString(" | ").replace(COLLAPSE_WS_REGEX, " ").trim()
                val clipped = if (summary.length > 200) summary.take(200).trimEnd() + "…" else summary
                if (clipped.isNotEmpty()) entries.add(clipped)
            }
        }
        if (entries.isEmpty()) return null
        val joined = entries.joinToString("\n")
        return if (joined.length > maxChars) joined.take(maxChars).trimEnd() + "…" else joined
    }

    private fun formatScore(score: Double): String {
        val rounded = kotlin.math.round(score * 100.0) / 100.0
        return rounded.toString()
    }
}
