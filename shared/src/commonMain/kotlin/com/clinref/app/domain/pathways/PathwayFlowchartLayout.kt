package com.clinref.app.domain.pathways

import kotlin.math.max

/**
 * Pure deterministic DAG layout for pathway flowcharts.
 *
 * Unlike a naive tidy-tree layout (which duplicates nodes or drops edges on the 50
 * multi-parent DAG nodes found in `utdpathways.db`), this builds a deterministic
 * spanning tree from `rootNodeId` using BFS/DFS order for primary placement and emits
 * all remaining edges separately as `isCrossEdge = true`.
 */
object PathwayFlowchartLayout {
    const val CARD_WIDTH = 228f
    const val CARD_HEIGHT = 86f
    const val HORIZONTAL_GAP = 32f
    const val VERTICAL_GAP = 68f
    const val CANVAS_PADDING = 48f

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
        val isCrossEdge: Boolean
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

        // 1. Collect all reachable contentNodes and build a deterministic spanning tree.
        val spanningChildren = LinkedHashMap<String, MutableList<String>>()
        val discovered = LinkedHashSet<String>()
        val depthMap = LinkedHashMap<String, Int>()
        val edges = mutableListOf<LayoutEdge>()

        val queue = ArrayDeque<String>()
        discovered.add(rootId)
        depthMap[rootId] = 0
        queue.addLast(rootId)

        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            val node = document.contentNode(currentId) ?: continue
            val currentDepth = depthMap[currentId] ?: 0
            val childrenList = spanningChildren.getOrPut(currentId) { mutableListOf() }

            for (linkId in node.childrenIds) {
                val link = document.contentLink(linkId) ?: continue
                if (document.contentNode(link.to) == null) continue
                val isNew = discovered.add(link.to)
                if (isNew) {
                    depthMap[link.to] = currentDepth + 1
                    childrenList.add(link.to)
                    queue.addLast(link.to)
                }
                edges.add(
                    LayoutEdge(
                        linkId = link.id,
                        fromId = currentId,
                        toId = link.to,
                        isCrossEdge = !isNew
                    )
                )
            }
        }

        // 1b. Relax multi-parent DAG depths toward longest forward depth (bounded to stay safe on cycles).
        repeat(discovered.size.coerceAtMost(32)) {
            var changed = false
            for (edge in edges) {
                if (edge.fromId == edge.toId) continue
                val fromDepth = depthMap[edge.fromId] ?: continue
                val toDepth = depthMap[edge.toId] ?: continue
                if (fromDepth + 1 > toDepth && fromDepth + 1 < discovered.size) {
                    depthMap[edge.toId] = fromDepth + 1
                    changed = true
                }
            }
            if (!changed) return@repeat
        }

        // 2. Bottom-up tidy subtree width computation (in leaf-slot units).
        val subtreeUnits = HashMap<String, Float>()
        fun computeUnits(nodeId: String): Float {
            subtreeUnits[nodeId]?.let { return it }
            val kids = spanningChildren[nodeId].orEmpty()
            val units = if (kids.isEmpty()) 1f else kids.sumOf { computeUnits(it).toDouble() }.toFloat()
            subtreeUnits[nodeId] = max(1f, units)
            return subtreeUnits[nodeId]!!
        }
        computeUnits(rootId)

        // 3. Assign X/Y coordinates deterministically.
        val slotStride = CARD_WIDTH + HORIZONTAL_GAP
        val rowStride = CARD_HEIGHT + VERTICAL_GAP
        val positions = LinkedHashMap<String, Pair<Float, Float>>()

        fun assign(nodeId: String, leftX: Float) {
            val kids = spanningChildren[nodeId].orEmpty()
            val myUnits = subtreeUnits[nodeId] ?: 1f
            val depth = depthMap[nodeId] ?: 0
            val centerX = leftX + (myUnits * slotStride) / 2f
            val x = centerX - CARD_WIDTH / 2f
            val y = CANVAS_PADDING + depth * rowStride
            positions[nodeId] = x to y

            var cursor = leftX
            for (kid in kids) {
                val kidUnits = subtreeUnits[kid] ?: 1f
                assign(kid, cursor)
                cursor += kidUnits * slotStride
            }
        }
        assign(rootId, CANVAS_PADDING)

        if (positions.isEmpty()) {
            return FlowchartGraph(emptyList(), emptyList(), 0f, 0f)
        }

        // Normalize so minimum X is CANVAS_PADDING.
        val minX = positions.values.minOfOrNull { it.first } ?: CANVAS_PADDING
        val shiftX = CANVAS_PADDING - minX

        val layoutNodes = discovered.mapNotNull { id ->
            val node = document.contentNode(id) ?: return@mapNotNull null
            val (rawX, y) = positions[id] ?: return@mapNotNull null
            val title = PathwayHtmlSanitizer.stripToPlainText(node.title).ifBlank { "Step" }
            val short = PathwayHtmlSanitizer.stripToPlainText(node.shortTitle).ifBlank { title }
            val hasExt = node.extensionIds.any { extLinkId ->
                document.extensionLink(extLinkId)?.let { document.extensionNode(it.to) != null } == true
            }
            val hasCalc = node.extensionIds.any { extLinkId ->
                val extNode = document.extensionLink(extLinkId)?.let { document.extensionNode(it.to) }
                extNode?.extension is PathwayExtension.Calculator
            }
            LayoutNode(
                id = id,
                title = title,
                shortLabel = short,
                depth = depthMap[id] ?: 0,
                x = rawX + shiftX,
                y = y,
                hasExtensions = hasExt,
                hasCalculator = hasCalc
            )
        }

        if (layoutNodes.isEmpty()) {
            return FlowchartGraph(emptyList(), emptyList(), 0f, 0f)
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
