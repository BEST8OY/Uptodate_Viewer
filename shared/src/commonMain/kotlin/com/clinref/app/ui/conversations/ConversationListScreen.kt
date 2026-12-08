package com.clinref.app.ui.conversations

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import com.clinref.app.domain.ai.PatientProfile
import com.clinref.app.repository.ConversationBackup
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.BottomSafeInsetsExcludingIme
import com.clinref.app.ui.adaptive.CenteredReadableContainer
import com.clinref.app.ui.adaptive.EndSafeInsets
import com.clinref.app.ui.adaptive.HorizontalSafeInsets
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.adaptive.rememberContentBottomPadding
import com.clinref.app.ui.common.BackHandler
import com.clinref.app.ui.common.ClinRefEmptyState
import com.clinref.app.ui.common.DismissAction
import com.clinref.app.ui.common.SegmentedDismissBackground
import com.clinref.app.ui.common.UndoDeleteEffect
import com.clinref.app.ui.common.bindReselectScrollToTop
import com.clinref.app.ui.common.clipDuringSwipe
import com.clinref.app.ui.common.nonBouncyExitSpring
import com.clinref.app.ui.navigation.AiRoute
import com.clinref.app.util.formatTimestamp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

/**
 * Streamlined Clinical Consultations (Chat List) Screen.
 *
 * Designed for fast clinical decision support: compact top bar with docked search,
 * high-density cards with demographic squircle avatars and condition micro-chips,
 * dual-direction swipe gestures, Speed Dial FAB with fast start vs patient profile,
 * and native TopAppBar batch selection.
 */
@Composable
fun ConversationListScreen(
    onConversationSelected: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
    onSelectionModeChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    reselectEvents: Flow<NavKey> = emptyFlow(),
    viewModel: ConversationListViewModel = koinViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(uiState.isSelectionMode) {
        onSelectionModeChanged(uiState.isSelectionMode)
    }
    DisposableEffect(Unit) {
        onDispose { onSelectionModeChanged(false) }
    }
    val listState = rememberLazyListState()
    listState.bindReselectScrollToTop(reselectEvents, AiRoute)
    val snackbarHostState = remember { SnackbarHostState() }
    var sessionToRename by remember { mutableStateOf<ConversationUiModel?>(null) }
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<List<ConversationBackup>>(emptyList()) }

    UndoDeleteEffect(
        pendingItems = pendingDelete,
        snackbarHostState = snackbarHostState,
        messageFor = { backups ->
            if (backups.size == 1) "Consultation deleted" else "${backups.size} consultations deleted"
        },
        onRestore = { backups ->
            backups.forEach { viewModel.restoreConversationBackup(it) }
        },
        onClearPending = { pendingDelete = emptyList() }
    )

    BackHandler(enabled = uiState.isSelectionMode) {
        viewModel.clearSelectionMode()
    }

    ConversationListContent(
        uiState = uiState,
        listState = listState,
        snackbarHostState = snackbarHostState,
        sessionToRename = sessionToRename,
        onSessionToRenameChange = { sessionToRename = it },
        onSearchQueryChange = { viewModel.onSearchQueryChange(it) },
        onToggleSelectionMode = { viewModel.toggleSelectionMode() },
        onClearSelectionMode = { viewModel.clearSelectionMode() },
        onToggleItemSelection = { viewModel.toggleItemSelection(it) },
        onSelectAll = { viewModel.selectAll() },
        onTogglePinSelected = { viewModel.togglePinSelected() },
        onShowDeleteConfirmation = { viewModel.showDeleteConfirmation() },
        onDismissDeleteConfirmation = { viewModel.dismissDeleteConfirmation() },
        onConfirmDeleteSelected = {
            scope.launch {
                val backups = viewModel.deleteSelectedAndReturnBackups()
                pendingDelete = backups
            }
        },
        onRenameConversation = { id, newTitle ->
            viewModel.renameConversation(id, newTitle)
            viewModel.clearSelectionMode()
        },
        onConversationSelected = onConversationSelected,
        onPinClick = { viewModel.togglePin(it) },
        onDeleteSingleClick = { id ->
            scope.launch {
                val backup = viewModel.deleteSingleAndReturnBackup(id)
                if (backup != null) {
                    pendingDelete = listOf(backup)
                }
            }
        },
        onNewSessionClick = {
            viewModel.createNewSession(PatientProfile()) { newId ->
                onConversationSelected(newId)
            }
        },
        onNewSessionWithProfileClick = { profile ->
            viewModel.createNewSession(profile) { newId ->
                onConversationSelected(newId)
            }
        },
        onOpenSettings = onOpenSettings,
        modifier = modifier
    )
}

