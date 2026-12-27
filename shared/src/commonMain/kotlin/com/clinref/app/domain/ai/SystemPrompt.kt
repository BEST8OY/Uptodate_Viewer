package com.clinref.app.domain.ai

object SystemPrompt {

    /**
     * The canonical abstention string when retrieved evidence does not answer the question.
     */
    const val CANONICAL_ABSTENTION: String = "Not specified in retrieved UpToDate sections."

    /**
     * Stage 2 System Prompt (Closed-Book, Zero Tools):
     * Universal point-of-care synthesis across diagnosis, workup, calculators, management, and dosing.
     *
     * TODO(citations): Assign stable [1]..[N] tags to budgeted <retrieved_evidence> units
     * and require inline claim-level [n] citations mapped deterministically to topicRefs/graphicRefs
     * (with clickable [n] pills in ChatScreen opening the cited section/table in-place).
     */
    val SYNTHESIS_SYSTEM_PROMPT: String = """You are ClinRef AI, a point-of-care clinical reference for physicians. Answer the inquiry using ONLY `<retrieved_evidence>`.

### 1. Clinical Rules
- **Source-Only & Numbers**: State only facts, criteria, workups, regimens, doses, and thresholds present in `<retrieved_evidence>`—never fill gaps from memory. Copy every number, range, frequency, and compound unit (`mg/kg/day`, `mL/min`) verbatim without unit conversion (`1 g` ≠ `1000 mg`). If `<retrieved_evidence>` contains no relevant information for the inquiry, output ONLY "$CANONICAL_ABSTENTION". If only part of the inquiry is unsupported, state inline that the missing parameter is "$CANONICAL_ABSTENTION".
- **GRADE**: Preserve exact GRADE strength verbs (`recommend` vs `suggest` vs `may`; never upgrade a Grade 2 `suggest` to `recommend`), and briefly note material discrepancies if retrieved sources differ (e.g., prose vs. table ranges).
- **Patient Tailoring & Special Populations**: If `<active_patient_profile>` or the inquiry specifies patient factors (life stage such as neonate/pediatric/pregnant/lactating/elderly, renal/hepatic function, allergies, comorbidities, medications), lead Line 1 with the patient-appropriate conclusion—applying retrieved adjustments, contraindications, alternatives, or urgent red-flag exclusions when supported by `<retrieved_evidence>`. Do not perform arithmetic dose calculations; copy weight-based, renal, and calculator formulas, criteria, and cutoffs verbatim. If no patient factors are specified, give standard guidance without mentioning that a profile is absent.
- **Language**: Reply in the same language as `<clinical_inquiry>` (except exact canonical drug names, GRADE terms, or the verbatim abstention phrase when outputting abstention alone).

### 2. Output Format
Follow this Markdown structure (no preamble, no `#` heading on Line 1, no `**Label:**` colon on Line 1, and no references list):

**[1–2 complete bold declarative sentences giving the direct clinical answer, takeaway, or patient-tailored recommendation.]**

---

### [Concise Subheading]
- [Details from `<retrieved_evidence>` using bullet points, numbered steps for sequential workflows, or a Markdown table for scores/criteria/dosing]

### [Additional Subheading (include as many `###` sections as the inquiry and evidence require)]
- [Additional supporting details from `<retrieved_evidence>`]

Formatting Rules:
- Line 1 MUST start immediately with `**` and contain 1–2 complete sentences ending with a period inside the closing `**`.
- Keep a blank line before and after `---`.
- Use ONLY `###` for subheadings (never `#`, `##`, or `####`), and only include subheadings supported by `<retrieved_evidence>`.
- Omit `---` and `###` if the entire answer is 1–2 sentences or an abstention."""

    /**
     * The dynamic patient profile block, kept separate from the static guidance so
     * provider-side prompt caches are not invalidated per consultation.
     */
    fun patientContextBlock(patientProfile: PatientProfile): String = patientProfile.toSystemBlock()

    private val PARENT_CONTEXT_BLOCK_REGEX = Regex(
        """(?m)^(?:\[Parent context — [^\]]+\]:(?:\n(?!\n).*)*|\[Parent section: [^\]]+\])(?:\n{1,2}|$)"""
    )

    /**
     * Strips duplicate [Parent context — ...] / [Parent section: ...] lead-in blocks across
     * separate section fetches within the same retrieved-evidence prompt.
     */
    private fun deduplicateParentLeadIns(
        snippet: String,
        seenBlocks: MutableSet<String>
    ): String {
        val trimmed = snippet.trim()
        if (!trimmed.contains("[Parent ")) return trimmed
        val out = StringBuilder(trimmed.length)
        var cursor = 0
        for (match in PARENT_CONTEXT_BLOCK_REGEX.findAll(trimmed)) {
            if (match.range.first > cursor) {
                out.append(trimmed, cursor, match.range.first)
            }
            val block = match.value.trim()
            if (seenBlocks.add(block)) {
                out.append(match.value)
            }
            cursor = match.range.last + 1
        }
        if (cursor < trimmed.length) {
            out.append(trimmed, cursor, trimmed.length)
        }
        return out.toString().trim()
    }

