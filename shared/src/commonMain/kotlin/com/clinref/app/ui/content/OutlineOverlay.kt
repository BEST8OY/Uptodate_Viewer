package com.clinref.app.ui.content

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import com.clinref.app.ui.icons.ClinRefIcons
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.common.ClinRefAdaptiveSheet
import com.clinref.app.ui.common.ClinRefEmptyState
import com.clinref.app.ui.common.nonBouncyExitSpring

private enum class OverviewTab(val fullLabel: String, val compactLabel: String) {
    OUTLINE("Outline", "Outline"),
    GRAPHICS("Graphics", "Graphics"),
    RELATED("Related Topics", "Related");

    fun label(isCompact: Boolean): String = if (isCompact) compactLabel else fullLabel
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun OutlineOverlay(
    outlineSections: List<OutlineSection>,
    activeSectionId: String?,
    onSectionClick: (OutlineSection) -> Unit,
    onDismiss: () -> Unit,
    onSemanticJump: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val allSections = remember(outlineSections) {
        outlineSections.filter { it.sectionType == SectionType.TOPIC }.distinctBy { it.id }
    }
    val allGraphics = remember(outlineSections) {
        outlineSections.filter { it.sectionType == SectionType.GRAPHIC }.distinctBy { it.id }
    }
    val allRelated = remember(outlineSections) {
        outlineSections.filter { it.sectionType == SectionType.RELATED }.distinctBy { it.id }
    }

    val summarySection = remember(allSections) {
        allSections.firstOrNull { sec ->
            val t = sec.title.trim().lowercase()
            t == "summary" ||
                t.startsWith("summary and recommendations") ||
                t.startsWith("summary & recommendations")
        }
    }

    val summaryIndex = remember(allSections, summarySection) {
        summarySection?.let { allSections.indexOf(it) } ?: -1
    }

    val defaultTab = remember(outlineSections) {
        when {
            allSections.isNotEmpty() -> OverviewTab.OUTLINE
            allGraphics.isNotEmpty() -> OverviewTab.GRAPHICS
            else -> OverviewTab.RELATED
        }
    }

    var selectedTab by rememberSaveable(outlineSections) { mutableStateOf(defaultTab) }
    val searchFieldState = rememberTextFieldState()
    val searchQuery by remember(searchFieldState) { derivedStateOf { searchFieldState.text.toString() } }
    val focusManager = LocalFocusManager.current
    var selectedGraphicSubtype by rememberSaveable(outlineSections) { mutableStateOf<String?>(null) }
    val outlineListState = rememberLazyListState()
    val graphicsListState = rememberLazyListState()
    val relatedListState = rememberLazyListState()

    val graphicSubtypes = remember(allGraphics) {
        val present = allGraphics.map { it.graphicSubtype }.distinct().filter { it.isNotBlank() }
        if (present.size > 1) {
            listOf(null) + present
        } else emptyList()
    }

    val effectiveGraphicSubtype = if (selectedGraphicSubtype in graphicSubtypes) selectedGraphicSubtype else null

    val subtypeCounts = remember(allGraphics) {
        allGraphics.groupingBy { it.graphicSubtype }.eachCount()
    }

    val filteredSections = remember(allSections, searchQuery) {
        if (searchQuery.isBlank()) allSections
        else allSections.filter { it.title.contains(searchQuery, ignoreCase = true) }
    }

    val filteredGraphics = remember(allGraphics, searchQuery, effectiveGraphicSubtype) {
        allGraphics.filter { item ->
            val matchesSubtype = effectiveGraphicSubtype == null || item.graphicSubtype == effectiveGraphicSubtype
            val matchesQuery = searchQuery.isBlank() ||
                item.title.contains(searchQuery, ignoreCase = true) ||
                item.graphicLabel.contains(searchQuery, ignoreCase = true)
            matchesSubtype && matchesQuery
        }
    }

    val filteredRelated = remember(allRelated, searchQuery) {
        if (searchQuery.isBlank()) allRelated
        else allRelated.filter { it.title.contains(searchQuery, ignoreCase = true) }
    }

    ClinRefAdaptiveSheet(
        onDismiss = onDismiss,
        modifier = modifier,
        heightFraction = 0.88f,
        title = "Topic Outline",
        maxWidth = AdaptiveTokens.MaxSheetWideWidth,
        showDivider = false
    ) { dismiss, bottomInset ->
        val adaptiveInfo = LocalWindowAdaptiveInfo.current
        val sheetHorizontalMargin = adaptiveInfo.horizontalMargin
        fun selectItem(section: OutlineSection, shouldDismiss: Boolean) {
            focusManager.clearFocus()
            onSectionClick(section)
            if (shouldDismiss) dismiss()
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            // Instant Search Field
            val motionScheme = MaterialTheme.motionScheme
            TextField(
                state = searchFieldState,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyMedium,
                placeholder = {
                    Text(
                        text = when (selectedTab) {
                            OverviewTab.OUTLINE -> "Filter sections..."
                            OverviewTab.GRAPHICS -> "Filter tables, figures, algorithms..."
                            OverviewTab.RELATED -> "Filter related topics..."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = ClinRefIcons.Filled.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                trailingIcon = {
                    AnimatedVisibility(
                        visible = searchFieldState.text.isNotEmpty(),
                        enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.defaultSpatialSpec()),
                        exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(nonBouncyExitSpring())
                    ) {
                        IconButton(onClick = { searchFieldState.clearText() }) {
                            Icon(
                                imageVector = ClinRefIcons.Filled.Clear,
                                contentDescription = "Clear search",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = {
                    focusManager.clearFocus()
                    val q = searchFieldState.text.toString().trim()
                    if (selectedTab == OverviewTab.OUTLINE && q.length >= 3 && onSemanticJump != null) {
                        onSemanticJump(q)
                    }
                },
                shape = SearchBarDefaults.inputFieldShape,
                colors = TextFieldDefaults.tonalColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = sheetHorizontalMargin, vertical = 6.dp)
            )

            AnimatedVisibility(
                visible = selectedTab == OverviewTab.OUTLINE &&
                    searchFieldState.text.toString().trim().length >= 3 &&
                    onSemanticJump != null
            ) {
                FilterChip(
                    selected = false,
                    onClick = {
                        focusManager.clearFocus()
                        onSemanticJump?.invoke(searchFieldState.text.toString().trim())
                    },
                    label = { Text("Jump to best matching section") },
                    leadingIcon = {
                        Icon(
                            imageVector = ClinRefIcons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize)
                        )
                    },
                    modifier = Modifier.padding(horizontal = sheetHorizontalMargin, vertical = 2.dp)
                )
            }

            // Segmented Pill Navigation Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = sheetHorizontalMargin, vertical = 6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(3.dp)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                OverviewTab.entries.forEach { tab ->
                    val count = when (tab) {
                        OverviewTab.OUTLINE -> allSections.size
                        OverviewTab.GRAPHICS -> allGraphics.size
                        OverviewTab.RELATED -> allRelated.size
                    }
                    val isSelected = selectedTab == tab
                    Surface(
                        onClick = {
                            selectedTab = tab
                            searchFieldState.clearText()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .semantics {
                                role = Role.Tab
                                selected = isSelected
                            },
                        shape = CircleShape,
                        color = if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        tonalElevation = if (isSelected) 2.dp else 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = tab.label(adaptiveInfo.isCompact),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (count > 0) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHighest
                                    }
                                ) {
                                    Text(
                                        text = count.toString(),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Subtype filter pills for Graphics tab
            if (selectedTab == OverviewTab.GRAPHICS && graphicSubtypes.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = sheetHorizontalMargin, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(graphicSubtypes) { subtype ->
                        val label = when (subtype) {
                            null -> "All"
                            "graphic_table" -> "Tables"
                            "graphic_algorithm" -> "Algorithms"
                            "graphic_figure" -> "Figures"
                            "graphic_picture" -> "Pictures"
                            "graphic_diagnosticimage" -> "Images"
                            "graphic_waveform" -> "Waveforms"
                            "graphic_movie" -> "Videos"
                            else -> subtype.removePrefix("graphic_").replaceFirstChar { it.uppercase() }
                        }
                        val count = if (subtype == null) allGraphics.size else subtypeCounts[subtype] ?: 0
                        val isSelected = effectiveGraphicSubtype == subtype

                        FilterChip(
                            selected = isSelected,
                            onClick = { selectedGraphicSubtype = subtype },
                            label = {
                                Text(
                                    text = "$label ($count)",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            shape = CircleShape,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Body List per selected tab
            when (selectedTab) {
                OverviewTab.OUTLINE -> {
                    if (filteredSections.isEmpty()) {
                        OverviewEmptyState(
                            icon = if (searchQuery.isNotBlank()) ClinRefIcons.Filled.SearchOff else ClinRefIcons.Filled.FolderOpen,
                            title = if (searchQuery.isNotBlank()) "No matching sections" else "No outline available",
                            subtitle = if (searchQuery.isNotBlank()) "Try another keyword" else "This document has no section outline"
                        )
                    } else {
                        LazyColumn(
                            state = outlineListState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sheetHorizontalMargin),
                            contentPadding = PaddingValues(bottom = 16.dp + bottomInset),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (searchQuery.isBlank() && summarySection != null && summaryIndex > 0) {
                                item(key = "shortcut_summary_and_recommendations") {
                                    SummaryQuickJumpCard(
                                        title = summarySection.title,
                                        isActive = summarySection.id == activeSectionId,
                                        onClick = { selectItem(summarySection, shouldDismiss = true) }
                                    )
                                }
                            }

                            items(
                                items = filteredSections,
                                key = { "sec_${it.id}" }
                            ) { section ->
                                OutlineSectionItem(
                                    section = section,
                                    isActive = section.id == activeSectionId,
                                    onClick = { selectItem(section, shouldDismiss = true) }
                                )
                            }
                        }
                    }
                }

                OverviewTab.GRAPHICS -> {
                    if (filteredGraphics.isEmpty()) {
                        OverviewEmptyState(
                            icon = if (searchQuery.isNotBlank()) ClinRefIcons.Filled.SearchOff else ClinRefIcons.Filled.FolderOpen,
                            title = if (searchQuery.isNotBlank()) "No matching graphics" else "No graphics available",
                            subtitle = if (searchQuery.isNotBlank()) "Try clearing your filter" else "This topic contains no tables or figures"
                        )
                    } else {
                        LazyColumn(
                            state = graphicsListState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sheetHorizontalMargin),
                            contentPadding = PaddingValues(bottom = 16.dp + bottomInset),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(
                                items = filteredGraphics,
                                key = { "graphic_${it.id}" }
                            ) { graphic ->
                                GraphicOverviewItem(
                                    graphic = graphic,
                                    onClick = {
                                        // Keep OutlineOverlay open beneath GraphicSheet so closing the graphic
                                        // preserves the user's tab, subtype filter, search query, and scroll position.
                                        selectItem(graphic, shouldDismiss = false)
                                    }
                                )
                            }
                        }
                    }
                }

                OverviewTab.RELATED -> {
                    if (filteredRelated.isEmpty()) {
                        OverviewEmptyState(
                            icon = if (searchQuery.isNotBlank()) ClinRefIcons.Filled.SearchOff else ClinRefIcons.Filled.FolderOpen,
                            title = if (searchQuery.isNotBlank()) "No matching topics" else "No related topics",
                            subtitle = if (searchQuery.isNotBlank()) "Try another search term" else "No related topics are indexed for this entry"
                        )
                    } else {
                        LazyColumn(
                            state = relatedListState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sheetHorizontalMargin),
                            contentPadding = PaddingValues(bottom = 16.dp + bottomInset),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(
                                items = filteredRelated,
                                key = { "rel_${it.id}" }
                            ) { topic ->
                                RelatedTopicItem(
                                    topic = topic,
                                    onClick = { selectItem(topic, shouldDismiss = true) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryQuickJumpCard(
    title: String,
    isActive: Boolean,
    onClick: () -> Unit
) {
    OutlinedCard(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .pointerHoverIcon(PointerIcon.Hand)
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            overlineContent = {
                Text(
                    text = "QUICK JUMP",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
                )
            },
            leadingContent = {
                Icon(
                    imageVector = ClinRefIcons.AutoMirrored.Filled.Article,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            trailingContent = {
                Icon(
                    imageVector = ClinRefIcons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = "Jump to summary",
                    tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            content = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        )
    }
}

@Composable
private fun OutlineSectionItem(
    section: OutlineSection,
    isActive: Boolean,
    onClick: () -> Unit
) {
    val isRoot = section.depth == 0

    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        } else {
            if (isRoot) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent
        },
        modifier = Modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = (12 + section.depth * 14).dp,
                    end = 12.dp,
                    top = if (isRoot) 10.dp else 7.dp,
                    bottom = if (isRoot) 10.dp else 7.dp
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isActive) {
                Box(
                    modifier = Modifier
                        .size(width = 3.5.dp, height = 18.dp)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(modifier = Modifier.width(8.dp))
            } else if (!isRoot) {
                Box(
                    modifier = Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                Spacer(modifier = Modifier.width(10.dp))
            }

            Text(
                text = section.title,
                style = if (isRoot) {
                    MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = if (isActive) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else if (isRoot) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun GraphicOverviewItem(
    graphic: OutlineSection,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GraphicSubtypeBadge(subtype = graphic.graphicSubtype)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                if (graphic.graphicLabel.isNotBlank()) {
                    Text(
                        text = graphic.graphicLabel.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                }
                Text(
                    text = graphic.cleanGraphicTitle(),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = ClinRefIcons.AutoMirrored.Filled.OpenInNew,
                contentDescription = "Open graphic",
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun RelatedTopicItem(
    topic: OutlineSection,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = ClinRefIcons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = topic.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = ClinRefIcons.AutoMirrored.Filled.Article,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun GraphicSubtypeBadge(
    subtype: String,
    modifier: Modifier = Modifier
) {
    val (icon, tint) = when (subtype) {
        "graphic_table" -> ClinRefIcons.Filled.TableChart to MaterialTheme.colorScheme.primary
        "graphic_algorithm" -> ClinRefIcons.Filled.AccountTree to MaterialTheme.colorScheme.tertiary
        "graphic_diagnosticimage", "graphic_picture", "graphic_figure" -> ClinRefIcons.Filled.Image to MaterialTheme.colorScheme.secondary
        "graphic_movie" -> ClinRefIcons.Filled.PlayCircle to MaterialTheme.colorScheme.error
        "graphic_waveform" -> ClinRefIcons.AutoMirrored.Filled.ShowChart to MaterialTheme.colorScheme.primary
        else -> ClinRefIcons.Filled.Description to MaterialTheme.colorScheme.onSurfaceVariant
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

@Composable
private fun OverviewEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier
) {
    ClinRefEmptyState(
        icon = icon,
        title = title,
        subtitle = subtitle,
        useBadge = true,
        badgeSize = 56.dp,
        badgeContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        badgeContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        titleStyle = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        titleColor = MaterialTheme.colorScheme.onSurface,
        contentPadding = PaddingValues(vertical = 48.dp, horizontal = 24.dp),
        modifier = modifier
    )
}

private fun OutlineSection.cleanGraphicTitle(): String {
    if (graphicLabel.isNotBlank()) {
        val prefixWithDash = "$graphicLabel - "
        if (title.startsWith(prefixWithDash, ignoreCase = true)) {
            return title.substring(prefixWithDash.length).trim()
        }
        val prefixWithColon = "$graphicLabel: "
        if (title.startsWith(prefixWithColon, ignoreCase = true)) {
            return title.substring(prefixWithColon.length).trim()
        }
    }
    return title
}
