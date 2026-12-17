package com.clinref.app.ui.content

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Live vertical viewport metrics reported by the platform article renderer.
 */
@Immutable
data class ArticleViewportMetrics(
    val scrollY: Float = 0f,
    val viewportHeight: Float = 0f,
    val contentHeight: Float = 0f
) {
    val maxScrollY: Float
        get() = (contentHeight - viewportHeight).coerceAtLeast(0f)

    val isScrollable: Boolean
        get() = viewportHeight > 0f && maxScrollY > 1f

    val scrollFraction: Float
        get() = if (maxScrollY > 0f) (scrollY / maxScrollY).coerceIn(0f, 1f) else 0f

    val viewportFraction: Float
        get() = if (contentHeight > 0f) (viewportHeight / contentHeight).coerceIn(0f, 1f) else 1f
}

/**
 * Computed vertical thumb position and size within a scrollbar track of height [trackHeightPx].
 */
internal data class ThumbGeometry(
    val thumbTopPx: Float,
    val thumbHeightPx: Float,
    val isScrollable: Boolean
)

internal fun computeThumbGeometry(
    metrics: ArticleViewportMetrics,
    trackHeightPx: Float,
    minThumbHeightPx: Float,
    overrideScrollFraction: Float? = null
): ThumbGeometry {
    if (!metrics.isScrollable || trackHeightPx <= 0f) {
        return ThumbGeometry(thumbTopPx = 0f, thumbHeightPx = 0f, isScrollable = false)
    }
    val clampedMin = minThumbHeightPx.coerceIn(0f, trackHeightPx)
    val thumbHeight = (metrics.viewportFraction * trackHeightPx).coerceIn(clampedMin, trackHeightPx)
    val availableTrack = (trackHeightPx - thumbHeight).coerceAtLeast(0f)
    val fraction = (overrideScrollFraction ?: metrics.scrollFraction).coerceIn(0f, 1f)
    return ThumbGeometry(
        thumbTopPx = fraction * availableTrack,
        thumbHeightPx = thumbHeight,
        isScrollable = true
    )
}

internal fun dragOffsetToScrollFraction(
    pointerYInTrackPx: Float,
    thumbHeightPx: Float,
    trackHeightPx: Float,
    grabOffsetInThumbPx: Float
): Float {
    val availableTrack = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
    if (availableTrack <= 0f) return 0f
    return ((pointerYInTrackPx - grabOffsetInThumbPx) / availableTrack).coerceIn(0f, 1f)
}

private const val SCROLLBAR_FADE_DELAY_MS = 1200L
private const val SCROLLBAR_FADE_IN_MS = 100
private const val SCROLLBAR_FADE_OUT_MS = 300
private val HIT_STRIP_WIDTH = 18.dp
private val TRAILING_INSET = 3.dp
private val VERTICAL_TRACK_PADDING = 6.dp
private val MIN_THUMB_HEIGHT = 36.dp
private val RESTING_THUMB_WIDTH = 4.dp
private val SEARCH_THUMB_WIDTH = 6.dp
private val ACTIVE_THUMB_WIDTH = 7.dp
private val TICK_MIN_HEIGHT = 2.dp
private val ACTIVE_TICK_HEIGHT = 3.dp

/**
 * Native-feeling Compose scrollbar overlay for [HtmlContentWebView]:
 * - Fades in on scroll/hover/drag and fades out after [SCROLLBAR_FADE_DELAY_MS] of inactivity.
 * - Uses theme-aware Material 3 colors so the thumb stays crisp in both light and dark modes.
 * - Supports smooth vertical thumb dragging without shifting on initial grab.
 * - Remains visible during in-page search when matches exist and renders match tick marks.
 */
