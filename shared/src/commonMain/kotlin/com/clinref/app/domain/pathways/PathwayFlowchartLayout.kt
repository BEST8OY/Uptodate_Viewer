package com.clinref.app.domain.pathways

import kotlin.math.max

/**
 * Pure deterministic Sugiyama-style layered DAG layout for pathway flowcharts.
 *
 * Compared to a naive leaf-slot tree layout (which ballooned the 102-node `120904` pathway
 * to 43 columns / 11,244 dp wide with 70% empty space), this:
 * 1. Assigns layers by longest forward depth (multi-parent merge nodes sit below their deepest parent).
 * 2. Minimizes edge crossings per layer via alternating top-down / bottom-up barycenter sweeps.
 * 3. Packs each layer tightly to only the nodes in that layer, then gently centers nodes relative
 *    to their connected neighbors while strictly preserving non-overlapping order.
 * 4. Emits plain-text branch labels (`Yes` / `No`) and ignores hidden `isSummaryLink` extensions
 *    when setting `hasExtensions`.
 */
object PathwayFlowchartLayout {
    const val CARD_WIDTH = 228f
    const val CARD_HEIGHT = 84f
    const val HORIZONTAL_GAP = 36f
    const val VERTICAL_GAP = 84f
    const val CANVAS_PADDING = 48f
    private const val MAX_LABEL_CHARS = 18
    private const val BARYCENTER_SWEEPS = 4

    data class LayoutNode(
        val id: String,
        val title: String,
        val shortLabel: String,
        val depth: Int,
        val x: Float,
        val y: Float,
        val width: Float = CARD_WIDTH,
        val height: Float = CARD_HEIGHT,
        val hasExtensions: Boolean = false,
        val hasCalculator: Boolean = false
    ) {
        val centerX: Float get() = x + width / 2f
        val topY: Float get() = y
        val bottomY: Float get() = y + height
    }

    data class LayoutEdge(
        val linkId: String,
        val fromId: String,
        val toId: String,
        val isCrossEdge: Boolean,
        val label: String = "",
        val layerSpan: Int = 1
    )

    data class FlowchartGraph(
        val nodes: List<LayoutNode>,
        val edges: List<LayoutEdge>,
        val width: Float,
        val height: Float
    ) {
        val nodesById: Map<String, LayoutNode> = nodes.associateBy { it.id }
    }

    fun compute(document: PathwayDocument): FlowchartGraph {
        val rootId = document.rootNodeId
        if (document.contentNode(rootId) == null) {
            return FlowchartGraph(emptyList(), emptyList(), 0f, 0f)
        }

        // 1. Collect all reachable contentNodes and edges via deterministic BFS.
        val discovered = LinkedHashSet<String>()
        val bfsOrder = HashMap<String, Int>()
        val depthMap = LinkedHashMap<String, Int>()
        val rawEdges = mutableListOf<Triple<PathwayNode.ContentLink, String, Boolean>>()

        val queue = ArrayDeque<String>()
        discovered.add(rootId)
        bfsOrder[rootId] = 0
        depthMap[rootId] = 0
        queue.addLast(rootId)

        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            val node = document.contentNode(currentId) ?: continue
            val currentDepth = depthMap[currentId] ?: 0

            for (linkId in node.childrenIds) {
                val link = document.contentLink(linkId) ?: continue
                if (document.contentNode(link.to) == null) continue
                val isNew = discovered.add(link.to)
                if (isNew) {
                    bfsOrder[link.to] = bfsOrder.size
                    depthMap[link.to] = currentDepth + 1
                    queue.addLast(link.to)
                }
                rawEdges.add(Triple(link, currentId, !isNew))
            }
        }

        // 2. Relax multi-parent DAG depths toward longest forward depth (bounded for cycle safety).
        repeat(discovered.size.coerceAtMost(32)) {
            var changed = false
            for ((link, fromId, _) in rawEdges) {
                if (fromId == link.to) continue
                val fromDepth = depthMap[fromId] ?: continue
                val toDepth = depthMap[link.to] ?: continue
                if (fromDepth + 1 > toDepth && fromDepth + 1 < discovered.size) {
                    depthMap[link.to] = fromDepth + 1
                    changed = true
                }
            }
            if (!changed) return@repeat
        }

