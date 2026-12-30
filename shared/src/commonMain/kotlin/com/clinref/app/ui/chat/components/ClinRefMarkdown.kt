package com.clinref.app.ui.chat.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownBlockQuote
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownHeader
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownColors
import com.mikepenz.markdown.model.MarkdownDimens
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.rememberMarkdownState
import org.intellij.markdown.MarkdownTokenTypes

/**
 * Clinical Markdown renderer tuned for ClinRef's point-of-care synthesis structure:
 * - Stabilizes partial tokens while [isStreaming] is true.
 * - Retains previous parsed AST across streaming updates (zero blank-frame flashes).
 */
@Composable
fun ClinRefMarkdownContent(
    content: String,
    isStreaming: Boolean,
    modifier: Modifier = Modifier
) {
    if (content.isBlank()) return

    val renderedContent = remember(content, isStreaming) {
        if (isStreaming) StreamingMarkdownStabilizer.stabilize(content) else content
    }

    val markdownState = rememberMarkdownState(
        content = renderedContent,
        retainState = true,
        immediate = !isStreaming
    )

    val ambientDirection = LocalLayoutDirection.current
    val resolvedDirection = remember(renderedContent, ambientDirection) {
        detectMarkdownDirection(renderedContent) ?: ambientDirection
    }
    val isRtl = resolvedDirection == LayoutDirection.Rtl

    // Scope LocalLayoutDirection to this Markdown block only so outer chat chrome
    // (bubble side, action buttons, ClinicalReferencesSection) keeps the app's direction.
    CompositionLocalProvider(LocalLayoutDirection provides resolvedDirection) {
        Markdown(
            markdownState = markdownState,
            modifier = modifier.fillMaxWidth(),
            colors = rememberClinrefMarkdownColors(),
            typography = rememberClinrefMarkdownTypography(isRtl = isRtl),
            dimens = rememberClinrefMarkdownDimens(),
            components = rememberClinrefMarkdownComponents(parentIsRtl = isRtl)
        )
    }
}

@Composable
fun rememberClinrefMarkdownColors(): MarkdownColors {
    val scheme = MaterialTheme.colorScheme
    return markdownColor(
        text = scheme.onSurface,
        codeBackground = scheme.surfaceContainerHighest,
        inlineCodeBackground = scheme.surfaceContainerHighest,
        dividerColor = scheme.outlineVariant.copy(alpha = 0.5f),
        tableBackground = Color.Transparent
    )
}

@Composable
fun rememberClinrefMarkdownDimens(): MarkdownDimens = markdownDimens(
    blockQuoteThickness = 0.dp, // Drawn cleanly by our custom clinical callout container
    codeBackgroundCornerSize = 6.dp,
    tableCellPadding = 10.dp,
    tableCellWidth = MarkdownTableCellWidth,
    tableCornerSize = 12.dp
)

@Composable
fun rememberClinrefMarkdownTypography(isRtl: Boolean = false): MarkdownTypography {
    val t = MaterialTheme.typography
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val proseDirection = if (isRtl) TextDirection.Rtl else TextDirection.Ltr
    return markdownTypography(
        h1 = t.titleLarge.copy(fontWeight = FontWeight.Bold, textDirection = proseDirection),
        h2 = t.titleMedium.copy(fontWeight = FontWeight.Bold, textDirection = proseDirection),
        // Primary clinical subheading used by SystemPrompt (### Subheading)
        h3 = t.titleMedium.copy(fontWeight = FontWeight.SemiBold, textDirection = proseDirection),
        h4 = t.titleSmall.copy(fontWeight = FontWeight.SemiBold, textDirection = proseDirection),
        h5 = t.labelLarge.copy(fontWeight = FontWeight.SemiBold, textDirection = proseDirection),
        h6 = t.labelMedium.copy(fontWeight = FontWeight.SemiBold, textDirection = proseDirection),
        paragraph = t.bodyLarge.copy(textDirection = proseDirection),
        text = t.bodyLarge.copy(textDirection = proseDirection),
        bullet = t.bodyLarge.copy(textDirection = proseDirection),
        ordered = t.bodyLarge.copy(textDirection = proseDirection),
        list = t.bodyLarge.copy(textDirection = proseDirection),
        quote = t.bodyMedium.copy(
            // Avoid synthetic faux-italic slant on cursive Arabic/Persian glyphs.
            fontStyle = if (isRtl) FontStyle.Normal else FontStyle.Italic,
            color = onSurfaceVariant,
            textDirection = proseDirection
        ),
        code = t.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr),
        inlineCode = t.bodySmall.copy(fontFamily = FontFamily.Monospace),
        table = t.bodySmall.copy(textDirection = proseDirection),
        alertTitle = t.titleSmall.copy(fontWeight = FontWeight.Bold, textDirection = proseDirection)
    )
}