/**
 * Stateless content composable for the Clinical Consultations screen.
 * Decoupled from ViewModel for easy previewing and isolated UI testing.
 */
@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class,
    ExperimentalLayoutApi::class
)
@Composable
fun ConversationListContent(
    uiState: ConversationListUiState,
    listState: LazyListState = rememberLazyListState(),
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    sessionToRename: ConversationUiModel? = null,
    onSessionToRenameChange: (ConversationUiModel?) -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onToggleSelectionMode: () -> Unit = {},
    onClearSelectionMode: () -> Unit = {},
    onToggleItemSelection: (String) -> Unit = {},
    onSelectAll: () -> Unit = {},
    onTogglePinSelected: () -> Unit = {},
    onShowDeleteConfirmation: () -> Unit = {},
    onDismissDeleteConfirmation: () -> Unit = {},
    onConfirmDeleteSelected: () -> Unit = {},
    onRenameConversation: (String, String) -> Unit = { _, _ -> },
    onConversationSelected: (String) -> Unit = {},
    onPinClick: (String) -> Unit = {},
    onDeleteSingleClick: (String) -> Unit = {},
    onNewSessionClick: () -> Unit = {},
    onNewSessionWithProfileClick: (PatientProfile) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val motionScheme = MaterialTheme.motionScheme
    val topAppBarScrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    val textFieldState = rememberTextFieldState(initialText = uiState.searchQuery)

    // Speed Dial Menu State
    var isFabMenuExpanded by remember { mutableStateOf(false) }
    var showPatientProfileSheet by remember { mutableStateOf(false) }

    // Close FAB menu on system back
    BackHandler(enabled = isFabMenuExpanded) {
        isFabMenuExpanded = false
    }

    // Debounced query emission to prevent UI thrashing during rapid typing
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collectLatest { query ->
                if (query.isNotBlank()) {
                    delay(200)
                }
                onSearchQueryChange(query)
            }
    }

    // Confirmation Dialog for Batch Deletions
    if (uiState.showDeleteConfirmationDialog) {
        AlertDialog(
            onDismissRequest = onDismissDeleteConfirmation,
            icon = {
                Icon(
                    imageVector = Icons.Default.DeleteSweep,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Delete Selected Consultations?") },
            text = { Text("Are you sure you want to delete ${uiState.selectedIds.size} clinical consultation(s)?") },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDeleteSelected,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteConfirmation) {
                    Text("Cancel")
                }
            },
            shape = MaterialTheme.shapes.extraLarge
        )
    }

    // Rename Consultation Dialog
    sessionToRename?.let { target ->
        RenameSessionDialog(
            initialTitle = target.title,
            onDismiss = { onSessionToRenameChange(null) },
            onConfirm = { newTitle ->
                onRenameConversation(target.id, newTitle)
                onSessionToRenameChange(null)
            }
        )
    }

    // Patient Profile Input Bottom Sheet / Dialog
    if (showPatientProfileSheet) {
        PatientProfileSheet(
            onDismiss = { showPatientProfileSheet = false },
            onStart = { profile ->
                showPatientProfileSheet = false
                onNewSessionWithProfileClick(profile)
            }
        )
    }

    val bottomInsetPadding = rememberContentBottomPadding(16.dp)
    val fabBottomPadding = rememberContentBottomPadding(0.dp)
    val snackbarBottomPadding = if (uiState.isSelectionMode) {
        rememberContentBottomPadding(88.dp)
    } else {
        rememberContentBottomPadding(80.dp)
    }
    val listBottomPadding = rememberContentBottomPadding(88.dp)

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .testTag("conversation_list_screen")
                .then(
                    if (!uiState.isSelectionMode) {
                        Modifier.nestedScroll(topAppBarScrollBehavior.nestedScrollConnection)
                    } else {
                        Modifier
                    }
                )
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown) {
                        val isModifier = event.isCtrlPressed || event.isMetaPressed
                        when {
                            isModifier && event.key == Key.N && !uiState.isSelectionMode &&
                                !isFabMenuExpanded && !uiState.showDeleteConfirmationDialog &&
                                sessionToRename == null && !showPatientProfileSheet -> {
                                showPatientProfileSheet = true
                                true
                            }
                            event.key == Key.Escape -> {
                                when {
                                    uiState.isSelectionMode -> {
                                        onClearSelectionMode()
                                        true
                                    }
                                    isFabMenuExpanded -> {
                                        isFabMenuExpanded = false
                                        true
                                    }
                                    textFieldState.text.isNotEmpty() -> {
                                        textFieldState.clearText()
                                        true
                                    }
                                    else -> false
                                }
                            }
                            else -> false
                        }
                    } else false
                },
            contentWindowInsets = TopAndHorizontalSafeInsets,
            containerColor = MaterialTheme.colorScheme.surface,
            snackbarHost = {
                Box(modifier = Modifier.padding(bottom = snackbarBottomPadding)) {
                    SnackbarHost(hostState = snackbarHostState)
                }
            },
            topBar = {
                ClinicalMessengerHeader(
                    uiState = uiState,
                    textFieldState = textFieldState,
                    scrollBehavior = topAppBarScrollBehavior,
                    onToggleSelectionMode = onToggleSelectionMode,
                    onSelectAll = onSelectAll,
                    onOpenSettings = onOpenSettings
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
                contentAlignment = Alignment.TopCenter
            ) {
                when {
                    uiState.isLoading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.5.dp)
                        }
                    }

                    uiState.filteredConversations.isEmpty() -> {
                        EmptySessionsView(
                            searchQuery = uiState.searchQuery,
                            onClearSearch = { textFieldState.clearText() },
                            bottomInsetPadding = bottomInsetPadding
                        )
                    }

                    else -> {
                        val showSectionHeaders = uiState.pinnedConversations.isNotEmpty() &&
                            uiState.recentConversations.isNotEmpty()

                        CenteredReadableContainer {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(top = 4.dp, bottom = listBottomPadding),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                            // Section 1: Pinned Consultations
                            if (uiState.pinnedConversations.isNotEmpty()) {
                                if (showSectionHeaders) {
                                    item(key = "header_pinned") {
                                        SectionHeader(
                                            title = "PINNED",
                                            count = uiState.pinnedConversations.size,
                                            icon = Icons.Default.PushPin
                                        )
                                    }
                                }

                                items(
                                    items = uiState.pinnedConversations,
                                    key = { it.id }
                                ) { conversation ->
                                    ConversationSwipeableItem(
                                        conversation = conversation,
                                        isSelectionMode = uiState.isSelectionMode,
                                        isSelected = conversation.id in uiState.selectedIds,
                                        onConversationSelected = onConversationSelected,
                                        onPinClick = { onPinClick(conversation.id) },
                                        onDeleteClick = { onDeleteSingleClick(conversation.id) },
                                        onToggleItemSelection = { onToggleItemSelection(conversation.id) },
                                        onEnterSelectionMode = {
                                            onToggleSelectionMode()
                                            onToggleItemSelection(conversation.id)
                                        }
                                    )
                                }
                            }

                            // Section 2: Recent Consultations
                            if (uiState.recentConversations.isNotEmpty()) {
                                if (showSectionHeaders) {
                                    item(key = "header_recent") {
                                        SectionHeader(
                                            title = "RECENT SESSIONS",
                                            count = uiState.recentConversations.size,
                                            icon = Icons.Default.History,
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    }
                                }

                                items(
                                    items = uiState.recentConversations,
                                    key = { it.id }
                                ) { conversation ->
                                    ConversationSwipeableItem(
                                        conversation = conversation,
                                        isSelectionMode = uiState.isSelectionMode,
                                        isSelected = conversation.id in uiState.selectedIds,
                                        onConversationSelected = onConversationSelected,
                                        onPinClick = { onPinClick(conversation.id) },
                                        onDeleteClick = { onDeleteSingleClick(conversation.id) },
                                        onToggleItemSelection = { onToggleItemSelection(conversation.id) },
                                        onEnterSelectionMode = {
                                            onToggleSelectionMode()
                                            onToggleItemSelection(conversation.id)
                                        }
                                    )
                                }
                            }
                        }
                        }
                    }
                }
            }
        }

        // ONE seamless AnimatedVisibility scrim covering both TopAppBar and content
        AnimatedVisibility(
            visible = isFabMenuExpanded,
            enter = fadeIn(animationSpec = motionScheme.fastEffectsSpec()),
            exit = fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { isFabMenuExpanded = false }
                    .semantics {
                        onClick(label = "Dismiss consultation menu") {
                            isFabMenuExpanded = false
                            true
                        }
                    }
            )
        }

        // Speed Dial FAB Menu hoisted above the scrim
        AnimatedVisibility(
            visible = !uiState.isSelectionMode,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .windowInsetsPadding(EndSafeInsets)
                .padding(bottom = fabBottomPadding),
            enter = scaleIn(animationSpec = motionScheme.fastSpatialSpec()) +
                fadeIn(animationSpec = motionScheme.fastEffectsSpec()),
            exit = scaleOut(
                animationSpec = nonBouncyExitSpring()
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        ) {
            FloatingActionButtonMenu(
                expanded = isFabMenuExpanded,
                button = {
                    ToggleFloatingActionButton(
                        checked = isFabMenuExpanded,
                        onCheckedChange = { isFabMenuExpanded = !isFabMenuExpanded },
                        containerColor = ToggleFloatingActionButtonDefaults.containerColor(
                            initialColor = MaterialTheme.colorScheme.primary,
                            finalColor = MaterialTheme.colorScheme.primaryContainer
                        ),
                        modifier = Modifier
                            .testTag("new_consultation_fab")
                            .pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        val imageVector by remember {
                            derivedStateOf {
                                if (checkedProgress > 0.5f) Icons.Default.Close else Icons.Default.Add
                            }
                        }
                        Icon(
                            painter = rememberVectorPainter(imageVector),
                            contentDescription = if (isFabMenuExpanded) "Close menu" else "New Consultation",
                            modifier = Modifier.animateIcon(
                                checkedProgress = { checkedProgress },
                                color = ToggleFloatingActionButtonDefaults.iconColor(
                                    initialColor = MaterialTheme.colorScheme.onPrimary,
                                    finalColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        )
                    }
                }
            ) {
                FloatingActionButtonMenuItem(
                    onClick = {
                        isFabMenuExpanded = false
                        showPatientProfileSheet = true
                    },
                    icon = {
                        Icon(
                            imageVector = Icons.Default.PersonAdd,
                            contentDescription = null
                        )
                    },
                    text = { Text("Patient Case") },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .testTag("fab_with_profile")
                        .pointerHoverIcon(PointerIcon.Hand)
                )

                FloatingActionButtonMenuItem(
                    onClick = {
                        isFabMenuExpanded = false
                        onNewSessionClick()
                    },
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Bolt,
                            contentDescription = null
                        )
                    },
                    text = { Text("Quick Consultation") },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .testTag("fab_fast_consultation")
                        .pointerHoverIcon(PointerIcon.Hand)
                )
            }
        }

        // Contextual Floating Toolbar for selection batch actions (replaces bottom NavigationBar)
        AnimatedVisibility(
            visible = uiState.isSelectionMode,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(BottomSafeInsetsExcludingIme)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            enter = slideInVertically(animationSpec = motionScheme.defaultSpatialSpec()) { it } +
                fadeIn(animationSpec = motionScheme.fastEffectsSpec()),
            exit = slideOutVertically(animationSpec = nonBouncyExitSpring()) { it } +
                fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        ) {
            HorizontalFloatingToolbar(
                expanded = true,
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
                modifier = Modifier.testTag("selection_floating_toolbar")
            ) {
                if (uiState.selectedIds.size == 1) {
                    IconButton(
                        onClick = {
                            val singleId = uiState.selectedIds.singleOrNull()
                            if (singleId != null) {
                                val session = uiState.conversations.find { it.id == singleId }
                                onSessionToRenameChange(session)
                            }
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Rename consultation"
                        )
                    }
                }

                val hasSelection = uiState.selectedIds.isNotEmpty()

                IconButton(
                    onClick = onTogglePinSelected,
                    enabled = hasSelection,
                    modifier = Modifier.pointerHoverIcon(if (hasSelection) PointerIcon.Hand else PointerIcon.Default)
                ) {
                    Icon(
                        imageVector = Icons.Default.PushPin,
                        contentDescription = "Pin or unpin selected"
                    )
                }

                IconButton(
                    onClick = onShowDeleteConfirmation,
                    enabled = hasSelection,
                    modifier = Modifier.pointerHoverIcon(if (hasSelection) PointerIcon.Hand else PointerIcon.Default)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete selected"
                    )
                }
            }
        }
    }
}