@Composable
fun ArticleScrollbar(
    metrics: ArticleViewportMetrics,
    onScrollToFraction: (Float) -> Unit,
    findMatchPositions: List<Float> = emptyList(),
    activeMatchIndex: Int = -1,
    isSearching: Boolean = false,
    modifier: Modifier = Modifier
) {
    val showSearchTicks = isSearching && findMatchPositions.isNotEmpty()
    if (!metrics.isScrollable && !showSearchTicks) return

    val density = LocalDensity.current
    val minThumbPx = with(density) { MIN_THUMB_HEIGHT.toPx() }
    val trailingInsetPx = with(density) { TRAILING_INSET.toPx() }
    val verticalPaddingPx = with(density) { VERTICAL_TRACK_PADDING.toPx() }

    var containerHeightPx by remember { mutableIntStateOf(0) }
    var isDragging by remember { mutableStateOf(false) }
    var isHovered by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var isAwake by remember { mutableStateOf(false) }

    val currentMetrics by rememberUpdatedState(metrics)
    val currentOnScrollToFraction by rememberUpdatedState(onScrollToFraction)

    LaunchedEffect(metrics.scrollY, metrics.contentHeight, metrics.viewportHeight) {
        if (metrics.isScrollable) {
            isAwake = true
            delay(SCROLLBAR_FADE_DELAY_MS)
            isAwake = false
        } else {
            isAwake = false
        }
    }

    val shouldShow = metrics.isScrollable && (isAwake || isDragging || isHovered || showSearchTicks) ||
        showSearchTicks
    val alpha by animateFloatAsState(
        targetValue = if (shouldShow) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (shouldShow) SCROLLBAR_FADE_IN_MS else SCROLLBAR_FADE_OUT_MS
        ),
        label = "article_scrollbar_alpha"
    )

    val thumbWidthDp by animateDpAsState(
        targetValue = when {
            isDragging || isHovered -> ACTIVE_THUMB_WIDTH
            showSearchTicks -> SEARCH_THUMB_WIDTH
            else -> RESTING_THUMB_WIDTH
        },
        animationSpec = tween(durationMillis = 140),
        label = "article_scrollbar_width"
    )

    val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val thumbColor by animateColorAsState(
        targetValue = if (isDragging || isHovered) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.52f)
        },
        animationSpec = tween(durationMillis = 140),
        label = "article_scrollbar_color"
    )
    val trackColor = when {
        isDragging || isHovered -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.48f)
        showSearchTicks -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.28f)
        else -> Color.Transparent
    }
    val inactiveTickColor = if (isDarkSurface) {
        Color(0xFFFFD54F).copy(alpha = 0.78f)
    } else {
        Color(0xFFF9A825).copy(alpha = 0.85f)
    }
    val activeTickColor = Color(0xFFFF6D00)

    val trackHeightPx = (containerHeightPx - verticalPaddingPx * 2f).coerceAtLeast(0f)

    Box(
        modifier = modifier
            .width(HIT_STRIP_WIDTH)
            .fillMaxHeight()
            .testTag("article_scrollbar")
            .onSizeChanged { containerHeightPx = it.height }
            .pointerHoverIcon(if (isHovered || isDragging) PointerIcon.Hand else PointerIcon.Default)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            PointerEventType.Enter -> isHovered = true
                            PointerEventType.Exit -> isHovered = false
                        }
                    }
                }
            }
            .pointerInput(shouldShow, metrics.isScrollable, trackHeightPx, minThumbPx, verticalPaddingPx) {
                if (!shouldShow || !metrics.isScrollable || trackHeightPx <= 0f) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pointerYInTrack = (down.position.y - verticalPaddingPx).coerceIn(0f, trackHeightPx)
                    val initialGeom = computeThumbGeometry(
                        metrics = currentMetrics,
                        trackHeightPx = trackHeightPx,
                        minThumbHeightPx = minThumbPx
                    )
                    if (!initialGeom.isScrollable) return@awaitEachGesture

                    val hitInsideThumb = pointerYInTrack >= initialGeom.thumbTopPx &&
                        pointerYInTrack <= initialGeom.thumbTopPx + initialGeom.thumbHeightPx
                    val grabOffset = if (hitInsideThumb) {
                        pointerYInTrack - initialGeom.thumbTopPx
                    } else {
                        initialGeom.thumbHeightPx * 0.5f
                    }

                    var startedDrag = false
                    verticalDrag(down.id) { change ->
                        change.consume()
                        if (!startedDrag) {
                            startedDrag = true
                            isDragging = true
                        }
                        val currentYInTrack = (change.position.y - verticalPaddingPx).coerceIn(0f, trackHeightPx)
                        val nextFraction = dragOffsetToScrollFraction(
                            pointerYInTrackPx = currentYInTrack,
                            thumbHeightPx = initialGeom.thumbHeightPx,
                            trackHeightPx = trackHeightPx,
                            grabOffsetInThumbPx = grabOffset
                        )
                        dragFraction = nextFraction
                        currentOnScrollToFraction(nextFraction)
                    }
                    isDragging = false
                }
            }
            .padding(vertical = VERTICAL_TRACK_PADDING)
    ) {
        if (alpha > 0.005f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val trackH = size.height
                if (trackH <= 0f) return@Canvas
                val thumbW = thumbWidthDp.toPx()
                val trackW = maxOf(thumbW, if (showSearchTicks) SEARCH_THUMB_WIDTH.toPx() else thumbW)
                val barLeft = (size.width - trackW - trailingInsetPx).coerceAtLeast(0f)
                val thumbLeft = (size.width - thumbW - trailingInsetPx).coerceAtLeast(0f)
                val radius = CornerRadius(trackW / 2f, trackW / 2f)

                if (trackColor.alpha > 0f) {
                    drawRoundRect(
                        color = trackColor.copy(alpha = trackColor.alpha * alpha),
                        topLeft = Offset(barLeft, 0f),
                        size = Size(trackW, trackH),
                        cornerRadius = radius
                    )
                }

                // Draw search match tick marks along the track before the thumb
                if (showSearchTicks) {
                    val tickH = TICK_MIN_HEIGHT.toPx()
                    val activeH = ACTIVE_TICK_HEIGHT.toPx()
                    val tickRadius = CornerRadius(tickH / 2f, tickH / 2f)
                    val activeRadius = CornerRadius(activeH / 2f, activeH / 2f)

                    for (i in findMatchPositions.indices) {
                        if (i == activeMatchIndex) continue
                        val frac = findMatchPositions[i].coerceIn(0f, 1f)
                        val y = (frac * (trackH - tickH)).coerceIn(0f, (trackH - tickH).coerceAtLeast(0f))
                        drawRoundRect(
                            color = inactiveTickColor.copy(alpha = inactiveTickColor.alpha * alpha),
                            topLeft = Offset(barLeft, y),
                            size = Size(trackW, tickH),
                            cornerRadius = tickRadius
                        )
                    }
                    if (activeMatchIndex in findMatchPositions.indices) {
                        val activeFrac = findMatchPositions[activeMatchIndex].coerceIn(0f, 1f)
                        val y = (activeFrac * (trackH - activeH)).coerceIn(0f, (trackH - activeH).coerceAtLeast(0f))
                        drawRoundRect(
                            color = activeTickColor.copy(alpha = alpha),
                            topLeft = Offset(barLeft, y),
                            size = Size(trackW, activeH),
                            cornerRadius = activeRadius
                        )
                    }
                }

                val geom = computeThumbGeometry(
                    metrics = metrics,
                    trackHeightPx = trackH,
                    minThumbHeightPx = minThumbPx,
                    overrideScrollFraction = if (isDragging) dragFraction else null
                )
                if (geom.isScrollable && geom.thumbHeightPx > 0f) {
                    drawRoundRect(
                        color = thumbColor.copy(alpha = thumbColor.alpha * alpha),
                        topLeft = Offset(thumbLeft, geom.thumbTopPx),
                        size = Size(thumbW, geom.thumbHeightPx),
                        cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f)
                    )
                }
            }
        }
    }
}
