package com.clinref.app.ui.content

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AppBarRow
import androidx.compose.material3.AppBarScope
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TooltipScope
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.clinref.app.ui.adaptive.AdaptiveTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TooltipScope.AccessiblePlainTooltip(text: String) {
    // b/496338253: tooltip text is not announced by screen readers without these semantics
    PlainTooltip(
        modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Assertive
            paneTitle = text
        }
    ) {
        Text(text)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ContentFloatingToolbar(
    showSearch: Boolean,
    canGoBack: Boolean,
    canGoForward: Boolean,
    isFavorite: Boolean,
    outlineEnabled: Boolean,
    searchFieldState: TextFieldState,
    searchResultCount: Int,
    searchResultIndex: Int,
    onBackClick: () -> Unit,
    onForwardClick: () -> Unit,
    onHomeClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    onOutlineClick: () -> Unit,
    onSearchClick: () -> Unit,
    onSearchPrevious: () -> Unit,
    onSearchNext: () -> Unit,
    onSearchClose: () -> Unit,
    searchFocusRequester: FocusRequester,
    interactive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val standardColors = FloatingToolbarDefaults.standardFloatingToolbarColors()
    val motionScheme = MaterialTheme.motionScheme
    val textCharSequence = searchFieldState.text
    val isQueryNotEmpty = textCharSequence.isNotEmpty()

    AnimatedContent(
        targetState = showSearch,
        transitionSpec = {
            fadeIn(motionScheme.defaultEffectsSpec()) togetherWith
                    fadeOut(motionScheme.defaultEffectsSpec())
        },
        label = "SearchToolbarTransition",
        modifier = modifier
    ) { isSearching ->
        if (isSearching) {
            HorizontalFloatingToolbar(
                expanded = true,
                colors = standardColors,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .widthIn(max = AdaptiveTokens.MaxSearchToolbarWidth)
                    .fillMaxWidth()
                    .height(FloatingToolbarDefaults.ContainerSize),
                content = {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(start = 12.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (textCharSequence.isEmpty()) {
                            Text(
                                text = "Find in page",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                        BasicTextField(
                            state = searchFieldState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Search
                            ),
                            onKeyboardAction = {
                                if (isQueryNotEmpty) {
                                    onSearchNext()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("toolbar_search_field")
                                .focusRequester(searchFocusRequester)
                                .focusProperties { canFocus = interactive && isSearching }
                        )
                    }

                    if (isQueryNotEmpty) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier
                                .align(Alignment.CenterVertically)
                                .padding(horizontal = 4.dp)
                        ) {
                            Text(
                                text = "${if (searchResultCount > 0) searchResultIndex + 1 else 0}/$searchResultCount",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                                    .testTag("toolbar_result_count")
                            )
                        }
                    }

                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        tooltip = { AccessiblePlainTooltip("Find previous") },
                        state = rememberTooltipState(),
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        IconButton(
                            onClick = onSearchPrevious,
                            enabled = isQueryNotEmpty,
                            modifier = Modifier
                                .fillMaxHeight()
                                .testTag("toolbar_find_prev")
                                .pointerHoverIcon(if (isQueryNotEmpty) PointerIcon.Hand else PointerIcon.Default)
                                .focusProperties { canFocus = interactive && isSearching }
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowUp,
                                contentDescription = "Find Previous",
                                modifier = Modifier.size(24.dp),
                                tint = LocalContentColor.current
                            )
                        }
                    }

                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        tooltip = { AccessiblePlainTooltip("Find next") },
                        state = rememberTooltipState(),
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        IconButton(
                            onClick = onSearchNext,
                            enabled = isQueryNotEmpty,
                            modifier = Modifier
                                .fillMaxHeight()
                                .testTag("toolbar_find_next")
                                .pointerHoverIcon(if (isQueryNotEmpty) PointerIcon.Hand else PointerIcon.Default)
                                .focusProperties { canFocus = interactive && isSearching }
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Find Next",
                                modifier = Modifier.size(24.dp),
                                tint = LocalContentColor.current
                            )
                        }
                    }

                    VerticalDivider(
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .height(20.dp)
                            .padding(horizontal = 2.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )

                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        tooltip = { AccessiblePlainTooltip("Close search (Esc)") },
                        state = rememberTooltipState(),
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        IconButton(
                            onClick = { onSearchClose() },
                            modifier = Modifier
                                .fillMaxHeight()
                                .testTag("toolbar_search_close")
                                .pointerHoverIcon(PointerIcon.Hand)
                                .focusProperties { canFocus = interactive && isSearching }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close Search",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            )
        } else {
            BoxWithConstraints(
                contentAlignment = Alignment.Center
            ) {
                val isNarrow = maxWidth < AdaptiveTokens.CompactToolbarBreakpoint
                val horizontalPadding = if (isNarrow) 4.dp else 12.dp
                // Bound AppBarRow width so HorizontalFloatingToolbar stays within 16dp edge margins
                // alongside the 56dp FAB + 8dp gap and collapses excess trailing items into overflow.
                val maxActionRowWidth = (maxWidth - 32.dp - 56.dp - 8.dp - horizontalPadding * 2)
                    .coerceAtLeast(48.dp)

                HorizontalFloatingToolbar(
                    expanded = true,
                    modifier = Modifier.padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 0.dp),
                    floatingActionButton = {
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                            tooltip = { AccessiblePlainTooltip("Search in document") },
                            state = rememberTooltipState()
                        ) {
                            FloatingToolbarDefaults.StandardFloatingActionButton(
                                onClick = onSearchClick,
                                shape = CircleShape,
                                modifier = Modifier
                                    .testTag("toolbar_search_fab")
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .focusProperties { canFocus = interactive && !isSearching }
                            ) {
                                Icon(Icons.Default.Search, contentDescription = "Search")
                            }
                        }
                    },
                    colors = standardColors,
                    content = {
                        AppBarRow(
                            modifier = Modifier.widthIn(max = maxActionRowWidth)
                        ) {
                            toolbarOverflowAction(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                tooltip = "Back",
                                menuLabel = "Back",
                                contentDescription = "Back",
                                testTag = "toolbar_back",
                                enabled = canGoBack,
                                canFocus = interactive && !isSearching,
                                onClick = onBackClick
                            )
                            toolbarOverflowAction(
                                icon = Icons.AutoMirrored.Filled.ArrowForward,
                                tooltip = "Forward",
                                menuLabel = "Forward",
                                contentDescription = "Forward",
                                testTag = "toolbar_forward",
                                enabled = canGoForward,
                                canFocus = interactive && !isSearching,
                                onClick = onForwardClick
                            )
                            toolbarOverflowAction(
                                icon = Icons.Default.Home,
                                tooltip = "Home / Contents",
                                menuLabel = "Contents",
                                contentDescription = "Contents",
                                testTag = "toolbar_home",
                                enabled = true,
                                canFocus = interactive && !isSearching,
                                onClick = onHomeClick
                            )
                            toolbarOverflowAction(
                                icon = Icons.Default.Menu,
                                tooltip = "Outline",
                                menuLabel = "Outline",
                                contentDescription = "Outline",
                                testTag = "toolbar_outline",
                                enabled = outlineEnabled,
                                canFocus = interactive && !isSearching,
                                onClick = onOutlineClick
                            )
                            toolbarOverflowAction(
                                icon = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                tooltip = if (isFavorite) "Remove favorite" else "Add favorite",
                                menuLabel = if (isFavorite) "Remove favorite" else "Add favorite",
                                contentDescription = if (isFavorite) "Remove from favorites" else "Add to favorites",
                                testTag = "toolbar_favorite",
                                enabled = true,
                                canFocus = interactive && !isSearching,
                                onClick = onFavoriteClick
                            )
                        }
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private fun AppBarScope.toolbarOverflowAction(
    icon: ImageVector,
    tooltip: String,
    menuLabel: String,
    contentDescription: String,
    testTag: String,
    enabled: Boolean,
    canFocus: Boolean,
    onClick: () -> Unit
) {
    customItem(
        appbarContent = {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                tooltip = { AccessiblePlainTooltip(tooltip) },
                state = rememberTooltipState()
            ) {
                IconButton(
                    onClick = onClick,
                    enabled = enabled,
                    modifier = Modifier
                        .testTag(testTag)
                        .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
                        .focusProperties { this.canFocus = canFocus }
                ) {
                    Icon(imageVector = icon, contentDescription = contentDescription)
                }
            }
        },
        menuContent = { state ->
            DropdownMenuItem(
                text = { Text(menuLabel) },
                leadingIcon = { Icon(imageVector = icon, contentDescription = null) },
                enabled = enabled,
                onClick = {
                    state.dismiss()
                    onClick()
                }
            )
        }
    )
}