/**
 * Clean Top app bar with docked search and standard M3 contextual selection header.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ClinicalMessengerHeader(
    uiState: ConversationListUiState,
    textFieldState: androidx.compose.foundation.text.input.TextFieldState,
    scrollBehavior: TopAppBarScrollBehavior,
    onToggleSelectionMode: () -> Unit,
    onSelectAll: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val motionScheme = MaterialTheme.motionScheme
    val adaptiveInfo = LocalWindowAdaptiveInfo.current

    if (uiState.isSelectionMode) {
        TopAppBar(
            title = {
                Text(
                    text = "${uiState.selectedIds.size} selected",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            },
            navigationIcon = {
                IconButton(onClick = onToggleSelectionMode) {
                    Icon(Icons.Default.Close, contentDescription = "Exit selection")
                }
            },
            actions = {
                // Keep at most 1 action in contextual TopAppBar; batch actions live in the bottom toolbar.
                val notAllSelected = uiState.selectedIds.size < uiState.filteredConversations.size &&
                    uiState.filteredConversations.isNotEmpty()
                if (notAllSelected) {
                    IconButton(onClick = onSelectAll) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = "Select All"
                        )
                    }
                }
            },
            windowInsets = TopAndHorizontalSafeInsets,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ),
            modifier = modifier
        )
    } else {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Consultations",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (uiState.filteredConversations.isNotEmpty()) {
                            Badge(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ) {
                                Text(
                                    text = uiState.filteredConversations.size.toString(),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                                )
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "AI Settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                windowInsets = TopAndHorizontalSafeInsets,
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            )

            // Sleek M3 Expressive Search Pill
            var isSearchFocused by remember { mutableStateOf(false) }
            val animatedBorderColor by animateColorAsState(
                targetValue = if (isSearchFocused) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant,
                animationSpec = motionScheme.fastEffectsSpec(),
                label = "searchBorder"
            )
            val searchContainerColor by animateColorAsState(
                targetValue = if (isSearchFocused) MaterialTheme.colorScheme.surfaceContainerHighest
                else MaterialTheme.colorScheme.surfaceContainerHigh,
                animationSpec = motionScheme.fastEffectsSpec(),
                label = "searchBg"
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(HorizontalSafeInsets),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier
                        .widthIn(max = AdaptiveTokens.MaxReadableContentWidth)
                        .fillMaxWidth()
                        .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 2.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = searchContainerColor,
                    border = BorderStroke(if (isSearchFocused) 1.5.dp else 1.dp, animatedBorderColor)
                ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = if (isSearchFocused || textFieldState.text.isNotEmpty())
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextField(
                        state = textFieldState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        placeholder = {
                            Text(
                                text = "Search consultations, conditions, topics...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("conversations_search_field")
                            .onFocusChanged { isSearchFocused = it.isFocused }
                    )
                    AnimatedVisibility(
                        visible = textFieldState.text.isNotEmpty(),
                        enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastSpatialSpec()),
                        exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(
                            animationSpec = nonBouncyExitSpring()
                        )
                    ) {
                        IconButton(
                            onClick = { textFieldState.clearText() },
                            modifier = Modifier
                                .size(36.dp)
                                .minimumInteractiveComponentSize()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear search",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

/**
 * Section Header for Pinned / Recent consultation groups.
 */