        // Build adjacency lists for crossing minimization & centering.
        val parentsOf = HashMap<String, MutableList<String>>(discovered.size)
        val childrenOf = HashMap<String, MutableList<String>>(discovered.size)
        for ((link, fromId, _) in rawEdges) {
            if (fromId == link.to) continue
            childrenOf.getOrPut(fromId) { mutableListOf() }.add(link.to)
            parentsOf.getOrPut(link.to) { mutableListOf() }.add(fromId)
        }

        // 3. Group nodes by layer (depth).
        val maxDepth = depthMap.values.maxOrNull() ?: 0
        val layers = Array(maxDepth + 1) { mutableListOf<String>() }
        for (id in discovered) {
            val d = (depthMap[id] ?: 0).coerceIn(0, maxDepth)
            layers[d].add(id)
        }

        // 4. Barycenter crossing minimization (alternating top-down and bottom-up sweeps).
        val posInLayer = HashMap<String, Int>(discovered.size)
        fun refreshPositions(d: Int) {
            layers[d].forEachIndexed { idx, id -> posInLayer[id] = idx }
        }
        for (d in 0..maxDepth) refreshPositions(d)

        fun sortLayerByBarycenter(d: Int, useParents: Boolean) {
            if (layers[d].size <= 1) return
            val scored = layers[d].mapIndexed { curIdx, id ->
                val neighbors = if (useParents) parentsOf[id] else childrenOf[id]
                val valid = neighbors?.filter { n ->
                    val nd = depthMap[n] ?: return@filter false
                    if (useParents) nd < d else nd > d
                }.orEmpty()
                val avg = if (valid.isNotEmpty()) {
                    valid.sumOf { (posInLayer[it] ?: 0).toDouble() } / valid.size
                } else {
                    curIdx.toDouble()
                }
                Triple(id, avg, bfsOrder[id] ?: 0)
            }
            val sorted = scored.sortedWith(compareBy<Triple<String, Double, Int>>({ it.second }, { it.third }))
            layers[d].clear()
            sorted.forEach { layers[d].add(it.first) }
            refreshPositions(d)
        }

        repeat(BARYCENTER_SWEEPS) {
            for (d in 1..maxDepth) sortLayerByBarycenter(d, useParents = true)
            for (d in (maxDepth - 1) downTo 0) sortLayerByBarycenter(d, useParents = false)
        }

        // 5. Compact per-layer horizontal packing, then light neighbor-centering without overlap.
        val strideX = CARD_WIDTH + HORIZONTAL_GAP
        val strideY = CARD_HEIGHT + VERTICAL_GAP
        val maxLayerWidth = layers.maxOfOrNull { it.size }?.let { max(1, it) * strideX - HORIZONTAL_GAP } ?: CARD_WIDTH
        val xById = HashMap<String, Float>(discovered.size)

        for (d in 0..maxDepth) {
            val row = layers[d]
            if (row.isEmpty()) continue
            val rowWidth = row.size * strideX - HORIZONTAL_GAP
            val startX = CANVAS_PADDING + (maxLayerWidth - rowWidth) / 2f
            row.forEachIndexed { idx, id ->
                xById[id] = startX + idx * strideX
            }
        }

