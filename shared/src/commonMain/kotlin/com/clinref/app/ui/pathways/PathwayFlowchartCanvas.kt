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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.clinref.app.domain.pathways.NodeVisitState
import com.clinref.app.domain.pathways.PathwayFlowchartLayout
import com.clinref.app.domain.pathways.PathwaySessionSnapshot
import com.clinref.app.ui.icons.ClinRefIcons
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private class CachedEdgeGeometry(
    val linkId: String,
    val isCrossEdge: Boolean,
    val linePath: Path,
    val arrowPath: Path
)

/**
 * Interactive native Compose flowchart canvas displaying pathway DAG nodes and edges
 * with centroid-anchored pan/zoom, cached edge geometry, viewport node culling (fast on
 * the 567-node `120904` pathway), visit-state styling, and tap-to-jump navigation.
 */
@Composable
fun PathwayFlowchartCanvas(
    graph: PathwayFlowchartLayout.FlowchartGraph,
    snapshot: PathwaySessionSnapshot,
    onNodeClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialScale: Float = 0.85f,
    initialOffset: Offset = Offset.Zero,
    onViewportChanged: (Float, Offset) -> Unit = { _, _ -> }
) {
    val density = LocalDensity.current
    val pxPerDp = density.density
    var scale by remember(graph) { mutableFloatStateOf(initialScale) }
    var offset by remember(graph) { mutableStateOf(initialOffset) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    val primaryColor = MaterialTheme.colorScheme.primary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val onPrimaryContainer = MaterialTheme.colorScheme.onPrimaryContainer
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val onSecondaryContainer = MaterialTheme.colorScheme.onSecondaryContainer
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerLow
    val futureSurfaceColor = MaterialTheme.colorScheme.surface
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    val activeEdgeColor = MaterialTheme.colorScheme.primary
    val crossEdgeColor = MaterialTheme.colorScheme.outline

    val activeEdgeIds = remember(snapshot.selectedLinkByNode) {
        snapshot.selectedLinkByNode.values.toSet()
    }
    val activePathSet = remember(snapshot.activePathNodeIds) {
        snapshot.activePathNodeIds.toSet()
    }

    val dashEffect = remember(pxPerDp) {
        PathEffect.dashPathEffect(floatArrayOf(8f * pxPerDp, 6f * pxPerDp))
    }

    // Precompute edge paths and arrowheads once per graph/density instead of every draw frame.
    val cachedEdges = remember(graph, pxPerDp) {
        val arrowLen = 7f * pxPerDp
        val arrowAngle = 0.45
        graph.edges.mapNotNull { edge ->
            val from = graph.nodesById[edge.fromId] ?: return@mapNotNull null
            val to = graph.nodesById[edge.toId] ?: return@mapNotNull null
            val startX = from.centerX * pxPerDp
            val startY = from.bottomY * pxPerDp
            val endX = to.centerX * pxPerDp
            val endY = to.topY * pxPerDp

            val linePath: Path
            val dirAngle: Double
            if (endY > startY + 12f * pxPerDp) {
                val ctrlY = (startY + endY) / 2f
                linePath = Path().apply {
                    moveTo(startX, startY)
                    cubicTo(startX, ctrlY, endX, ctrlY, endX, endY)
                }
                dirAngle = kotlin.math.PI / 2.0 // pointing cleanly downward into top edge
            } else {
                // Upward or same-row cross-edge: arc cleanly above target card so arrowhead is never occluded.
                val detourX = maxOf(startX, endX) + (PathwayFlowchartLayout.CARD_WIDTH * 0.6f) * pxPerDp
                val entryTopY = endY - 24f * pxPerDp
                linePath = Path().apply {
                    moveTo(startX, startY)
                    cubicTo(detourX, startY + 24f * pxPerDp, detourX, entryTopY, endX, entryTopY)
                    lineTo(endX, endY)
                }
                dirAngle = kotlin.math.PI / 2.0 // enters vertically downward onto target top edge
            }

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
                linePath = linePath,
                arrowPath = arrowPath
            )
        }
    }

    // Cull off-screen node cards so large pathways (e.g., 567-node 120904) stay fast.
    val visibleNodes = remember(graph, scale, offset, viewportSize, pxPerDp) {
        if (viewportSize.width == 0 || viewportSize.height == 0) {
            graph.nodes.take(64)
        } else {
            val marginDp = 120f
            val invScale = 1f / scale
            val minX = (-offset.x * invScale) / pxPerDp - marginDp
            val minY = (-offset.y * invScale) / pxPerDp - marginDp
            val maxX = ((viewportSize.width - offset.x) * invScale) / pxPerDp + marginDp
            val maxY = ((viewportSize.height - offset.y) * invScale) / pxPerDp + marginDp
            graph.nodes.filter { node ->
                node.x + node.width >= minX && node.x <= maxX &&
                    node.y + node.height >= minY && node.y <= maxY
            }
        }
    }

    fun zoomAround(pivot: Offset, factor: Float) {
        val newScale = (scale * factor).coerceIn(0.25f, 2.0f)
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
                    val newScale = (scale * zoom).coerceIn(0.25f, 2.0f)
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
                val activeStroke = Stroke(width = 2.5f * pxPerDp, cap = StrokeCap.Round)
                val normalStroke = Stroke(width = 1.5f * pxPerDp, cap = StrokeCap.Round)
                val crossStroke = Stroke(width = 1.5f * pxPerDp, cap = StrokeCap.Round, pathEffect = dashEffect)

                for (edge in cachedEdges) {
                    val isActive = edge.linkId in activeEdgeIds
                    val color = when {
                        isActive -> activeEdgeColor
                        edge.isCrossEdge -> crossEdgeColor.copy(alpha = 0.7f)
                        else -> outlineColor
                    }
                    val stroke = when {
                        isActive -> activeStroke
                        edge.isCrossEdge -> crossStroke
                        else -> normalStroke
                    }
                    drawPath(path = edge.linePath, color = color, style = stroke)
                    drawPath(path = edge.arrowPath, color = color)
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
                onClick = { zoomAround(viewportCenter, 1f / 1.2f) },
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = "Zoom out" }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text("−", style = MaterialTheme.typography.titleMedium)
            }
            FilledTonalIconButton(
                onClick = {
                    scale = 0.85f
                    offset = Offset.Zero
                    onViewportChanged(scale, offset)
                },
                modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(ClinRefIcons.Filled.Refresh, contentDescription = "Reset view", modifier = Modifier.size(18.dp))
            }
            FilledTonalIconButton(
                onClick = { zoomAround(viewportCenter, 1.2f) },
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