@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    icon: ImageVector,
    modifier: Modifier = Modifier
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Badge(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 2.dp)
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
            )
        }
    }
}

/**
 * Swipe-to-dismiss wrapper around clinical session card.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LazyItemScope.ConversationSwipeableItem(
    conversation: ConversationUiModel,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onConversationSelected: (String) -> Unit,
    onPinClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onToggleItemSelection: () -> Unit,
    onEnterSelectionMode: () -> Unit,
    modifier: Modifier = Modifier
) {
    val motionScheme = MaterialTheme.motionScheme
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val dismissState = rememberSwipeToDismissBoxState()

    LaunchedEffect(conversation.id, conversation.isPinned) {
        dismissState.snapTo(SwipeToDismissBoxValue.Settled)
    }

    val shape = MaterialTheme.shapes.large
    val outerClipPath = remember { Path() }

    LaunchedEffect(isSelectionMode) {
        if (isSelectionMode && dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            dismissState.reset()
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = !isSelectionMode,
        enableDismissFromEndToStart = !isSelectionMode,
        gesturesEnabled = !isSelectionMode,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = adaptiveInfo.horizontalMargin)
            .clipDuringSwipe(
                dismissState = dismissState,
                shape = shape,
                reusePath = outerClipPath,
            )
            .animateItem(
                fadeInSpec = motionScheme.fastEffectsSpec(),
                fadeOutSpec = motionScheme.fastEffectsSpec(),
                placementSpec = motionScheme.fastSpatialSpec()
            ),
        onDismiss = { direction ->
            if (direction == SwipeToDismissBoxValue.EndToStart) {
                onDeleteClick()
            } else if (direction == SwipeToDismissBoxValue.StartToEnd) {
                onPinClick()
            }
        },
        backgroundContent = {
            SegmentedDismissBackground(
                dismissState = dismissState,
                shape = shape,
                startAction = DismissAction(
                    label = if (conversation.isPinned) "Unpin" else "Pin",
                    icon = Icons.Default.PushPin,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
                endAction = DismissAction(
                    label = "Delete",
                    icon = Icons.Default.Delete,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
            )
        },
        content = {
            ClinicalSessionCard(
                conversation = conversation,
                isSelectionMode = isSelectionMode,
                isSelected = isSelected,
                onClick = { onConversationSelected(conversation.id) },
                onLongClick = {
                    if (!isSelectionMode) {
                        onEnterSelectionMode()
                    }
                },
                onToggleSelect = onToggleItemSelection,
                onPinClick = onPinClick,
                onDeleteClick = onDeleteClick,
                modifier = Modifier.testTag("conversation_card_${conversation.id}")
            )
        }
    )
}

/**
 * Clean Clinical session list item card without 3-dot clutter,
 * featuring demographic avatar, micro-chips, and clean preview.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ClinicalSessionCard(
    conversation: ConversationUiModel,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleSelect: () -> Unit,
    onPinClick: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val profile = conversation.patientProfile
    val adaptiveInfo = LocalWindowAdaptiveInfo.current

    val containerColor = when {
        isSelected -> MaterialTheme.colorScheme.primaryContainer
        conversation.isPinned -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
            .combinedClickable(
                onClick = if (isSelectionMode) onToggleSelect else onClick,
                onLongClick = onLongClick
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Row 1: Monogram Avatar + Title + Timestamp & Pin
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ClinicalDemographicAvatar(
                    conversation = conversation,
                    isSelectionMode = isSelectionMode,
                    isSelected = isSelected,
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = conversation.title.ifBlank { "Clinical Consultation" },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    if (conversation.timestamp > 0) {
                        Text(
                            text = formatTimestamp(conversation.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (adaptiveInfo.showInlineRowActions && !isSelectionMode) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        IconButton(
                            onClick = onPinClick,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PushPin,
                                contentDescription = if (conversation.isPinned) "Unpin" else "Pin",
                                tint = if (conversation.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = onDeleteClick,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Delete consultation",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else if (conversation.isPinned) {
                    Icon(
                        imageVector = Icons.Default.PushPin,
                        contentDescription = "Pinned",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Row 2: Clinical Condition Micro-Chips
            if (profile.conditions.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    profile.conditions.take(3).forEach { cond ->
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = cond,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (profile.conditions.size > 3) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                text = "+${profile.conditions.size - 3}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            // Row 3: Clean Message Preview without Synthetic App Prefixes
            Text(
                text = conversation.lastPreview.ifBlank { "No messages yet" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Unified Demographics Avatar with consistent styling or clinical chat glyph.
 */
