package com.clinref.app.domain.pathways

import kotlinx.serialization.Serializable
import kotlin.math.round

@Serializable
enum class NodeVisitState {
    CURRENT,
    ACTIVE_PATH,
    VISITED,
    FUTURE
}

@Serializable
enum class ExtensionCompletionStatus {
    IN_PROGRESS,
    COMPLETED,
    SKIPPED
}

@Serializable
data class ExtensionRunState(
    val extensionId: String,
    val status: ExtensionCompletionStatus = ExtensionCompletionStatus.IN_PROGRESS,
    val radioSelections: Map<String, String> = emptyMap(),       // innerNodeId -> optionId
    val multiSelections: Map<String, Set<String>> = emptyMap(),  // innerNodeId -> set of optionIds
    val inputValues: Map<String, String> = emptyMap(),           // innerNodeId -> raw string input
    val matrixSelections: Map<String, Map<String, String>> = emptyMap(), // innerNodeId -> (rowOptionId -> responseValue)
    val touchedNodes: Set<String> = emptySet(),
    val computedSummaryHtml: String = "",
    val validationErrors: Map<String, String> = emptyMap(),
    val ownedVariables: Map<String, PathwayValue> = emptyMap()
)

@Serializable
data class PathwaySessionSnapshot(
    val pathwayId: String,
    val currentNodeId: String,
    val activePathNodeIds: List<String> = emptyList(),
    val visitedNodeIds: Set<String> = emptySet(),
    val selectedLinkByNode: Map<String, String> = emptyMap(),
    val variables: Map<String, PathwayValue> = emptyMap(),
    val extensionStates: Map<String, ExtensionRunState> = emptyMap()
)

/** Evaluated live trace of an `orderSet` or `calculator` inner graph. */
data class EvaluatedExtensionTrace(
    val visibleNodes: List<ExtensionInnerNode>,
    val endpoint: ExtensionInnerNode.Endpoint?,
    val status: ExtensionCompletionStatus,
    val summaryHtml: String,
    val validationErrors: Map<String, String>,
    val variablesDelta: Map<String, PathwayValue>
)

data class ReviewPlanSummaryItem(
    val id: String,
    val label: String?,
    val htmlContent: String
)

data class ReviewPlanStep(
    val stepNumber: Int,
    val nodeId: String,
    val titleHtml: String,
    val selectedAnswerHtml: String?,
    val summaryItems: List<ReviewPlanSummaryItem>,
    val isCurrentStep: Boolean
)

/**
 * Pure Kotlin stateful runtime for navigating pathways, evaluating `autoRouteFormula`
 * and `enableFormula`, running all 629 order sets and 19 calculators, and snapshotting/
 * restoring state across cross-links to topics, graphics, or other pathways.
 */