        fun centerLayer(d: Int, useParents: Boolean) {
            val row = layers[d]
            if (row.isEmpty()) return
            val desired = row.map { id ->
                val neighbors = if (useParents) parentsOf[id] else childrenOf[id]
                val valid = neighbors?.filter { n ->
                    val nd = depthMap[n] ?: return@filter false
                    if (useParents) nd < d else nd > d
                }.orEmpty()
                if (valid.isNotEmpty()) {
                    val avgCenter = valid.sumOf { ((xById[it] ?: 0f) + CARD_WIDTH / 2f).toDouble() } / valid.size
                    (avgCenter - CARD_WIDTH / 2.0).toFloat()
                } else {
                    xById[id] ?: CANVAS_PADDING
                }
            }
            // Strictly keep every layer inside [CANVAS_PADDING, CANVAS_PADDING + maxLayerWidth - CARD_WIDTH]
            // so iterative sweeps can never ratchet canvas width wider than the widest layer.
            val rightLimit = CANVAS_PADDING + maxLayerWidth - CARD_WIDTH
            val placed = FloatArray(row.size)
            for (i in row.indices) {
                val minAllowed = if (i == 0) CANVAS_PADDING else placed[i - 1] + strideX
                val maxForIndex = rightLimit - (row.lastIndex - i) * strideX
                placed[i] = desired[i].coerceIn(minAllowed, maxForIndex)
            }
            for (i in (row.size - 1) downTo 0) {
                val maxAllowed = if (i == row.lastIndex) rightLimit else placed[i + 1] - strideX
                val minAllowed = if (i == 0) CANVAS_PADDING else placed[i - 1] + strideX
                placed[i] = desired[i].coerceIn(minAllowed, maxAllowed)
            }
            row.forEachIndexed { i, id -> xById[id] = placed[i] }
        }

        repeat(2) {
            for (d in 1..maxDepth) centerLayer(d, useParents = true)
            for (d in (maxDepth - 1) downTo 0) centerLayer(d, useParents = false)
        }

        val minX = xById.values.minOrNull() ?: CANVAS_PADDING
        val shiftX = CANVAS_PADDING - minX

        val layoutNodes = discovered.mapNotNull { id ->
            val node = document.contentNode(id) ?: return@mapNotNull null
            val rawX = xById[id] ?: return@mapNotNull null
            val depth = depthMap[id] ?: 0
            val y = CANVAS_PADDING + depth * strideY
            val title = PathwayHtmlSanitizer.stripToPlainText(node.title).ifBlank { "Step" }
            val short = PathwayHtmlSanitizer.stripToPlainText(node.shortTitle).ifBlank { title }
            val visibleExtNodes = node.extensionIds.mapNotNull { extLinkId ->
                val link = document.extensionLink(extLinkId) ?: return@mapNotNull null
                if (link.isSummaryLink) return@mapNotNull null
                document.extensionNode(link.to)
            }
            LayoutNode(
                id = id,
                title = title,
                shortLabel = short,
                depth = depth,
                x = rawX + shiftX,
                y = y,
                hasExtensions = visibleExtNodes.isNotEmpty(),
                hasCalculator = visibleExtNodes.any { it.extension is PathwayExtension.Calculator }
            )
        }

        if (layoutNodes.isEmpty()) {
            return FlowchartGraph(emptyList(), emptyList(), 0f, 0f)
        }

        val edges = rawEdges.map { (link, fromId, isCross) ->
            val dFrom = depthMap[fromId] ?: 0
            val dTo = depthMap[link.to] ?: 0
            val rawLabel = PathwayHtmlSanitizer.stripToPlainText(link.shortLabel.ifBlank { link.title })
                .replace('\u00A0', ' ')
                .trim()
            val label = when {
                rawLabel.isEmpty() -> ""
                rawLabel.length > MAX_LABEL_CHARS -> rawLabel.take(MAX_LABEL_CHARS - 1).trimEnd() + "…"
                else -> rawLabel
            }
            LayoutEdge(
                linkId = link.id,
                fromId = fromId,
                toId = link.to,
                isCrossEdge = isCross,
                label = label,
                layerSpan = max(1, dTo - dFrom)
            )
        }

        val maxX = layoutNodes.maxOf { it.x + it.width }
        val maxY = layoutNodes.maxOf { it.y + it.height }

        return FlowchartGraph(
            nodes = layoutNodes,
            edges = edges,
            width = maxX + CANVAS_PADDING,
            height = maxY + CANVAS_PADDING
        )
    }
}
