package com.clinref.app.ui.pathways

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clinref.app.domain.pathways.NodeVisitState
import com.clinref.app.domain.pathways.PathwayFlowchartLayout
import com.clinref.app.domain.pathways.PathwaySessionSnapshot
import com.clinref.app.ui.icons.ClinRefIcons
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val MIN_SCALE = 0.18f
private const val MAX_SCALE = 2.0f
private const val DEFAULT_FOCUS_SCALE = 0.85f

private class CachedEdgeGeometry(
    val linkId: String,
    val isCrossEdge: Boolean,
    val layerSpan: Int,
    val linePath: Path,
    val arrowPath: Path,
    val label: String,
    val labelAnchor: Offset,
    val boundsDp: Rect
)

/**
 * Interactive native Compose flowchart canvas displaying compact layered pathway DAGs with:
 * - auto-centering on the active step (never opening on an empty corner),
 * - fanned attachment ports on multi-parent merge nodes so incoming arrows never smudge together,
 * - crisp branch pill labels (`Yes` / `No`) positioned near edge origins,
 * - edge and node viewport culling for 60 fps scrolling on the 102-node `120904` pathway,
 * - zoom-to-fit / recenter-on-step controls and tap-to-jump navigation.
 */
@Composable
fun PathwayFlowchartCanvas(
    graph: PathwayFlowchartLayout.FlowchartGraph,
    snapshot: PathwaySessionSnapshot,
    onNodeClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialScale: Float = DEFAULT_FOCUS_SCALE,
    initialOffset: Offset = Offset.Zero,
    onViewportChanged: (Float, Offset) -> Unit = { _, _ -> }
) {
    val density = LocalDensity.current
    val pxPerDp = density.density
    val textMeasurer = rememberTextMeasurer()

    var scale by remember(graph) { mutableFloatStateOf(initialScale) }
    var offset by remember(graph) { mutableStateOf(initialOffset) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var hasAutoCentered by remember(graph) { mutableStateOf(initialOffset != Offset.Zero) }

    val primaryColor = MaterialTheme.colorScheme.primary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val onPrimaryContainer = MaterialTheme.colorScheme.onPrimaryContainer
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val onSecondaryContainer = MaterialTheme.colorScheme.onSecondaryContainer
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerLow
    val surfaceHighColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val futureSurfaceColor = MaterialTheme.colorScheme.surface
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    val activeEdgeColor = MaterialTheme.colorScheme.primary
    val crossEdgeColor = MaterialTheme.colorScheme.outline

    val labelTextStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium
    )

    val activeEdgeIds = remember(snapshot.selectedLinkByNode) {
        snapshot.selectedLinkByNode.values.toSet()
    }
    val activePathSet = remember(snapshot.activePathNodeIds) {
        snapshot.activePathNodeIds.toSet()
    }

    val dashEffect = remember(pxPerDp) {
        PathEffect.dashPathEffect(floatArrayOf(7f * pxPerDp, 5f * pxPerDp))
    }

    fun centerOnNode(nodeId: String, targetScale: Float = DEFAULT_FOCUS_SCALE) {
        val vpW = viewportSize.width
        val vpH = viewportSize.height
        if (vpW == 0 || vpH == 0) return
        val targetNode = graph.nodesById[nodeId] ?: graph.nodes.firstOrNull() ?: return
        val s = targetScale.coerceIn(MIN_SCALE, MAX_SCALE)
        val nodeCenterXPx = targetNode.centerX * pxPerDp
        val nodeCenterYPx = (targetNode.y + targetNode.height * 0.5f) * pxPerDp
        val newOffset = Offset(
            x = vpW * 0.5f - nodeCenterXPx * s,
            y = vpH * 0.34f - nodeCenterYPx * s
        )
        scale = s
        offset = newOffset
        onViewportChanged(s, newOffset)
    }

    fun fitToScreen() {
        val vpW = viewportSize.width
        val vpH = viewportSize.height
        if (vpW == 0 || vpH == 0 || graph.width <= 0f || graph.height <= 0f) return
        val contentW = graph.width * pxPerDp
        val contentH = graph.height * pxPerDp
        val fitScale = min(vpW / contentW, vpH / contentH).coerceIn(MIN_SCALE, 1.1f)
        val newOffset = Offset(
            x = (vpW - contentW * fitScale) / 2f,
            y = (vpH - contentH * fitScale) / 2f
        )
        scale = fitScale
        offset = newOffset
        onViewportChanged(fitScale, newOffset)
    }

    LaunchedEffect(graph, viewportSize) {
        if (!hasAutoCentered && viewportSize.width > 0 && viewportSize.height > 0 && graph.nodes.isNotEmpty()) {
            centerOnNode(snapshot.currentNodeId, scale.coerceIn(MIN_SCALE, MAX_SCALE))
            hasAutoCentered = true
        }
    }

    // Precompute edge geometry with fanned attachment ports so merge edges never collide on 1 pixel.
    val cachedEdges = remember(graph, pxPerDp) {
        val arrowLen = 7f * pxPerDp
        val arrowAngle = 0.45

        val outgoingSorted = graph.edges.groupBy { it.fromId }.mapValues { (_, list) ->
            list.sortedBy { graph.nodesById[it.toId]?.centerX ?: 0f }
        }
        val incomingSorted = graph.edges.groupBy { it.toId }.mapValues { (_, list) ->
            list.sortedBy { graph.nodesById[it.fromId]?.centerX ?: 0f }
        }

        fun portFraction(index: Int, count: Int): Float {
            if (count <= 1) return 0f
            // Spread across middle 72% of card edge so arrows stay well inside rounded corners.
            return -0.36f + (0.72f * index / (count - 1))
        }

        graph.edges.mapNotNull { edge ->
            val from = graph.nodesById[edge.fromId] ?: return@mapNotNull null
            val to = graph.nodesById[edge.toId] ?: return@mapNotNull null

            val outGroup = outgoingSorted[edge.fromId].orEmpty()
            val outIdx = outGroup.indexOfFirst { it.linkId == edge.linkId }.coerceAtLeast(0)
            val inGroup = incomingSorted[edge.toId].orEmpty()
            val inIdx = inGroup.indexOfFirst { it.linkId == edge.linkId }.coerceAtLeast(0)

            val startXDp = from.centerX + from.width * portFraction(outIdx, outGroup.size)
            val startYDp = from.bottomY
            val endXDp = to.centerX + to.width * portFraction(inIdx, inGroup.size)
            val endYDp = to.topY

            val startX = startXDp * pxPerDp
            val startY = startYDp * pxPerDp
            val endX = endXDp * pxPerDp
            val endY = endYDp * pxPerDp

            val linePath: Path
            val labelAnchor: Offset
            val minXDp: Float
            val maxXDp: Float
            val minYDp: Float
            val maxYDp: Float

            if (endY > startY + 12f * pxPerDp) {
                val dy = endY - startY
                val ctrl1Y = startY + min(dy * 0.45f, 52f * pxPerDp)
                val ctrl2Y = endY - min(dy * 0.45f, 52f * pxPerDp)
                linePath = Path().apply {
                    moveTo(startX, startY)
                    cubicTo(startX, ctrl1Y, endX, ctrl2Y, endX, endY)
                }
                // Place label near the top of the outgoing curve (t = 0.28) so long edges stay readable.
                val t = if (edge.layerSpan == 1) 0.42f else 0.16f
                val omt = 1f - t
                val lx = omt * omt * omt * startX +
                    3f * omt * omt * t * startX +
                    3f * omt * t * t * endX +
                    t * t * t * endX
                val ly = omt * omt * omt * startY +
                    3f * omt * omt * t * ctrl1Y +
                    3f * omt * t * t * ctrl2Y +
                    t * t * t * endY
                labelAnchor = Offset(lx, ly)
                minXDp = minOf(startXDp, endXDp) - 24f
                maxXDp = maxOf(startXDp, endXDp) + 24f
                minYDp = startYDp - 16f
                maxYDp = endYDp + 16f
            } else {
                // Upward or same-row cross-edge: arc cleanly outside & enter top edge vertically.
                val detourXDp = maxOf(startXDp, endXDp) + PathwayFlowchartLayout.CARD_WIDTH * 0.55f
                val detourX = detourXDp * pxPerDp
                val entryTopY = endY - 24f * pxPerDp
                linePath = Path().apply {
                    moveTo(startX, startY)
                    cubicTo(detourX, startY + 24f * pxPerDp, detourX, entryTopY, endX, entryTopY)
                    lineTo(endX, endY)
                }
                labelAnchor = Offset(detourX * 0.85f + startX * 0.15f, startY + 18f * pxPerDp)
                minXDp = minOf(startXDp, endXDp) - 24f
                maxXDp = detourXDp + 24f
                minYDp = minOf(startYDp, endYDp) - 32f
                maxYDp = maxOf(startYDp, endYDp) + 32f
            }

            val dirAngle = kotlin.math.PI / 2.0
            val arrowPath = Path().apply {
                moveTo(endX, endY)
                lineTo(
                    endX - (arrowLen * cos(dirAngle - arrowAngle)).toFloat(),
                    endY - (arrowLen * sin(dirAngle - arrowAngle)).toFloat()
                )
                lineTo(
                    endX - (arrowLen * cos(dirAngle + arrowAngle)).toFloat(),
                    endY - (arrowLen * sin(dirAngle + arrowAngle)).toFloat()
                )
                close()
            }
            CachedEdgeGeometry(
                linkId = edge.linkId,
                isCrossEdge = edge.isCrossEdge,
                layerSpan = edge.layerSpan,
                linePath = linePath,
                arrowPath = arrowPath,
                label = edge.label,
                labelAnchor = labelAnchor,
                boundsDp = Rect(minXDp, minYDp, maxXDp, maxYDp)
            )
        }
    }

    val viewportBoundsDp = remember(scale, offset, viewportSize, pxPerDp) {
        if (viewportSize.width == 0 || viewportSize.height == 0) {
            null
        } else {
            val marginDp = 120f
            val invScale = 1f / scale
            Rect(
                left = (-offset.x * invScale) / pxPerDp - marginDp,
                top = (-offset.y * invScale) / pxPerDp - marginDp,
                right = ((viewportSize.width - offset.x) * invScale) / pxPerDp + marginDp,
                bottom = ((viewportSize.height - offset.y) * invScale) / pxPerDp + marginDp
            )
        }
    }

    val visibleNodes = remember(graph, viewportBoundsDp) {
        if (viewportBoundsDp == null) {
            graph.nodes.take(64)
        } else {
            graph.nodes.filter { node ->
                node.x + node.width >= viewportBoundsDp.left && node.x <= viewportBoundsDp.right &&
                    node.y + node.height >= viewportBoundsDp.top && node.y <= viewportBoundsDp.bottom
            }
        }
    }

    val visibleEdges = remember(cachedEdges, viewportBoundsDp) {
        if (viewportBoundsDp == null) cachedEdges
        else cachedEdges.filter { edge -> edge.boundsDp.overlaps(viewportBoundsDp) }
    }

    fun zoomAround(pivot: Offset, factor: Float) {
        val newScale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        val actualFactor = newScale / scale
        val newOffset = pivot - (pivot - offset) * actualFactor
        scale = newScale
        offset = newOffset
        onViewportChanged(newScale, newOffset)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .onSizeChanged { viewportSize = it }
            .pointerInput(graph) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
                    val actualFactor = newScale / scale
                    val newOffset = centroid - (centroid - offset) * actualFactor + pan
                    scale = newScale
                    offset = newOffset
                    onViewportChanged(newScale, newOffset)
                }
            }
    ) {
        Box(
            modifier = Modifier
                .size(width = graph.width.dp, height = graph.height.dp)
                .graphicsLayer {
                    translationX = offset.x
                    translationY = offset.y
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(0f, 0f)
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val activeStroke = Stroke(width = 2.6f * pxPerDp, cap = StrokeCap.Round)
                val normalStroke = Stroke(width = 1.5f * pxPerDp, cap = StrokeCap.Round)
                val crossStroke = Stroke(width = 1.3f * pxPerDp, cap = StrokeCap.Round, pathEffect = dashEffect)
                val showLabels = scale >= 0.42f

                // Pass 1: inactive long/cross edges behind everything at reduced alpha.
                for (edge in visibleEdges) {
                    if (edge.linkId in activeEdgeIds) continue
                    val isLongSpan = edge.layerSpan >= 3 || edge.isCrossEdge
                    if (!isLongSpan) continue
                    val color = crossEdgeColor.copy(alpha = if (edge.layerSpan >= 3) 0.28f else 0.55f)
                    drawPath(path = edge.linePath, color = color, style = crossStroke)
                    drawPath(path = edge.arrowPath, color = color)
                }

                // Pass 2: normal local edges.
                for (edge in visibleEdges) {
                    if (edge.linkId in activeEdgeIds) continue
                    if (edge.layerSpan >= 3 || edge.isCrossEdge) continue
                    drawPath(path = edge.linePath, color = outlineColor, style = normalStroke)
                    drawPath(path = edge.arrowPath, color = outlineColor)
                }

                // Pass 3: active selected path edges on top.
                for (edge in visibleEdges) {
                    if (edge.linkId !in activeEdgeIds) continue
                    drawPath(path = edge.linePath, color = activeEdgeColor, style = activeStroke)
                    drawPath(path = edge.arrowPath, color = activeEdgeColor)
                }

                // Pass 4: compact branch pill labels (e.g. Yes / No).
                if (showLabels) {
                    val padH = 5f * pxPerDp
                    val padV = 2f * pxPerDp
                    val corner = CornerRadius(6f * pxPerDp, 6f * pxPerDp)
                    for (edge in visibleEdges) {
                        if (edge.label.isEmpty()) continue
                        val isActive = edge.linkId in activeEdgeIds
                        if (!isActive && edge.layerSpan >= 5 && scale < 0.65f) continue
                        val measured = textMeasurer.measure(
                            text = edge.label,
                            style = labelTextStyle.copy(
                                color = if (isActive) onPrimaryContainer else onSurfaceVariant
                            )
                        )
                        val pillW = measured.size.width + padH * 2f
                        val pillH = measured.size.height + padV * 2f
                        val topLeft = Offset(
                            x = edge.labelAnchor.x - pillW / 2f,
                            y = edge.labelAnchor.y - pillH / 2f
                        )
                        drawRoundRect(
                            color = if (isActive) primaryContainer else surfaceHighColor,
                            topLeft = topLeft,
                            size = Size(pillW, pillH),
                            cornerRadius = corner
                        )
                        drawRoundRect(
                            color = if (isActive) primaryColor.copy(alpha = 0.7f) else outlineColor.copy(alpha = 0.8f),
                            topLeft = topLeft,
                            size = Size(pillW, pillH),
                            cornerRadius = corner,
                            style = Stroke(width = 0.75f * pxPerDp)
                        )
                        drawText(
                            textLayoutResult = measured,
                            topLeft = Offset(topLeft.x + padH, topLeft.y + padV)
                        )
                    }
                }
            }

            for (node in visibleNodes) {
                val state = when {
                    node.id == snapshot.currentNodeId -> NodeVisitState.CURRENT
                    node.id in activePathSet -> NodeVisitState.ACTIVE_PATH
                    node.id in snapshot.visitedNodeIds -> NodeVisitState.VISITED
                    else -> NodeVisitState.FUTURE
                }
                val bgColor = when (state) {
                    NodeVisitState.CURRENT -> primaryContainer
                    NodeVisitState.ACTIVE_PATH -> secondaryContainer
                    NodeVisitState.VISITED -> surfaceColor
                    NodeVisitState.FUTURE -> futureSurfaceColor
                }
                val borderColor = when (state) {
                    NodeVisitState.CURRENT -> primaryColor
                    NodeVisitState.ACTIVE_PATH -> primaryColor.copy(alpha = 0.6f)
                    NodeVisitState.VISITED -> outlineColor
                    NodeVisitState.FUTURE -> outlineColor.copy(alpha = 0.7f)
                }
                val contentColor = when (state) {
                    NodeVisitState.CURRENT -> onPrimaryContainer
                    NodeVisitState.ACTIVE_PATH -> onSecondaryContainer
                    NodeVisitState.VISITED -> onSurface
                    NodeVisitState.FUTURE -> onSurfaceVariant
                }
                val borderWidth = if (state == NodeVisitState.CURRENT) 2.dp else 1.dp

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = bgColor,
                    border = BorderStroke(borderWidth, borderColor),
                    tonalElevation = if (state == NodeVisitState.CURRENT) 3.dp else 0.dp,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (node.x * pxPerDp).roundToInt(),
                                y = (node.y * pxPerDp).roundToInt()
                            )
                        }
                        .size(width = node.width.dp, height = node.height.dp)
                        .clickable { onNodeClick(node.id) }
                        .pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = node.shortLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (state == NodeVisitState.CURRENT) FontWeight.Bold else FontWeight.Medium
                            ),
                            color = contentColor,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (node.hasCalculator || node.hasExtensions) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (node.hasCalculator) ClinRefIcons.Filled.Tune else ClinRefIcons.Filled.Description,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                    tint = primaryColor
                                )
                                Text(
                                    text = if (node.hasCalculator) "Calculator" else "Details",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = contentColor.copy(alpha = 0.8f)
                                )
                            }
                        }
                    }
                }
            }
        }

        val viewportCenter = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilledTonalIconButton(
                onClick = { zoomAround(viewportCenter, 1f / 1.25f) },
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = "Zoom out" }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text("−", style = MaterialTheme.typography.titleMedium)
            }
            FilledTonalIconButton(
                onClick = { fitToScreen() },
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = "Fit flowchart" }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(ClinRefIcons.Filled.AccountTree, contentDescription = "Fit flowchart", modifier = Modifier.size(18.dp))
            }
            FilledTonalIconButton(
                onClick = { centerOnNode(snapshot.currentNodeId, DEFAULT_FOCUS_SCALE) },
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = "Center on current step" }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(ClinRefIcons.Filled.Refresh, contentDescription = "Center on current step", modifier = Modifier.size(18.dp))
            }
            FilledTonalIconButton(
                onClick = { zoomAround(viewportCenter, 1.25f) },
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = "Zoom in" }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text("+", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
