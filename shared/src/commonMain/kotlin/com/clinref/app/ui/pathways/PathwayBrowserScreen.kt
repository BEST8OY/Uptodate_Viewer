package com.clinref.app.ui.pathways

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import com.clinref.app.ui.adaptive.BottomSafeInsetsExcludingIme
import com.clinref.app.ui.adaptive.CenteredReadableContainer
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.adaptive.rememberContentBottomPadding
import com.clinref.app.ui.common.AdaptiveTopAppBar
import com.clinref.app.ui.common.ClinRefEmptyState
import com.clinref.app.ui.common.ClinRefErrorState
import com.clinref.app.ui.common.bindReselectScrollToTop
import com.clinref.app.ui.common.nonBouncyExitSpring
import com.clinref.app.ui.icons.ClinRefIcons
import com.clinref.app.ui.navigation.PathwaysRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PathwayBrowserScreen(
    onPathwaySelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    reselectEvents: Flow<NavKey> = emptyFlow(),
    viewModel: PathwayBrowserViewModel = koinViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val searchFieldState = rememberTextFieldState(initialText = uiState.searchQuery)
    LaunchedEffect(searchFieldState) {
        snapshotFlow { searchFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { viewModel.onSearchQueryChanged(it) }
    }
    LaunchedEffect(uiState.searchQuery) {
        if (uiState.searchQuery != searchFieldState.text.toString()) {
            searchFieldState.setTextAndPlaceCursorAtEnd(uiState.searchQuery)
        }
    }

    val accordionListState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    val activeListState = if (uiState.searchQuery.isNotBlank()) searchListState else accordionListState
    activeListState.bindReselectScrollToTop(reselectEvents, PathwaysRoute)
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val topAppBarScrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val uniquePathwayCount = remember(uiState.specialties) {
        uiState.specialties.flatMap { it.pathways }.map { it.pathwayId }.toSet().size
    }
    val bottomPadding = rememberContentBottomPadding(extra = 24.dp)
    val listPadding = PaddingValues(
        start = adaptiveInfo.horizontalMargin,
        end = adaptiveInfo.horizontalMargin,
        top = 4.dp,
        bottom = bottomPadding
    )

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(topAppBarScrollBehavior.nestedScrollConnection)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (searchFieldState.text.isNotEmpty()) {
                        searchFieldState.clearText()
                        true
                    } else {
                        focusManager.clearFocus()
                        false
                    }
                } else false
            },
        contentWindowInsets = BottomSafeInsetsExcludingIme,
        topBar = {
            AdaptiveTopAppBar(
                title = {
                    Text(
                        text = "Pathways",
                        style = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold),
                        maxLines = if (adaptiveInfo.isCompactHeight) 1 else 2
                    )
                },
                subtitle = if (uiState.specialties.isNotEmpty()) {
                    {
                        Text(
                            text = "$uniquePathwayCount pathway${if (uniquePathwayCount == 1) "" else "s"} · ${uiState.specialties.size} specialt${if (uiState.specialties.size == 1) "y" else "ies"}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else null,
                windowInsets = TopAndHorizontalSafeInsets,
                scrollBehavior = topAppBarScrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
        ) {
            when {
                uiState.isLoading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                    }
                }
                !uiState.isAvailable -> {
                    ClinRefEmptyState(
                        icon = ClinRefIcons.Filled.AccountTree,
                        title = "Pathways database not found",
                        subtitle = "Place utdpathways.db alongside your UpToDate databases to browse interactive clinical pathways."
                    )
                }
                uiState.error != null -> {
                    ClinRefErrorState(
                        message = uiState.error ?: "Failed to load pathways",
                        onRetry = { viewModel.load() }
                    )
                }
                uiState.specialties.isEmpty() -> {
                    ClinRefEmptyState(
                        icon = ClinRefIcons.Filled.AccountTree,
                        title = "No pathways available",
                        subtitle = "The pathways database contains no specialty entries."
                    )
                }
                else -> {
                    CenteredReadableContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .imePadding()
                        ) {
                            val motionScheme = MaterialTheme.motionScheme
                            TextField(
                                state = searchFieldState,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                textStyle = MaterialTheme.typography.bodyMedium,
                                placeholder = {
                                    Text(
                                        text = "Filter pathways or specialties…",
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
                                onKeyboardAction = { focusManager.clearFocus() },
                                shape = SearchBarDefaults.inputFieldShape,
                                colors = TextFieldDefaults.tonalColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 8.dp)
                            )

                            if (uiState.searchQuery.isNotBlank()) {
                                val results = uiState.searchResults
                                if (results.isEmpty()) {
                                    ClinRefEmptyState(
                                        icon = ClinRefIcons.Filled.SearchOff,
                                        title = "No matching pathways",
                                        subtitle = "Try a different condition or specialty name."
                                    )
                                } else {
                                    LazyColumn(
                                        state = searchListState,
                                        contentPadding = listPadding,
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        itemsIndexed(results, key = { _, it -> "p_${it.pathwayId}" }) { idx, item ->
                                            SegmentedListItem(
                                                onClick = { onPathwaySelected(item.pathwayId) },
                                                shapes = ListItemDefaults.segmentedShapes(index = idx, count = results.size),
                                                leadingContent = {
                                                    Icon(
                                                        imageVector = ClinRefIcons.Filled.AccountTree,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                },
                                                supportingContent = if (item.specialties.isNotEmpty()) {
                                                    { Text(item.specialties.joinToString(" · ")) }
                                                } else null,
                                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                            ) {
                                                Text(item.title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
                                            }
                                        }
                                    }
                                }
                            } else {
                                val flatRows = remember(uiState.specialties, uiState.expandedSpecialtyIds) {
                                    buildList {
                                        uiState.specialties.forEach { specialty ->
                                            add(BrowserRow.Specialty(specialty.id, specialty.name, specialty.pathways.size))
                                            if (specialty.id in uiState.expandedSpecialtyIds) {
                                                specialty.pathways.forEach { entry ->
                                                    add(BrowserRow.Entry(entry.tocId, entry.pathwayId, entry.title))
                                                }
                                            }
                                        }
                                    }
                                }
                                LazyColumn(
                                    state = accordionListState,
                                    contentPadding = listPadding,
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    itemsIndexed(flatRows, key = { _, it -> it.key }) { idx, row ->
                                        when (row) {
                                            is BrowserRow.Specialty -> {
                                                val expanded = row.id in uiState.expandedSpecialtyIds
                                                SegmentedListItem(
                                                    onClick = { viewModel.toggleSpecialty(row.id) },
                                                    shapes = ListItemDefaults.segmentedShapes(index = idx, count = flatRows.size),
                                                    leadingContent = {
                                                        Icon(
                                                            imageVector = if (expanded) ClinRefIcons.Filled.FolderOpen else ClinRefIcons.Filled.Folder,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                    },
                                                    trailingContent = {
                                                        Icon(
                                                            imageVector = if (expanded) ClinRefIcons.Filled.KeyboardArrowDown else ClinRefIcons.AutoMirrored.Filled.KeyboardArrowRight,
                                                            contentDescription = null
                                                        )
                                                    },
                                                    supportingContent = { Text("${row.count} pathway${if (row.count == 1) "" else "s"}") },
                                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                                ) {
                                                    Text(row.name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                                                }
                                            }
                                            is BrowserRow.Entry -> {
                                                SegmentedListItem(
                                                    onClick = { onPathwaySelected(row.pathwayId) },
                                                    shapes = ListItemDefaults.segmentedShapes(index = idx, count = flatRows.size),
                                                    leadingContent = {
                                                        Icon(
                                                            imageVector = ClinRefIcons.Filled.AccountTree,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            modifier = Modifier.padding(start = 16.dp)
                                                        )
                                                    },
                                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                                ) {
                                                    Text(row.title, style = MaterialTheme.typography.bodyMedium)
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
        }
    }
}

private sealed interface BrowserRow {
    val key: String
    data class Specialty(val id: Int, val name: String, val count: Int) : BrowserRow {
        override val key: String = "s_$id"
    }
    data class Entry(val tocId: Int, val pathwayId: String, val title: String) : BrowserRow {
        override val key: String = "e_$tocId"
    }
}