class PathwaySession(
    val document: PathwayDocument,
    initialSnapshot: PathwaySessionSnapshot? = null
) {
    private var snapshot: PathwaySessionSnapshot = initialSnapshot?.takeIf {
        it.pathwayId == document.id && it.currentNodeId in document.nodes
    } ?: createInitialSnapshot(document)

    fun getSnapshot(): PathwaySessionSnapshot = snapshot

    val currentNode: PathwayNode.ContentNode?
        get() = document.contentNode(snapshot.currentNodeId)

    fun nodeState(nodeId: String): NodeVisitState = when {
        nodeId == snapshot.currentNodeId -> NodeVisitState.CURRENT
        nodeId in snapshot.activePathNodeIds -> NodeVisitState.ACTIVE_PATH
        nodeId in snapshot.visitedNodeIds -> NodeVisitState.VISITED
        else -> NodeVisitState.FUTURE
    }

    fun getOutgoingLinks(nodeId: String = snapshot.currentNodeId): List<PathwayNode.ContentLink> {
        val node = document.contentNode(nodeId) ?: return emptyList()
        return node.childrenIds.mapNotNull { document.contentLink(it) }
            .filter { it.to in document.nodes }
    }

    fun getVisibleExtensionLinks(
        nodeId: String = snapshot.currentNodeId,
        includeSummaryLinks: Boolean = false
    ): List<PathwayNode.ExtensionLink> {
        val node = document.contentNode(nodeId) ?: return emptyList()
        return node.extensionIds.mapNotNull { document.extensionLink(it) }
            .filter { link ->
                (includeSummaryLinks || !link.isSummaryLink) &&
                    document.extensionNode(link.to) != null &&
                    isExtensionLinkVisible(link, snapshot.variables)
            }
    }

    /**
     * Builds the clinician's chronological Review Plan across `activePathNodeIds` (UpToDate parity):
     * - Binds answered branch labels into an ephemeral `reviewVars` map so `isSummaryLink` templates
     *   referencing `$(node.variable)` resolve cleanly without mutating `snapshot.variables`.
     * - Excludes the root scope/overview node and pass-through/unanswered steps that carry no summary items.
     * - Includes both `COMPLETED` and `SKIPPED` order sets/calculators.
     * - Omits the redundant `Selected: ...` line when a resolved `isSummaryLink` already incorporates `node.variable`.
     */
    fun buildReviewPlan(): List<ReviewPlanStep> {
        val reviewVars = snapshot.variables.toMutableMap()
        val steps = mutableListOf<ReviewPlanStep>()

        snapshot.activePathNodeIds.forEach { nodeId ->
            val node = document.contentNode(nodeId) ?: return@forEach
            val isCurrent = nodeId == snapshot.currentNodeId
            val selectedLink = if (!isCurrent) snapshot.selectedLinkByNode[nodeId]?.let { document.contentLink(it) } else null
            val rawAnswerHtml = selectedLink?.let { it.title.ifBlank { it.shortLabel } }
                ?.takeIf { raw ->
                    val plain = PathwayHtmlSanitizer.stripToPlainText(raw).replace('\u00A0', ' ').trim()
                    plain.isNotEmpty() && !isPassThroughLabel(plain)
                }
            val answerPlain = rawAnswerHtml?.let {
                PathwayHtmlSanitizer.stripToPlainText(it).replace('\u00A0', ' ').trim()
            }
            if (node.variable.isNotBlank() && !answerPlain.isNullOrBlank()) {
                reviewVars.putIfAbsent(node.variable, PathwayValue.StringValue(answerPlain))
            }

            val items = mutableListOf<ReviewPlanSummaryItem>()
            var summaryConsumedNodeVar = false
            for (link in getVisibleExtensionLinks(nodeId, includeSummaryLinks = true)) {
                val extNode = document.extensionNode(link.to) ?: continue
                when (val ext = extNode.extension) {
                    is PathwayExtension.Content -> {
                        if (!link.isSummaryLink || ext.content.isBlank()) continue
                        val sentinel = "\u0000"
                        val resolved = PathwayExpressionEngine.interpolateVariables(ext.content, reviewVars, unsetFallback = sentinel)
                        if (resolved.contains(sentinel)) continue
                        if (node.variable.isNotBlank() && ext.content.contains("$(${node.variable})")) {
                            summaryConsumedNodeVar = true
                        }
                        items.add(
                            ReviewPlanSummaryItem(
                                id = link.id,
                                label = PathwayHtmlSanitizer.stripToPlainText(link.title.ifBlank { extNode.title }).takeIf { it.isNotBlank() },
                                htmlContent = resolved
                            )
                        )
                    }
                    is PathwayExtension.OrderSet -> {
                        val trace = evaluateExtension(ext)
                        if (
                            (trace.status == ExtensionCompletionStatus.COMPLETED || trace.status == ExtensionCompletionStatus.SKIPPED) &&
                            trace.summaryHtml.isNotBlank()
                        ) {
                            val baseTitle = PathwayHtmlSanitizer.stripToPlainText(link.title.ifBlank { ext.title })
                                .ifBlank { "Order Set" }
                            val label = if (trace.status == ExtensionCompletionStatus.SKIPPED) "$baseTitle (Skipped)" else baseTitle
                            items.add(
                                ReviewPlanSummaryItem(
                                    id = ext.id,
                                    label = label,
                                    htmlContent = trace.summaryHtml
                                )
                            )
                        }
                    }
                    is PathwayExtension.Calculator -> {
                        val trace = evaluateExtension(ext)
                        if (
                            (trace.status == ExtensionCompletionStatus.COMPLETED || trace.status == ExtensionCompletionStatus.SKIPPED) &&
                            trace.summaryHtml.isNotBlank()
                        ) {
                            val baseTitle = PathwayHtmlSanitizer.stripToPlainText(link.title.ifBlank { ext.title })
                                .ifBlank { "Calculator" }
                            val label = if (trace.status == ExtensionCompletionStatus.SKIPPED) "$baseTitle (Skipped)" else baseTitle
                            items.add(
                                ReviewPlanSummaryItem(
                                    id = ext.id,
                                    label = label,
                                    htmlContent = trace.summaryHtml
                                )
                            )
                        }
                    }
                }
            }

            // Exclude root scope/overview node and pass-through/unanswered steps with no summary content.
            val isRootWithoutSummary = nodeId == document.rootNodeId && items.isEmpty()
            val hasMeaningfulDecision = rawAnswerHtml != null || items.isNotEmpty()
            if (isRootWithoutSummary || !hasMeaningfulDecision) return@forEach

            steps.add(
                ReviewPlanStep(
                    stepNumber = steps.size + 1,
                    nodeId = nodeId,
                    titleHtml = PathwayHtmlSanitizer.collapseFlowchartBreaks(node.title),
                    selectedAnswerHtml = if (summaryConsumedNodeVar) null else rawAnswerHtml?.let { PathwayHtmlSanitizer.collapseFlowchartBreaks(it) },
                    summaryItems = items,
                    isCurrentStep = isCurrent
                )
            )
        }
        return steps
    }

    private fun isPassThroughLabel(plain: String): Boolean {
        val norm = plain.lowercase()
        return norm == "continue" || norm == "next" || norm == "fill in option label"
    }

    fun formatReviewPlanPlainText(): String {
        val sb = StringBuilder()
        val title = PathwayHtmlSanitizer.stripToPlainText(document.title)
        if (title.isNotBlank()) {
            sb.appendLine(title)
            sb.appendLine()
        }
        buildReviewPlan().forEach { step ->
            val stepTitle = PathwayHtmlSanitizer.stripToPlainText(step.titleHtml).ifBlank { "Step ${step.stepNumber}" }
            sb.appendLine("${step.stepNumber}. $stepTitle")
            step.selectedAnswerHtml?.let { ans ->
                sb.appendLine("   Answer: ${PathwayHtmlSanitizer.stripToPlainText(ans)}")
            }
            step.summaryItems.forEach { item ->
                val text = PathwayHtmlSanitizer.stripToPlainText(item.htmlContent)
                if (text.isNotBlank()) {
                    if (!item.label.isNullOrBlank()) {
                        sb.appendLine("   ${item.label}: $text")
                    } else {
                        sb.appendLine("   $text")
                    }
                }
            }
            sb.appendLine()
        }
        return sb.toString().trim()
    }

    fun getExtensionState(extensionId: String): ExtensionRunState {
        return snapshot.extensionStates[extensionId] ?: ExtensionRunState(extensionId = extensionId)
    }

    fun evaluateExtension(extension: PathwayExtension): EvaluatedExtensionTrace {
        val state = getExtensionState(extension.id)
        val baseVars = baseVariablesWithoutExtension(snapshot.extensionStates, extension.id)
        return when (extension) {
            is PathwayExtension.Content -> EvaluatedExtensionTrace(
                visibleNodes = emptyList(),
                endpoint = null,
                status = ExtensionCompletionStatus.COMPLETED,
                summaryHtml = "",
                validationErrors = emptyMap(),
                variablesDelta = emptyMap()
            )
            is PathwayExtension.OrderSet -> evaluateGraph(extension.nodes, extension.connections, state, baseVars)
            is PathwayExtension.Calculator -> evaluateGraph(extension.nodes, extension.connections, state, baseVars)
        }
    }

    fun restart() {
        snapshot = createInitialSnapshot(document)
    }

    fun goBack(): Boolean {
        val path = snapshot.activePathNodeIds
        if (path.size <= 1) return false
        val newPath = path.dropLast(1)
        snapshot = snapshot.copy(
            currentNodeId = newPath.last(),
            activePathNodeIds = newPath
        )
        return true
    }

    fun jumpToNode(nodeId: String): Boolean {
        if (document.contentNode(nodeId) == null) return false
        val idx = snapshot.activePathNodeIds.indexOf(nodeId)
        val newPath = if (idx >= 0) {
            snapshot.activePathNodeIds.subList(0, idx + 1)
        } else {
            val foundPath = findShortestPath(document.rootNodeId, nodeId)
            foundPath ?: (snapshot.activePathNodeIds + nodeId)
        }
        snapshot = snapshot.copy(
            currentNodeId = nodeId,
            activePathNodeIds = newPath,
            visitedNodeIds = snapshot.visitedNodeIds + nodeId
        )
        return true
    }

    fun selectContentLink(linkId: String): Boolean {
        val link = document.contentLink(linkId) ?: return false
        val target = document.contentNode(link.to) ?: return false
        val currentIdx = snapshot.activePathNodeIds.indexOf(link.from)
        val prefix = if (currentIdx >= 0) {
            snapshot.activePathNodeIds.subList(0, currentIdx + 1)
        } else {
            findShortestPath(document.rootNodeId, link.from) ?: listOf(link.from)
        }
        val targetIdx = prefix.indexOf(target.id)
        val newPath = if (targetIdx >= 0) {
            prefix.subList(0, targetIdx + 1)
        } else {
            prefix + target.id
        }
        snapshot = snapshot.copy(
            currentNodeId = target.id,
            activePathNodeIds = newPath,
            visitedNodeIds = snapshot.visitedNodeIds + link.from + target.id,
            selectedLinkByNode = snapshot.selectedLinkByNode + (link.from to link.id)
        )
        return true
    }

    /** Attempts auto-routing from the current node if any outgoing link satisfies `autoRouteFormula`. */
    fun tryAutoRoute(): Int {
        var hops = 0
        val seen = mutableSetOf(snapshot.currentNodeId)
        while (hops < MAX_AUTO_ROUTE_HOPS) {
            // Never auto-route away from a step while an interactive calculator/order set is still IN_PROGRESS.
            val hasIncompleteExtension = getVisibleExtensionLinks(snapshot.currentNodeId).any { link ->
                val ext = document.extensionNode(link.to)?.extension ?: return@any false
                (ext is PathwayExtension.Calculator || ext is PathwayExtension.OrderSet) &&
                    evaluateExtension(ext).status == ExtensionCompletionStatus.IN_PROGRESS
            }
            if (hasIncompleteExtension) break

            val links = getOutgoingLinks(snapshot.currentNodeId)
            val match = links.firstOrNull { shouldAutoRoute(it, snapshot.variables) } ?: break
            if (match.to in seen) break
            seen.add(match.to)
            if (!selectContentLink(match.id)) break
            hops++
        }
        return hops
    }

    // ------------------------------------------------------------------
    // Extension Form Mutations
    // ------------------------------------------------------------------

    fun selectRadioOption(extension: PathwayExtension, innerNodeId: String, optionId: String) {
        val node = findInnerNode(extension, innerNodeId) as? ExtensionInnerNode.Radio ?: return
        val option = node.options.firstOrNull { it.id == optionId } ?: return
        if (option.isDisabled) return

        updateExtension(extension) { state ->
            state.copy(
                status = ExtensionCompletionStatus.IN_PROGRESS,
                radioSelections = state.radioSelections + (innerNodeId to optionId),
                touchedNodes = state.touchedNodes + innerNodeId
            )
        }
    }

    fun toggleMultiOption(extension: PathwayExtension, innerNodeId: String, optionId: String) {
        val node = findInnerNode(extension, innerNodeId) as? ExtensionInnerNode.Multi ?: return
        val option = node.options.firstOrNull { it.id == optionId } ?: return
        if (option.isDisabled) return

        updateExtension(extension) { state ->
            val current = state.multiSelections[innerNodeId].orEmpty()
            val updated = when {
                optionId in current -> current - optionId
                option.isNoneOfAbove -> setOf(optionId)
                else -> {
                    val noneIds = node.options.filter { it.isNoneOfAbove }.map { it.id }.toSet()
                    (current - noneIds) + optionId
                }
            }
            state.copy(
                status = ExtensionCompletionStatus.IN_PROGRESS,
                multiSelections = state.multiSelections + (innerNodeId to updated),
                touchedNodes = state.touchedNodes + innerNodeId
            )
        }
    }

    fun updateInputValue(extension: PathwayExtension, innerNodeId: String, value: String) {
        updateExtension(extension) { state ->
            state.copy(
                status = ExtensionCompletionStatus.IN_PROGRESS,
                inputValues = state.inputValues + (innerNodeId to value),
                touchedNodes = state.touchedNodes + innerNodeId
            )
        }
    }

    fun selectMatrixResponse(extension: PathwayExtension, innerNodeId: String, rowOptionId: String, responseValue: String) {
        updateExtension(extension) { state ->
            val rowMap = state.matrixSelections[innerNodeId].orEmpty() + (rowOptionId to responseValue)
            state.copy(
                status = ExtensionCompletionStatus.IN_PROGRESS,
                matrixSelections = state.matrixSelections + (innerNodeId to rowMap),
                touchedNodes = state.touchedNodes + innerNodeId
            )
        }
    }

    fun skipExtension(extension: PathwayExtension) {
        updateExtension(extension) { state ->
            state.copy(status = ExtensionCompletionStatus.SKIPPED)
        }
    }

    fun resetExtension(extension: PathwayExtension) {
        val cleared = ExtensionRunState(extensionId = extension.id)
        val nextStates = snapshot.extensionStates + (extension.id to cleared)
        snapshot = snapshot.copy(
            variables = foldOwnedVariables(nextStates),
            extensionStates = nextStates
        )
    }

    private fun updateExtension(
        extension: PathwayExtension,
        transform: (ExtensionRunState) -> ExtensionRunState
    ) {
        val previous = getExtensionState(extension.id)
        val nextRaw = transform(previous)
        val baseVars = baseVariablesWithoutExtension(snapshot.extensionStates, extension.id)

        val trace = when (extension) {
            is PathwayExtension.Content -> return
            is PathwayExtension.OrderSet -> evaluateGraph(extension.nodes, extension.connections, nextRaw, baseVars)
            is PathwayExtension.Calculator -> evaluateGraph(extension.nodes, extension.connections, nextRaw, baseVars)
        }

        val persistedState = nextRaw.copy(
            status = if (nextRaw.status == ExtensionCompletionStatus.SKIPPED) ExtensionCompletionStatus.SKIPPED else trace.status,
            computedSummaryHtml = trace.summaryHtml,
            validationErrors = trace.validationErrors,
            ownedVariables = if (nextRaw.status == ExtensionCompletionStatus.SKIPPED) emptyMap() else trace.variablesDelta
        )
        // Re-insert so most-recently-updated extension wins shared-variable precedence deterministically.
        val nextStates = LinkedHashMap<String, ExtensionRunState>(snapshot.extensionStates)
        nextStates.remove(extension.id)
        nextStates[extension.id] = persistedState
        snapshot = snapshot.copy(
            variables = foldOwnedVariables(nextStates),
            extensionStates = nextStates
        )
    }

    private fun baseVariablesWithoutExtension(
        states: Map<String, ExtensionRunState>,
        excludedExtensionId: String
    ): Map<String, PathwayValue> {
        val out = LinkedHashMap<String, PathwayValue>()
        for ((id, st) in states) {
            if (id != excludedExtensionId && st.status != ExtensionCompletionStatus.SKIPPED) {
                out.putAll(st.ownedVariables)
            }
        }
        return out
    }

    private fun foldOwnedVariables(states: Map<String, ExtensionRunState>): Map<String, PathwayValue> {
        val out = LinkedHashMap<String, PathwayValue>()
        for (st in states.values) {
            if (st.status != ExtensionCompletionStatus.SKIPPED) {
                out.putAll(st.ownedVariables)
            }
        }
        return out
    }

    private fun findInnerNode(extension: PathwayExtension, id: String): ExtensionInnerNode? = when (extension) {
        is PathwayExtension.Content -> null
        is PathwayExtension.OrderSet -> extension.nodes.firstOrNull { it.id == id }
        is PathwayExtension.Calculator -> extension.nodes.firstOrNull { it.id == id }
    }

    // ------------------------------------------------------------------
    // Pathfinding & Graph Evaluator
    // ------------------------------------------------------------------

    private fun findShortestPath(startId: String, targetId: String): List<String>? {
        if (startId == targetId) return listOf(startId)
        val queue = ArrayDeque<List<String>>()
        val seen = mutableSetOf(startId)
        queue.addLast(listOf(startId))
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            val last = path.last()
            val links = getOutgoingLinks(last)
            for (link in links) {
                if (link.to == targetId) return path + targetId
                if (seen.add(link.to)) queue.addLast(path + link.to)
            }
        }
        return null
    }

    companion object {
        private const val MAX_AUTO_ROUTE_HOPS = 12
        private const val MAX_GRAPH_STEPS = 500

        /** Exact `main.js` semantics for `contentLink.autoRouteFormula`. */
        fun shouldAutoRoute(link: PathwayNode.ContentLink, variables: Map<String, PathwayValue>): Boolean {
            if (!link.isAutoRouteEnabled) return false
            if (link.isAutoRouteExpressionEnabled == false) return true
            if (link.autoRouteFormula.isBlank()) return false
            return PathwayExpressionEngine.evaluateBoolean(link.autoRouteFormula, variables)
        }

        /** Exact `main.js` semantics for `extensionLink.enableFormula` + `formula`. */
        fun isExtensionLinkVisible(link: PathwayNode.ExtensionLink, variables: Map<String, PathwayValue>): Boolean {
            if (!link.enableFormula || link.formula.isBlank()) return true
            return PathwayExpressionEngine.evaluateBoolean(link.formula, variables)
        }

        fun createInitialSnapshot(document: PathwayDocument): PathwaySessionSnapshot {
            val root = document.rootNodeId
            return PathwaySessionSnapshot(
                pathwayId = document.id,
                currentNodeId = root,
                activePathNodeIds = listOf(root),
                visitedNodeIds = setOf(root)
            )
        }

        private fun roundDecimalSafe(value: Double): Double = round(value * 1_000_000.0) / 1_000_000.0

        /**
         * Applies calculator `FunctionNode` display formatting (`defaultUnit == "%"` and
         * `format == "OneDecimalPlace"`) while preserving the raw numeric value in
         * [PathwayValue.NumberValue.value] for comparisons and `autoRouteFormula`.
         *
         * Raw `utdpathways.db` quirks:
         * - CURB-65 (`120057`): scores 0–3 assign decimal strings (`"0.007"`–`"0.145"`) with
         *   `defaultUnit = "%"`, whereas scores 4–5 assign pre-formatted `"40.0%"` with no unit.
         * - PSI (`120057`): Class I assigns `"0.001"` (`defaultUnit = "%"`, no `%` in template),
         *   while Classes II–V assign `"0.006"`–`"0.27"` (`defaultUnit = "%"`, `OneDecimalPlace`,
         *   and `%` already present in template); `autoRouteFormula` compares the raw decimal.
         * - VBAC (`120065`): computes `round(p * 100, 0) / 100` with `defaultUnit = "%"` and
         *   routes on `$(VBAC_score) >= 0`.
         * - Lab (`126698`) & MME (`120884`): `OneDecimalPlace` suppresses raw float tails (e.g. `r_value`).
         */
        private fun formatFunctionResult(
            value: PathwayValue,
            format: String,
            defaultUnit: String
        ): PathwayValue {
            val isPercent = defaultUnit.trim() == "%"
            val isOneDecimal = format.equals("OneDecimalPlace", ignoreCase = true)
            if (!isPercent && !isOneDecimal) return value
            val num = value.asNumberOrNull() ?: return value
            val display = when {
                isPercent && isOneDecimal -> "${formatFixedDecimals(num * 100.0, 1)}%"
                isPercent -> "${formatPathwayNumber(num * 100.0)}%"
                else -> formatPathwayNumber(roundHalfAwayFromZero(num, 1))
            }
            return PathwayValue.NumberValue(num, formatted = display)
        }

        /**
         * Evaluates a calculator or order-set inner graph from its `start` node.
         *
         * Known raw `utdpathways.db` quirks (not engine bugs):
         * - Unreachable draft nodes (never visited from `start`): `120056` CHA2DS2-VASc male/female
         *   carry an embedded disconnected HAS-BLED subgraph (19 nodes each); `120417` has orphaned
         *   `CRC_age_display2`; `138287` PHQ-9 has orphaned `phq_9_user_entry`.
         * - Intentional dead-end `info` nodes (0 outgoing edges): `122238` Prediabetes `"No tests"`
         *   and `126698` Lab value entry bilirubin warnings (`bilirubin_total < bilirubin_direct`).
         * - Raw content/formula typos preserved verbatim: `120063` sodium endpoint prints `mg/dL`
         *   instead of `mEq/L`; `126698` `albumin_SI` (g/L) divides by `3.3` instead of `33`.
         * - Optional `Multi` nodes with `notSelectedValue = "0"` (e.g. CURB-65) evaluate to
         *   `COMPLETED` with score `0` before the user toggles any option.
         */
        private fun evaluateGraph(
            nodes: List<ExtensionInnerNode>,
            connections: List<ExtensionConnection>,
            state: ExtensionRunState,
            baseVariables: Map<String, PathwayValue>
        ): EvaluatedExtensionTrace {
            if (nodes.isEmpty()) {
                return EvaluatedExtensionTrace(emptyList(), null, ExtensionCompletionStatus.IN_PROGRESS, "", emptyMap(), emptyMap())
            }
            val byId = nodes.associateBy { it.id }
            val outEdges = connections.groupBy { it.sourceNodeId to it.sourcePortIndex }
            val startNode = nodes.firstOrNull { it is ExtensionInnerNode.Start }
                ?: return EvaluatedExtensionTrace(emptyList(), null, ExtensionCompletionStatus.IN_PROGRESS, "", emptyMap(), emptyMap())

            val localVars = LinkedHashMap<String, PathwayValue>()
            val mergedVars = LinkedHashMap<String, PathwayValue>(baseVariables)
            val validationErrors = LinkedHashMap<String, String>()
            val visibleNodes = mutableListOf<ExtensionInnerNode>()
            val selectedSummaries = mutableListOf<String>()

            fun setVar(name: String, value: PathwayValue) {
                if (name.isNotBlank()) {
                    localVars[name] = value
                    mergedVars[name] = value
                }
            }

            fun nextNode(nodeId: String, portIndex: Int = 0): ExtensionInnerNode? {
                val targetId = outEdges[nodeId to portIndex]?.firstOrNull()?.targetNodeId ?: return null
                return byId[targetId]
            }

            var current: ExtensionInnerNode? = nextNode(startNode.id, 0)
            var endpoint: ExtensionInnerNode.Endpoint? = null
            var blocked = false
            var steps = 0
            val seenVisitCount = mutableMapOf<String, Int>()

            while (current != null && steps < MAX_GRAPH_STEPS) {
                steps++
                val visitCount = (seenVisitCount[current.id] ?: 0) + 1
                seenVisitCount[current.id] = visitCount
                if (visitCount > 3) {
                    blocked = true
                    break
                }

                when (val node = current) {
                    is ExtensionInnerNode.Start -> {
                        current = nextNode(node.id, 0)
                    }
                    is ExtensionInnerNode.Info -> {
                        visibleNodes.add(node)
                        current = nextNode(node.id, 0)
                    }
                    is ExtensionInnerNode.TextValue -> {
                        // 61 calculator and 14 orderSet text nodes store their template in `description` with blank `value`.
                        // Prefer `value` first because dual-field nodes (e.g. Geneva 120061) keep current text in `value`.
                        val template = node.value.ifBlank { node.description }.ifBlank { node.text }
                        val interpolated = PathwayExpressionEngine.interpolateVariables(template, mergedVars, "")
                        if (node.variable.isNotBlank()) {
                            setVar(node.variable, PathwayValue.fromRaw(interpolated))
                        }
                        current = nextNode(node.id, 0)
                    }
                    is ExtensionInnerNode.FunctionNode -> {
                        val assigned = PathwayExpressionEngine.evaluateAssignment(node.expression, mergedVars)
                        if (assigned != null) {
                            val formattedValue = formatFunctionResult(assigned.second, node.format, node.defaultUnit)
                            setVar(assigned.first, formattedValue)
                        }
                        current = nextNode(node.id, 0)
                    }
                    is ExtensionInnerNode.IfBranch -> {
                        // Empirically verified across CAT, PHQ-9, Prediabetes, Diabetes:
                        // port 1 = TRUE (then branch), port 0 = FALSE (else branch).
                        val condition = PathwayExpressionEngine.evaluateBoolean(node.expression, mergedVars)
                        val port = if (condition) 1 else 0
                        current = nextNode(node.id, port)
                    }
                    is ExtensionInnerNode.Decision -> {
                        var matchedPort = -1
                        for ((idx, opt) in node.options.withIndex()) {
                            if (opt.value.isNotBlank() && PathwayExpressionEngine.evaluateBoolean(opt.value, mergedVars)) {
                                matchedPort = idx
                                break
                            }
                        }
                        if (matchedPort >= 0) {
                            current = nextNode(node.id, matchedPort)
                        } else {
                            blocked = true
                            break
                        }
                    }
                    is ExtensionInnerNode.Radio -> {
                        visibleNodes.add(node)
                        val selectedOptId = state.radioSelections[node.id]
                        val selectedOpt = selectedOptId?.let { id -> node.options.firstOrNull { it.id == id } }
                        if (selectedOpt != null) {
                            val rawValue = PathwayExpressionEngine.interpolateVariables(
                                selectedOpt.selectedValue.ifEmpty { selectedOpt.title },
                                mergedVars,
                                unsetFallback = ""
                            )
                            val valObj = PathwayValue.fromRaw(rawValue)
                            setVar(node.variable, valObj)
                            node.options.forEach { opt ->
                                if (opt.id == selectedOpt.id && opt.variable.isNotBlank()) {
                                    setVar(opt.variable, valObj)
                                } else if (opt.variable.isNotBlank()) {
                                    localVars.remove(opt.variable)
                                    mergedVars.remove(opt.variable)
                                }
                            }
                            if (selectedOpt.includeInSummary) {
                                val summaryText = selectedOpt.decisionSummary.ifBlank { selectedOpt.orderSummary }
                                if (summaryText.isNotBlank()) selectedSummaries.add(summaryText)
                            }
                            current = nextNode(node.id, 0)
                        } else {
                            blocked = true
                            break
                        }
                    }
                    is ExtensionInnerNode.Multi -> {
                        visibleNodes.add(node)
                        val chosenIds = state.multiSelections[node.id].orEmpty()
                        var sum = 0.0
                        var hasNumeric = false
                        var hasNonNumericSelection = false
                        val selectedTexts = mutableListOf<String>()
                        node.options.forEach { opt ->
                            val isSelected = opt.id in chosenIds
                            val raw = if (isSelected) opt.selectedValue else opt.notSelectedValue
                            if (raw.isNotEmpty()) {
                                val pv = PathwayValue.fromRaw(raw)
                                if (opt.variable.isNotBlank()) setVar(opt.variable, pv)
                                val num = pv.asNumberOrNull()
                                if (num != null) {
                                    sum += num
                                    hasNumeric = true
                                } else if (isSelected) {
                                    hasNonNumericSelection = true
                                    selectedTexts.add(raw)
                                }
                            } else if (opt.variable.isNotBlank()) {
                                // Only default unselected options to 0 when the option uses numeric values.
                                val optIsNumeric = opt.selectedValue.toDoubleOrNull() != null
                                if (optIsNumeric) {
                                    setVar(opt.variable, PathwayValue.NumberValue(if (isSelected) 1.0 else 0.0))
                                } else {
                                    localVars.remove(opt.variable)
                                    mergedVars.remove(opt.variable)
                                }
                            }
                            if (isSelected && opt.includeInSummary) {
                                val summaryText = opt.decisionSummary.ifBlank { opt.orderSummary }
                                if (summaryText.isNotBlank()) selectedSummaries.add(summaryText)
                            }
                        }
                        if (node.variable.isNotBlank()) {
                            when {
                                // Non-numeric selections (e.g. meal names in 120323) must never collide with numeric sentinel "1" ("None").
                                hasNonNumericSelection -> {
                                    setVar(node.variable, PathwayValue.StringValue(selectedTexts.joinToString(", ")))
                                }
                                hasNumeric -> {
                                    setVar(node.variable, PathwayValue.NumberValue(roundDecimalSafe(sum)))
                                }
                                else -> {
                                    localVars.remove(node.variable)
                                    mergedVars.remove(node.variable)
                                }
                            }
                        }
                        if (node.required && chosenIds.isEmpty()) {
                            blocked = true
                            break
                        }
                        current = nextNode(node.id, 0)
                    }
                    is ExtensionInnerNode.TextInput -> {
                        visibleNodes.add(node)
                        val raw = state.inputValues[node.id].orEmpty()
                        if (raw.isNotEmpty()) {
                            if (node.variable.isNotBlank()) setVar(node.variable, PathwayValue.StringValue(raw))
                            current = nextNode(node.id, 0)
                        } else if (!node.required) {
                            current = nextNode(node.id, 0)
                        } else {
                            blocked = true
                            break
                        }
                    }
                    is ExtensionInnerNode.NumberInput -> {
                        visibleNodes.add(node)
                        val raw = state.inputValues[node.id].orEmpty().trim()
                        // Deliberately require input even when raw JSON sets `required = false`:
                        // in 120417, `age_relative_crc`/`age_relative_ap` explicitly instruct
                        // "if unknown, enter 60" and feed directly into arithmetic (`- 10`, `smallerEq`).
                        if (raw.isEmpty()) {
                            blocked = true
                            break
                        }
                        if (!node.isNumericalType) {
                            if (node.variable.isNotBlank()) setVar(node.variable, PathwayValue.StringValue(raw))
                            current = nextNode(node.id, 0)
                        } else {
                            val num = raw.toDoubleOrNull()
                            when {
                                num == null || !num.isFinite() -> {
                                    validationErrors[node.id] = "Enter a valid number"
                                    blocked = true
                                    break
                                }
                                node.minRangeValue != null && num < node.minRangeValue -> {
                                    validationErrors[node.id] = buildRangeMessage(node)
                                    blocked = true
                                    break
                                }
                                node.maxRangeValue != null && num > node.maxRangeValue -> {
                                    validationErrors[node.id] = buildRangeMessage(node)
                                    blocked = true
                                    break
                                }
                                else -> {
                                    if (node.variable.isNotBlank()) setVar(node.variable, PathwayValue.NumberValue(num))
                                    current = nextNode(node.id, 0)
                                }
                            }
                        }
                    }
                    is ExtensionInnerNode.RatingScale -> {
                        visibleNodes.add(node)
                        if (commitMatrixIfComplete(node.id, node.variable, node.options, state, ::setVar)) {
                            current = nextNode(node.id, 0)
                        } else {
                            blocked = true
                            break
                        }
                    }
                    is ExtensionInnerNode.TableSelect -> {
                        visibleNodes.add(node)
                        if (commitMatrixIfComplete(node.id, node.variable, node.options, state, ::setVar)) {
                            current = nextNode(node.id, 0)
                        } else {
                            blocked = true
                            break
                        }
                    }
                    is ExtensionInnerNode.Endpoint -> {
                        endpoint = node
                        break
                    }
                }
            }

            val status = when {
                state.status == ExtensionCompletionStatus.SKIPPED -> ExtensionCompletionStatus.SKIPPED
                endpoint != null && !blocked && validationErrors.isEmpty() -> ExtensionCompletionStatus.COMPLETED
                else -> ExtensionCompletionStatus.IN_PROGRESS
            }

            val rawSummary = when (status) {
                ExtensionCompletionStatus.SKIPPED -> {
                    val ep = endpoint ?: nodes.filterIsInstance<ExtensionInnerNode.Endpoint>().firstOrNull()
                    if (ep == null) "" else {
                        if (ep.useCalculatorSummaries || ep.useSkippedSummaryAsDecisionSummary) {
                            ep.summarySkipped.ifBlank { ep.decisionSummarySkipped }
                        } else {
                            ep.decisionSummarySkipped.ifBlank { ep.summarySkipped }
                        }
                    }
                }
                ExtensionCompletionStatus.COMPLETED -> {
                    val ep = endpoint
                    val fromEp = if (ep == null) "" else {
                        if (ep.useCalculatorSummaries) {
                            ep.summary.ifBlank { ep.decisionSummaryCompleted }
                        } else {
                            ep.decisionSummaryCompleted.ifBlank { ep.summary }
                        }
                    }
                    fromEp.ifBlank { selectedSummaries.joinToString("\n") }
                }
                ExtensionCompletionStatus.IN_PROGRESS -> {
                    endpoint?.summaryUncompleted.orEmpty()
                }
            }

            // Never interpolate discarded half-filled localVars into a skipped summary.
            val summaryVars = if (status == ExtensionCompletionStatus.SKIPPED) baseVariables else mergedVars
            val summaryHtml = if (rawSummary.isNotBlank()) {
                PathwayExpressionEngine.interpolateVariables(rawSummary, summaryVars, unsetFallback = "—")
            } else {
                ""
            }

            return EvaluatedExtensionTrace(
                visibleNodes = visibleNodes,
                endpoint = endpoint,
                status = status,
                summaryHtml = summaryHtml,
                validationErrors = validationErrors,
                variablesDelta = localVars
            )
        }

        private fun commitMatrixIfComplete(
            nodeId: String,
            variable: String,
            rows: List<MatrixRowOption>,
            state: ExtensionRunState,
            setVar: (String, PathwayValue) -> Unit
        ): Boolean {
            if (rows.isEmpty()) return false
            val rowValues = state.matrixSelections[nodeId].orEmpty()
            val pending = ArrayList<Pair<String, PathwayValue>>(rows.size)
            var sum = 0.0
            for (row in rows) {
                val raw = rowValues[row.id] ?: return false
                val pv = PathwayValue.fromRaw(raw)
                if (row.variable.isNotBlank()) pending.add(row.variable to pv)
                sum += pv.asNumberOrNull() ?: 0.0
            }
            for ((k, v) in pending) setVar(k, v)
            if (variable.isNotBlank()) setVar(variable, PathwayValue.NumberValue(roundDecimalSafe(sum)))
            return true
        }

        private fun buildRangeMessage(node: ExtensionInnerNode.NumberInput): String {
            val unitSuffix = node.displayUnit.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
            return when {
                node.minRangeValue != null && node.maxRangeValue != null ->
                    "Enter a value between ${formatPathwayNumber(node.minRangeValue)} and ${formatPathwayNumber(node.maxRangeValue)}$unitSuffix"
                node.minRangeValue != null ->
                    "Enter a value ≥ ${formatPathwayNumber(node.minRangeValue)}$unitSuffix"
                node.maxRangeValue != null ->
                    "Enter a value ≤ ${formatPathwayNumber(node.maxRangeValue)}$unitSuffix"
                else -> "Invalid value"
            }
        }
    }
}
