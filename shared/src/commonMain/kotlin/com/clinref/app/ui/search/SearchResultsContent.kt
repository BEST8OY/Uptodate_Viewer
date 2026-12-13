package com.clinref.app.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
import com.clinref.app.ui.adaptive.CenteredReadableContainer
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.rememberContentBottomPadding
import com.clinref.app.ui.common.ClinRefEmptyState
import com.clinref.app.ui.common.ClinRefErrorState

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SearchResultsContent(
    searchResults: List<SearchResult>,
    selectedAudience: Audience,
    isSearchLoading: Boolean,
    searchError: String?,
    onAudienceChanged: (Audience) -> Unit,
    onTopicSelected: (String) -> Unit,
    onGraphicSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    searchNotice: String? = null,
    selectedSearchMode: SearchViewModel.SearchMode = SearchViewModel.SearchMode.TOPICS,
    isFullTextAvailable: Boolean = false,
    onSearchModeChanged: (SearchViewModel.SearchMode) -> Unit = {},
    onTopicSectionSelected: (String, String?) -> Unit = { topicId, _ -> onTopicSelected(topicId) }
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val bottomInsetPadding = rememberContentBottomPadding(16.dp)

    CenteredReadableContainer(modifier = modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp, bottom = bottomInsetPadding),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isFullTextAvailable) {
                        val modes = SearchViewModel.SearchMode.entries
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            modes.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    selected = selectedSearchMode == mode,
                                    onClick = { onSearchModeChanged(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Text(
                                        text = mode.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Audience.entries.forEach { audience ->
                            FilterChip(
                                selected = selectedAudience == audience,
                                onClick = { onAudienceChanged(audience) },
                                label = { Text(audience.label) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                            )
                        }
                    }
                }
            }

            if (searchError != null) {
                item {
                    ClinRefErrorState(
                        message = searchError,
                        scrollable = false,
                        fillViewport = false,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (searchResults.isEmpty() && searchError == null && !isSearchLoading) {
                item {
                    ClinRefEmptyState(
                        icon = Icons.Default.SearchOff,
                        title = "No results found" +
                            if (selectedAudience != Audience.ALL) " for ${selectedAudience.label}" else "",
                        titleStyle = MaterialTheme.typography.bodyLarge,
                        scrollable = false,
                        fillViewport = false,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (isSearchLoading) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                    }
                }
            }

            if (searchResults.isNotEmpty()) {
                if (!searchNotice.isNullOrBlank()) {
                    item {
                        Text(
                            text = searchNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 2.dp)
                        )
                    }
                }
                item {
                    Text(
                        text = "${searchResults.size} result${if (searchResults.size != 1) "s" else ""} found",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                itemsIndexed(
                    items = searchResults,
                    key = { idx, result ->
                        when (result) {
                            is SearchResult.Topic -> "t_${result.topicId}_${result.sectionId.orEmpty()}_$idx"
                            is SearchResult.Graphic -> "g_${result.graphicId}_$idx"
                        }
                    }
                ) { idx, result ->
                    val overlineText = when (result) {
                        is SearchResult.Topic -> result.sectionTitle
                        is SearchResult.Graphic -> buildString {
                            append(if (result.subtype == "graphic_table") "Table" else "Graphic")
                            if (!result.parentTopicTitle.isNullOrBlank()) {
                                append(" • ")
                                append(result.parentTopicTitle)
                            }
                        }
                    }
                    val snippetText = when (result) {
                        is SearchResult.Topic -> result.snippet
                        is SearchResult.Graphic -> result.snippet
                    }
                    val showLeadingBadge = selectedSearchMode == SearchViewModel.SearchMode.FULL_TEXT ||
                        result is SearchResult.Graphic ||
                        overlineText != null
                    val highlightColor = MaterialTheme.colorScheme.primary
                    val formattedSnippet = remember(snippetText, highlightColor) {
                        snippetText?.let { buildHighlightedSnippet(it, highlightColor) }
                    }
                    SegmentedListItem(
                        onClick = {
                            when (result) {
                                is SearchResult.Topic -> onTopicSectionSelected(result.topicId, result.sectionId)
                                is SearchResult.Graphic -> onGraphicSelected(result.graphicId)
                            }
                        },
                        shapes = ListItemDefaults.segmentedShapes(index = idx, count = searchResults.size),
                        modifier = Modifier
                            .padding(horizontal = adaptiveInfo.horizontalMargin)
                            .pointerHoverIcon(PointerIcon.Hand),
                        leadingContent = if (showLeadingBadge) {
                            { SearchResultTypeBadge(result = result) }
                        } else null,
                        overlineContent = overlineText?.let { label ->
                            {
                                Text(
                                    text = label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        },
                        content = { Text(result.title) },
                        supportingContent = formattedSnippet?.let { snip ->
                            {
                                Text(
                                    text = snip,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultTypeBadge(
    result: SearchResult,
    modifier: Modifier = Modifier
) {
    val (icon, tint) = when (result) {
        is SearchResult.Topic -> Icons.AutoMirrored.Filled.Article to MaterialTheme.colorScheme.primary
        is SearchResult.Graphic -> when (result.subtype) {
            "graphic_table" -> Icons.Default.TableChart to MaterialTheme.colorScheme.primary
            "graphic_algorithm" -> Icons.Default.AccountTree to MaterialTheme.colorScheme.tertiary
            "graphic_diagnosticimage", "graphic_picture", "graphic_figure" ->
                Icons.Default.Image to MaterialTheme.colorScheme.secondary
            "graphic_movie" -> Icons.Default.PlayCircle to MaterialTheme.colorScheme.error
            "graphic_waveform" -> Icons.AutoMirrored.Filled.ShowChart to MaterialTheme.colorScheme.primary
            else -> Icons.Default.Description to MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    Box(
        modifier = modifier
            .size(36.dp)
            .clip(MaterialTheme.shapes.small)
            .background(tint.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
    }
}

private const val SNIPPET_HL_START = '\u0001'
private const val SNIPPET_HL_END = '\u0002'

internal fun buildHighlightedSnippet(raw: String, highlightColor: Color): AnnotatedString {
    if (!raw.contains(SNIPPET_HL_START)) {
        return AnnotatedString(raw.replace(SNIPPET_HL_END.toString(), ""))
    }
    return buildAnnotatedString {
        var idx = 0
        while (idx < raw.length) {
            val start = raw.indexOf(SNIPPET_HL_START, idx)
            if (start == -1) {
                append(raw.substring(idx).replace(SNIPPET_HL_END.toString(), ""))
                break
            }
            if (start > idx) {
                append(raw.substring(idx, start).replace(SNIPPET_HL_END.toString(), ""))
            }
            val end = raw.indexOf(SNIPPET_HL_END, start + 1)
            if (end == -1) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = highlightColor)) {
                    append(raw.substring(start + 1))
                }
                break
            }
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = highlightColor)) {
                append(raw.substring(start + 1, end))
            }
            idx = end + 1
        }
    }
}