@Composable
private fun ClinicalDemographicAvatar(
    conversation: ConversationUiModel,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    modifier: Modifier = Modifier
) {
    if (isSelectionMode) {
        Checkbox(
            checked = isSelected,
            onCheckedChange = null,
            modifier = modifier
                .size(32.dp)
                .minimumInteractiveComponentSize()
        )
    } else {
        val profile = conversation.patientProfile
        val ageDigits = profile.age.filter { it.isDigit() }.take(2)
        val sexChar = profile.sex.trim().take(1).uppercase()
        val demographicBadge = buildString {
            if (ageDigits.isNotBlank()) append(ageDigits)
            if (sexChar.isNotBlank()) append(sexChar)
        }

        val hasDemographics = demographicBadge.isNotBlank()
        val avatarDescription = if (hasDemographics) {
            val sexText = when (sexChar) {
                "F" -> "Female"
                "M" -> "Male"
                else -> sexChar
            }
            if (ageDigits.isNotBlank() && sexText.isNotBlank()) "Patient: $ageDigits years old, $sexText"
            else "Patient: $demographicBadge"
        } else {
            "Consultation"
        }

        val containerColor = if (conversation.isPinned) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        }
        val contentColor = if (conversation.isPinned) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            modifier = modifier
                .size(40.dp)
                .semantics { contentDescription = avatarDescription }
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (hasDemographics) {
                    Text(
                        text = demographicBadge,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold
                        ),
                        color = contentColor
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Chat,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

/**
 * Dialog to rename an existing consultation session.
 */
@Composable
private fun RenameSessionDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val focusManager = LocalFocusManager.current
    val textFieldState = rememberTextFieldState(initialTitle)
    val submitRename = {
        val text = textFieldState.text.toString().trim()
        if (text.isNotBlank()) {
            focusManager.clearFocus()
            onConfirm(text)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Edit,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text("Rename Consultation") },
        text = {
            OutlinedTextField(
                state = textFieldState,
                label = { Text("Consultation Title") },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { submitRename() },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = submitRename,
                enabled = textFieldState.text.isNotBlank()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
        shape = MaterialTheme.shapes.extraLarge
    )
}

/**
 * Minimalist medical placeholder when no consultations exist or search matches zero items.
 */
@Composable
private fun EmptySessionsView(
    searchQuery: String,
    onClearSearch: () -> Unit = {},
    bottomInsetPadding: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    val isSearch = searchQuery.isNotBlank()
    val icon = if (isSearch) Icons.Default.Search else Icons.Default.Forum
    val title = if (isSearch) "No Matching Consultations" else "No Consultations Yet"
    val description = if (isSearch) {
        "No consultations match \"$searchQuery\". Check your search term or try searching by clinical condition."
    } else {
        "Start a clinical consultation to synthesize UpToDate evidence, calculate dosages, and evaluate drug interactions."
    }

    ClinRefEmptyState(
        icon = icon,
        title = title,
        subtitle = description,
        useBadge = true,
        badgeSize = 64.dp,
        badgeContainerColor = MaterialTheme.colorScheme.primaryContainer,
        badgeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        titleStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        titleColor = MaterialTheme.colorScheme.onSurface,
        contentPadding = PaddingValues(
            start = 32.dp,
            top = 32.dp,
            end = 32.dp,
            bottom = bottomInsetPadding + 32.dp
        ),
        modifier = modifier,
        action = if (isSearch) {
            {
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(onClick = onClearSearch) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Clear Search")
                }
            }
        } else null
    )
}
