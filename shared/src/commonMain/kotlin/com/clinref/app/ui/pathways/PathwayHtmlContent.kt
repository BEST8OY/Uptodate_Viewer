package com.clinref.app.ui.pathways

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clinref.app.domain.pathways.PathwayExpressionEngine
import com.clinref.app.domain.pathways.PathwayHtmlSanitizer
import com.clinref.app.domain.pathways.PathwayLinkReference
import com.clinref.app.domain.pathways.PathwayValue
import com.clinref.app.ui.icons.ClinRefIcons

/**
 * Pure Compose renderer for sanitized `utdpathways.db` HTML content (zero WebView, zero JS).
 * Supports paragraphs, headings, nested/indented lists, collapsible `<details>` sections,
 * tables (with `colSpan` and `rowSpan` grid alignment), blockquotes, rich inline styles,
 * `data-type="mention"` / `$(var|"default")` interpolation, and clickable internal links.
 */
@Composable
fun PathwayHtmlContent(
    html: String,
    variables: Map<String, PathwayValue> = emptyMap(),
    onLinkClick: (PathwayLinkReference) -> Unit = {},
    modifier: Modifier = Modifier,
    baseTextStyle: TextStyle = MaterialTheme.typography.bodyMedium
) {
    val interpolatedHtml = remember(html, variables) {
        if (html.contains("$(")) {
            PathwayExpressionEngine.interpolateVariables(html, variables, unsetFallback = "—")
        } else {
            html
        }
    }
    val blocks = remember(interpolatedHtml) { PathwayHtmlSanitizer.parseBlocks(interpolatedHtml) }
    if (blocks.isEmpty()) return
    val currentOnLinkClick by rememberUpdatedState(onLinkClick)
    val contentScopeKey = remember(interpolatedHtml) { interpolatedHtml.hashCode().toString(16) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        blocks.forEachIndexed { idx, block ->
            RenderBlock(
                block = block,
                variables = variables,
                onLinkClick = { ref -> currentOnLinkClick(ref) },
                baseTextStyle = baseTextStyle,
                keyPrefix = "${contentScopeKey}_b$idx"
            )
        }
    }
}