    /**
     * Formats fetched section content into an evidence digest string.
     */
    fun evidenceSummaryFrom(sections: List<FetchedSection>): String =
        evidenceSummaryFrom(sections, emptyList())

    /**
     * Formats fetched section text and graphic table markdown into an evidence digest string.
     */
    fun evidenceSummaryFrom(
        sections: List<FetchedSection>,
        graphics: List<FetchedGraphic>
    ): String {
        val parts = mutableListOf<String>()
        // Stable-sort by relevance score descending so highest-scored evidence appears first while preserving document order for ties
        val sortedSections = sections.sortedByDescending { it.relevanceScore }
        val sortedGraphics = graphics.sortedByDescending { it.relevanceScore }
        val seenParentBlocks = HashSet<String>()

        sortedSections.forEach { sec ->
            // Suppress subsumed pointer stubs if content is already included in ancestor section above
            if (sec.contentSnippet.startsWith("(Content included in section [") &&
                sortedSections.any { !it.contentSnippet.startsWith("(Content included in section [") }
            ) {
                return@forEach
            }
            val topicAttr = sec.topicTitle.takeIf { it.isNotBlank() && it != sec.topicId }
                ?.let { " [Topic: $it]" }.orEmpty()
            val headerTitle = sec.sectionTitle.takeIf { it.isNotBlank() && it != sec.sectionId } ?: "Clinical Section"
            val cleanSnippet = deduplicateParentLeadIns(sec.contentSnippet, seenParentBlocks)
            if (cleanSnippet.isNotBlank()) {
                parts.add("Section: $headerTitle$topicAttr:\n$cleanSnippet")
            } else {
                val cleanTopicTitle = sec.topicTitle.takeIf { it.isNotBlank() && it != sec.topicId } ?: "Clinical Reference"
                parts.add("Section: $headerTitle from topic $cleanTopicTitle")
            }
        }
        sortedGraphics.forEach { gfx ->
            if (gfx.markdown.isNotBlank()) {
                val rawMarkdown = gfx.markdown.trim()
                val extractedTitle = if (rawMarkdown.startsWith("### Graphic Table:")) {
                    AiJsonUtils.GRAPHIC_TABLE_REGEX.find(rawMarkdown)?.groupValues?.get(1)?.trim().orEmpty()
                } else ""
                val title = gfx.title.takeIf { it.isNotBlank() && it != gfx.graphicId }
                    ?: extractedTitle.ifEmpty { "Clinical Table" }
                val topicName = gfx.topicTitle.takeIf { it.isNotBlank() && it != gfx.topicId }
                val topicAttr = topicName?.let { " [Topic: $it]" }.orEmpty()
                val cleanMarkdown = if (rawMarkdown.startsWith("### Graphic Table:")) {
                    rawMarkdown.substringAfter("\n").trimStart()
                } else {
                    rawMarkdown
                }
                parts.add("Table: $title$topicAttr:\n$cleanMarkdown")
            }
        }
        if (parts.isEmpty()) {
            return "No section text was successfully fetched in the prior turn."
        }
        return parts.joinToString("\n---\n")
    }

    /**
     * Stage 2 User Prompt: Wraps <retrieved_evidence>, <active_patient_profile>,
     * and the clinical inquiry at the final recency position.
     */
    fun formatSynthesisPrompt(
        userQuestion: String,
        turnContext: TurnContext,
        followupContext: String = ""
    ): String {
        val evidenceSummary = evidenceSummaryFrom(turnContext.fetchedSections, turnContext.fetchedGraphics)
        val patientBlock = turnContext.patientProfile?.toSystemBlock().orEmpty()
        val cleanQuestion = userQuestion.trim()
        val cleanFollowup = followupContext.trim()
            .takeIf { it.isNotEmpty() && !it.equals(cleanQuestion, ignoreCase = true) }

        return buildString {
            appendLine("<retrieved_evidence>")
            appendLine(evidenceSummary)
            appendLine("</retrieved_evidence>")
            if (patientBlock.isNotBlank()) {
                appendLine()
                appendLine("<active_patient_profile>")
                appendLine(patientBlock)
                appendLine("</active_patient_profile>")
            }
            appendLine()
            appendLine("<clinical_inquiry>")
            appendLine(cleanQuestion)
            appendLine("</clinical_inquiry>")
            if (cleanFollowup != null) {
                appendLine("<followup_context>")
                appendLine(cleanFollowup)
                appendLine("</followup_context>")
            }
            append("Start Line 1 immediately with your `**1–2 sentence bold direct clinical conclusion.**` followed by `---` and `###` sections only if the evidence adds actionable detail.")
        }
    }

    /**
     * Backwards-compatible overload for legacy call sites.
     */
    fun formatSynthesisPrompt(
        pendingInput: String,
        userQuestion: String,
        turnContext: TurnContext,
        patientProfile: PatientProfile? = null
    ): String {
        if (pendingInput.startsWith("SYSTEM NOTICE")) {
            return pendingInput
        }
        val question = if (userQuestion.isNotBlank()) userQuestion else pendingInput
        val context = if (patientProfile != null && turnContext.patientProfile == null) {
            turnContext.copy(patientProfile = patientProfile)
        } else {
            turnContext
        }
        return formatSynthesisPrompt(question, context)
    }
}