@Composable
fun rememberClinrefMarkdownComponents(parentIsRtl: Boolean = false): MarkdownComponents {
    val shapes = MaterialTheme.shapes
    val containerLow = MaterialTheme.colorScheme.surfaceContainerLow
    val accentColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
    return remember(shapes, containerLow, accentColor, parentIsRtl) {
        val headingComponent: (
            (com.mikepenz.markdown.model.MarkdownTypography) -> androidx.compose.ui.text.TextStyle,
            org.intellij.markdown.IElementType
        ) -> com.mikepenz.markdown.compose.components.MarkdownComponent = { styleSelector, childType ->
            { model ->
                val blockDirection = resolveMarkdownBlockTextDirection(
                    content = model.content,
                    startIndex = model.node.startOffset,
                    endIndex = model.node.endOffset,
                    parentIsRtl = parentIsRtl
                )
                MarkdownHeader(
                    content = model.content,
                    node = model.node,
                    style = styleSelector(model.typography).copy(textDirection = blockDirection),
                    contentChildType = childType
                )
            }
        }

        markdownComponents(
            table = { model ->
                ClinRefMarkdownTable(model = model)
            },
            paragraph = { model ->
                val blockDirection = resolveMarkdownBlockTextDirection(
                    content = model.content,
                    startIndex = model.node.startOffset,
                    endIndex = model.node.endOffset,
                    parentIsRtl = parentIsRtl
                )
                MarkdownParagraph(
                    content = model.content,
                    node = model.node,
                    style = model.typography.paragraph.copy(textDirection = blockDirection)
                )
            },
            heading1 = headingComponent({ it.h1 }, MarkdownTokenTypes.ATX_CONTENT),
            heading2 = headingComponent({ it.h2 }, MarkdownTokenTypes.ATX_CONTENT),
            heading3 = headingComponent({ it.h3 }, MarkdownTokenTypes.ATX_CONTENT),
            heading4 = headingComponent({ it.h4 }, MarkdownTokenTypes.ATX_CONTENT),
            heading5 = headingComponent({ it.h5 }, MarkdownTokenTypes.ATX_CONTENT),
            heading6 = headingComponent({ it.h6 }, MarkdownTokenTypes.ATX_CONTENT),
            setextHeading1 = headingComponent({ it.h1 }, MarkdownTokenTypes.SETEXT_CONTENT),
            setextHeading2 = headingComponent({ it.h2 }, MarkdownTokenTypes.SETEXT_CONTENT),
            codeFence = { model ->
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    MarkdownCodeFence(
                        content = model.content,
                        node = model.node,
                        style = model.typography.code.copy(textDirection = TextDirection.Ltr)
                    )
                }
            },
            codeBlock = { model ->
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    MarkdownCodeBlock(
                        content = model.content,
                        node = model.node,
                        style = model.typography.code.copy(textDirection = TextDirection.Ltr)
                    )
                }
            },
            blockQuote = { model ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(shapes.small)
                        .background(containerLow)
                        .drawBehind {
                            val strokePx = 3.dp.toPx()
                            val x = if (layoutDirection == LayoutDirection.Rtl) {
                                size.width - strokePx / 2f
                            } else {
                                strokePx / 2f
                            }
                            drawLine(
                                color = accentColor,
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = strokePx
                            )
                        }
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
                ) {
                    MarkdownBlockQuote(
                        content = model.content,
                        node = model.node,
                        style = model.typography.quote
                    )
                }
            }
        )
    }
}