@Composable
private fun RenderBlock(
    block: PathwayHtmlSanitizer.Block,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    baseTextStyle: TextStyle,
    keyPrefix: String
) {
    when (block) {
        is PathwayHtmlSanitizer.Block.Paragraph -> {
            val contentColor = LocalContentColor.current
            val annotated = buildStyledAnnotatedString(
                inlines = block.inlines,
                variables = variables,
                onLinkClick = onLinkClick,
                linkColor = MaterialTheme.colorScheme.primary,
                popupColor = MaterialTheme.colorScheme.tertiary,
                highlightColor = MaterialTheme.colorScheme.tertiaryContainer
            )
            Text(
                text = annotated,
                style = baseTextStyle.copy(color = contentColor),
                modifier = Modifier.padding(start = (block.indent * 16).dp)
            )
        }

        is PathwayHtmlSanitizer.Block.Heading -> {
            val contentColor = LocalContentColor.current
            val style = when {
                block.level <= 3 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                else -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
            }
            val annotated = buildStyledAnnotatedString(
                inlines = block.inlines,
                variables = variables,
                onLinkClick = onLinkClick,
                linkColor = MaterialTheme.colorScheme.primary,
                popupColor = MaterialTheme.colorScheme.tertiary,
                highlightColor = MaterialTheme.colorScheme.tertiaryContainer
            )
            Text(
                text = annotated,
                style = style.copy(color = contentColor),
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        is PathwayHtmlSanitizer.Block.ListBlock -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                block.items.forEachIndexed { idx, item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = (8 + item.indent * 16).dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        val marker = if (block.ordered) "${idx + 1}." else "•"
                        Text(
                            text = marker,
                            style = baseTextStyle.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            item.children.forEachIndexed { cIdx, child ->
                                RenderBlock(
                                    block = child,
                                    variables = variables,
                                    onLinkClick = onLinkClick,
                                    baseTextStyle = baseTextStyle,
                                    keyPrefix = "${keyPrefix}_i${idx}_$cIdx"
                                )
                            }
                        }
                    }
                }
            }
        }

        is PathwayHtmlSanitizer.Block.DetailsBlock -> {
            var expanded by rememberSaveable(keyPrefix) { mutableStateOf(block.defaultOpen) }
            val summaryText = buildStyledAnnotatedString(
                inlines = block.summary,
                variables = variables,
                onLinkClick = onLinkClick,
                linkColor = MaterialTheme.colorScheme.primary,
                popupColor = MaterialTheme.colorScheme.tertiary,
                highlightColor = MaterialTheme.colorScheme.tertiaryContainer
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { expanded = !expanded }
                            .pointerHoverIcon(PointerIcon.Hand)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (expanded) ClinRefIcons.Filled.KeyboardArrowDown else ClinRefIcons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = summaryText,
                            style = baseTextStyle.copy(
                                fontWeight = FontWeight.Medium,
                                color = LocalContentColor.current
                            ),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 12.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            block.children.forEachIndexed { cIdx, child ->
                                RenderBlock(
                                    block = child,
                                    variables = variables,
                                    onLinkClick = onLinkClick,
                                    baseTextStyle = baseTextStyle,
                                    keyPrefix = "${keyPrefix}_d$cIdx"
                                )
                            }
                        }
                    }
                }
            }
        }

        is PathwayHtmlSanitizer.Block.TableBlock -> {
            // Expand colSpan/rowSpan into an aligned matrix so spanned rows never shift columns left.
            val grid = remember(block) { expandTableGrid(block.rows) }
            val hScroll = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(hScroll)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                    .clip(RoundedCornerShape(8.dp))
            ) {
                Column {
                    grid.forEachIndexed { rIdx, rowSlots ->
                        Row(
                            modifier = Modifier.background(
                                if (rIdx == 0) MaterialTheme.colorScheme.surfaceContainerHigh
                                else MaterialTheme.colorScheme.surface
                            )
                        ) {
                            rowSlots.forEachIndexed { cIdx, slot ->
                                Box(
                                    modifier = Modifier
                                        .widthIn(min = 140.dp, max = 280.dp)
                                        .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    if (slot != null && slot.isOrigin) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            slot.cell.children.forEachIndexed { bIdx, child ->
                                                RenderBlock(
                                                    block = child,
                                                    variables = variables,
                                                    onLinkClick = onLinkClick,
                                                    baseTextStyle = if (rIdx == 0) {
                                                        baseTextStyle.copy(fontWeight = FontWeight.SemiBold)
                                                    } else {
                                                        MaterialTheme.typography.bodySmall
                                                    },
                                                    keyPrefix = "${keyPrefix}_t${rIdx}_${cIdx}_$bIdx"
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        is PathwayHtmlSanitizer.Block.BlockQuote -> {
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
                )
                Spacer(Modifier.width(10.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    block.children.forEachIndexed { cIdx, child ->
                        RenderBlock(
                            block = child,
                            variables = variables,
                            onLinkClick = onLinkClick,
                            baseTextStyle = baseTextStyle.copy(fontStyle = FontStyle.Italic),
                            keyPrefix = "${keyPrefix}_q$cIdx"
                        )
                    }
                }
            }
        }
    }
}

private class GridSlot(val cell: PathwayHtmlSanitizer.TableCell, val isOrigin: Boolean)

private fun expandTableGrid(rows: List<PathwayHtmlSanitizer.TableRow>): List<List<GridSlot?>> {
    val grid = mutableListOf<MutableList<GridSlot?>>()
    fun ensureRow(r: Int) {
        while (grid.size <= r) grid.add(mutableListOf())
    }
    fun ensureCol(r: Int, c: Int) {
        ensureRow(r)
        while (grid[r].size <= c) grid[r].add(null)
    }
    rows.forEachIndexed { rIdx, row ->
        ensureRow(rIdx)
        var col = 0
        for (cell in row.cells) {
            while (col < grid[rIdx].size && grid[rIdx][col] != null) col++
            val rs = cell.rowSpan.coerceAtLeast(1)
            val cs = cell.colSpan.coerceAtLeast(1)
            for (dr in 0 until rs) {
                for (dc in 0 until cs) {
                    ensureCol(rIdx + dr, col + dc)
                    grid[rIdx + dr][col + dc] = GridSlot(cell, isOrigin = (dr == 0 && dc == 0))
                }
            }
            col += cs
        }
    }
    val maxCols = grid.maxOfOrNull { it.size } ?: 0
    grid.forEach { row -> while (row.size < maxCols) row.add(null) }
    return grid
}

@Composable
private fun buildStyledAnnotatedString(
    inlines: List<PathwayHtmlSanitizer.Inline>,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    linkColor: Color,
    popupColor: Color,
    highlightColor: Color
): AnnotatedString {
    val currentOnLinkClick by rememberUpdatedState(onLinkClick)
    return remember(inlines, variables, linkColor, popupColor, highlightColor) {
        buildAnnotatedString {
            appendInlines(this, inlines, variables, { ref -> currentOnLinkClick(ref) }, linkColor, popupColor, highlightColor)
        }
    }
}

private fun appendInlines(
    builder: AnnotatedString.Builder,
    inlines: List<PathwayHtmlSanitizer.Inline>,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    linkColor: Color,
    popupColor: Color,
    highlightColor: Color
) {
    var atLineStart = true
    for (inline in inlines) {
        when (inline) {
            is PathwayHtmlSanitizer.Inline.Text -> {
                val rawResolved = PathwayExpressionEngine.interpolateVariables(inline.text, variables, unsetFallback = "—")
                val resolved = if (atLineStart) rawResolved.trimStart(' ') else rawResolved
                if (resolved.isNotEmpty()) {
                    builder.withStyle(inline.style.toSpanStyle(highlightColor)) {
                        append(resolved)
                    }
                    atLineStart = resolved.endsWith('\n')
                }
            }
            is PathwayHtmlSanitizer.Inline.Mention -> {
                val value = variables[inline.variableName]?.asDisplayString() ?: "—"
                builder.withStyle(
                    inline.style.toSpanStyle(highlightColor).copy(fontWeight = FontWeight.SemiBold)
                ) {
                    append(value)
                }
                atLineStart = value.endsWith('\n')
            }
            is PathwayHtmlSanitizer.Inline.Link -> {
                val color = if (inline.reference.isPopup) popupColor else linkColor
                val linkStyle = TextLinkStyles(
                    style = SpanStyle(
                        color = color,
                        textDecoration = TextDecoration.Underline,
                        fontWeight = if (inline.style.bold) FontWeight.Bold else FontWeight.Medium
                    )
                )
                val tag = "ref:${inline.reference.resourceId.orEmpty()}:${inline.reference.href}"
                builder.withLink(
                    LinkAnnotation.Clickable(
                        tag = tag,
                        styles = linkStyle,
                        linkInteractionListener = { onLinkClick(inline.reference) }
                    )
                ) {
                    appendInlines(this, inline.inlines, variables, onLinkClick, linkColor, popupColor, highlightColor)
                }
                atLineStart = false
            }
            PathwayHtmlSanitizer.Inline.LineBreak -> {
                builder.append('\n')
                atLineStart = true
            }
        }
    }
}

private fun PathwayHtmlSanitizer.TextStyle.toSpanStyle(highlightColor: Color): SpanStyle {
    return SpanStyle(
        fontWeight = if (bold) FontWeight.Bold else null,
        fontStyle = if (italic) FontStyle.Italic else null,
        textDecoration = if (underline) TextDecoration.Underline else null,
        fontSize = if (superscript || subscript) 11.sp else TextUnit.Unspecified,
        baselineShift = when {
            superscript -> BaselineShift.Superscript
            subscript -> BaselineShift.Subscript
            else -> null
        },
        background = if (highlight) highlightColor else Color.Unspecified
    )
}
