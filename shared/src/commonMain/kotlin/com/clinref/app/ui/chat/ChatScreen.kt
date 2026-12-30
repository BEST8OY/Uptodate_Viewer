package com.clinref.app.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.text.input.rememberTextFieldState
import com.clinref.app.ui.icons.ClinRefIcons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.clinref.app.domain.ai.TopicRef
import com.clinref.app.ui.adaptive.CenteredReadableContainer
import com.clinref.app.ui.adaptive.HorizontalSafeInsets
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.ProvidePaneAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.chat.components.ChatInputBar
import com.clinref.app.ui.chat.components.ChatMessageItem
import com.clinref.app.ui.chat.components.ClinicalReferencesSection
import com.clinref.app.ui.common.AdaptiveTopAppBar
import com.clinref.app.ui.common.BackHandler
import com.clinref.app.ui.common.ScrollToBottomFAB
import com.clinref.app.ui.common.setPlainText
import com.clinref.app.ui.content.ContentScreen
import com.clinref.app.ui.content.GraphicSheet
import com.clinref.app.ui.content.normalizeGraphicId
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private object ChatListKeys {
    const val TOP_PAGINATION_SLOT = "top_pagination_slot"
    const val BOTTOM_ANCHOR = "bottom_anchor"
}

sealed interface ChatOverlay {
    data class Article(val topicId: String, val sectionId: String? = null) : ChatOverlay
    data class Graphic(val graphicId: String) : ChatOverlay
}

internal val ChatOverlaySaver = listSaver<ChatOverlay?, String?>(
    save = { overlay ->
        when (overlay) {
            is ChatOverlay.Article -> listOf("article", overlay.topicId, overlay.sectionId)
            is ChatOverlay.Graphic -> listOf("graphic", overlay.graphicId, null)
            null -> emptyList()
        }
    },
    restore = { list ->
        when (list.firstOrNull()) {
            "article" -> list.getOrNull(1)?.let { topicId ->
                ChatOverlay.Article(topicId, list.getOrNull(2))
            }
            "graphic" -> list.getOrNull(1)?.let { graphicId ->
                ChatOverlay.Graphic(graphicId)
            }
            else -> null
        }
    }
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChatScreen(
    conversationId: String,
    onNavigateToHome: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToSettings: (() -> Unit)? = null,
    viewModel: ChatViewModel = koinViewModel()
) {
    val chatItems by viewModel.chatItems.collectAsStateWithLifecycle()
    val conversationTitle by viewModel.conversationTitle.collectAsStateWithLifecycle()
    val loadedConversationId by viewModel.currentConversationId.collectAsStateWithLifecycle()
    val isLoadingConversation by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val activeAssistantId by viewModel.activeAssistantMessageId.collectAsStateWithLifecycle()
    val isAwaitingResponse by viewModel.isAwaitingResponse.collectAsStateWithLifecycle()
    val isLoadingOlder by viewModel.isLoadingOlder.collectAsStateWithLifecycle()
    val hasMoreMessages by viewModel.hasMoreMessages.collectAsStateWithLifecycle()
    val patientProfile by viewModel.patientProfile.collectAsStateWithLifecycle()
    val config by viewModel.configuration.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val inputFocusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val scrollController = rememberChatScrollController(conversationId, listState, scrollBehavior)

    val isGenerating = activeAssistantId != null || isAwaitingResponse

    val textFieldState = rememberTextFieldState()
    var editingUserMessageId by remember { mutableStateOf<String?>(null) }
    var chatInputHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val chatInputHeightDp = remember(chatInputHeightPx, density) {
        with(density) { chatInputHeightPx.toDp() }
    }

    var activeOverlay by rememberSaveable(stateSaver = ChatOverlaySaver) {
        mutableStateOf<ChatOverlay?>(null)
    }
    var inArticleGraphicId by rememberSaveable { mutableStateOf<String?>(null) }
    val isOverlayActive = activeOverlay != null

    val handleNavigateToContent: (String, String?) -> Unit = remember {
        { topicId, sectionId ->
            inArticleGraphicId = null
            activeOverlay = ChatOverlay.Article(topicId, sectionId)
        }
    }
    val handleGraphicSelected: (String) -> Unit = remember {
        { graphicId ->
            activeOverlay = ChatOverlay.Graphic(normalizeGraphicId(graphicId))
        }
    }

    val topHeaderCount = if (hasMoreMessages) 1 else 0

    // 1. Load conversation
    LaunchedEffect(conversationId) {
        viewModel.loadConversation(conversationId)
    }

    // 2. On chat load: position at the user's last message (not scrolled to bottom)
    LaunchedEffect(conversationId, loadedConversationId, isLoadingConversation) {
        if (loadedConversationId == conversationId &&
            !isLoadingConversation &&
            !scrollController.hasCompletedInitialScroll
        ) {
            if (chatItems.isNotEmpty() || activeAssistantId != null) {
                snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            }
            scrollController.jumpToInitialPosition(chatItems, topHeaderCount)
        }
    }

    // 3. Explicit scroll events (new sent user message / error banner)
    LaunchedEffect(scrollController) {
        viewModel.scrollEvents.collectLatest { event ->
            when (event) {
                is ChatScrollEvent.ScrollToMessage -> {
                    val items = snapshotFlow { chatItems }.first { list ->
                        list.any { it.key == event.messageId }
                    }
                    val itemIdx = items.indexOfFirst { it.key == event.messageId }
                    if (itemIdx >= 0) {
                        val targetIdx = itemIdx + if (hasMoreMessages) 1 else 0
                        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > targetIdx }
                        scrollController.scrollToIndex(targetIdx, animated = event.animated)
                    }
                }
                is ChatScrollEvent.ScrollToBottom -> {
                    if (event.awaitMessageId != null) {
                        snapshotFlow { chatItems }.first { items ->
                            items.any { it is ChatListItem.Message && it.uiModel.id == event.awaitMessageId }
                        }
                    } else {
                        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
                    }
                    scrollController.scrollToBottom(animated = event.animated)
                }
            }
        }
    }

    // 4. Restore exact pixel anchor ONLY when older messages are prepended (no auto-follow on new/completed messages)
    LaunchedEffect(chatItems, topHeaderCount) {
        scrollController.restorePrependAnchorIfNeeded(chatItems, topHeaderCount)
    }

    // 5. Top-edge pagination (strictly gated behind hasCompletedInitialScroll to prevent load-on-open cascade)
    val currentChatItems by rememberUpdatedState(chatItems)
    val currentIsLoadingOlder by rememberUpdatedState(isLoadingOlder)
    val currentHasMoreMessages by rememberUpdatedState(hasMoreMessages)
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { index ->
                if (scrollController.hasCompletedInitialScroll &&
                    index <= 1 &&
                    currentHasMoreMessages &&
                    !currentIsLoadingOlder
                ) {
                    scrollController.capturePrependAnchor(currentChatItems, topHeaderCount = 1)
                    viewModel.loadOlderMessages()
                }
            }
    }

    // 6. Zero-recomposition IME visibility observation via snapshotFlow
    val imeInsets = WindowInsets.ime
    var isImeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeInsets, density) {
        var previousHeight = 0
        snapshotFlow { imeInsets.getBottom(density) }
            .distinctUntilChanged()
            .collect { height ->
                isImeVisible = height > 0
                val closing = height == 0 && previousHeight > 0
                if (closing) {
                    focusManager.clearFocus()
                }
                previousHeight = height
            }
    }

    val dismissEditMode: () -> Unit = {
        editingUserMessageId = null
        textFieldState.clearText()
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val activeArticleOverlay = activeOverlay as? ChatOverlay.Article
    val isSupportingPaneActive = adaptiveInfo.supportsSupportingPane && activeArticleOverlay != null

    val articleStoreOwner = remember(activeArticleOverlay?.topicId) {
        activeArticleOverlay?.topicId?.let {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
    }
    DisposableEffect(articleStoreOwner) {
        onDispose {
            articleStoreOwner?.viewModelStore?.clear()
        }
    }

    val currentOnNavigateToHome by rememberUpdatedState(onNavigateToHome)
    val movableArticlePane = remember(activeArticleOverlay?.topicId, articleStoreOwner) {
        movableContentOf<ChatOverlay.Article, Modifier> { overlay, paneModifier ->
            articleStoreOwner?.let { storeOwner ->
                ArticleOverlayPane(
                    overlay = overlay,
                    articleStoreOwner = storeOwner,
                    inArticleGraphicId = inArticleGraphicId,
                    backEnabled = editingUserMessageId == null,
                    onInArticleGraphicSelected = { inArticleGraphicId = normalizeGraphicId(it) },
                    onDismissInArticleGraphic = { inArticleGraphicId = null },
                    onInArticleTopicSelected = { tid, sid ->
                        inArticleGraphicId = null
                        activeOverlay = ChatOverlay.Article(tid, sid)
                    },
                    onDismiss = {
                        activeOverlay = null
                        inArticleGraphicId = null
                    },
                    onNavigateToHome = {
                        activeOverlay = null
                        inArticleGraphicId = null
                        currentOnNavigateToHome()
                    },
                    modifier = paneModifier
                )
            }
        }
    }

    // 7. Dismiss keyboard when overlays activate (modal mode only)
    LaunchedEffect(isOverlayActive, isSupportingPaneActive) {
        if (isOverlayActive && !isSupportingPaneActive) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    LaunchedEffect(editingUserMessageId) {
        if (editingUserMessageId != null) {
            try {
                inputFocusRequester.requestFocus()
            } catch (_: Throwable) {
            }
            keyboardController?.show()
        }
    }

    // Only intercept system Back to cancel edit mode once the soft keyboard is already closed,
    // so Back while typing closes the keyboard without discarding the edit session.
    BackHandler(enabled = editingUserMessageId != null && !isImeVisible) {
        dismissEditMode()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    when {
                        inArticleGraphicId != null -> {
                            inArticleGraphicId = null
                            true
                        }
                        activeOverlay != null -> {
                            activeOverlay = null
                            true
                        }
                        editingUserMessageId != null -> {
                            dismissEditMode()
                            true
                        }
                        else -> false
                    }
                } else false
            }
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(if (isSupportingPaneActive) 0.48f else 1f)
                    .fillMaxHeight()
                    .consumeWindowInsets(
                        if (isSupportingPaneActive) WindowInsets.safeDrawing.only(WindowInsetsSides.End)
                        else WindowInsets(0, 0, 0, 0)
                    )
            ) {
                ProvidePaneAdaptiveInfo(paneWidthDp = maxWidth, paneHeightDp = maxHeight) {
                    val paneAdaptiveInfo = LocalWindowAdaptiveInfo.current
                    Scaffold(
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentWindowInsets = TopAndHorizontalSafeInsets,
                        containerColor = MaterialTheme.colorScheme.surface,
                        topBar = {
                            AdaptiveTopAppBar(
                                title = {
                                    Text(
                                        text = conversationTitle.ifBlank { "Clinical Workspace" },
                                        style = LocalTextStyle.current.copy(
                                            fontWeight = FontWeight.Bold
                                        ),
                                        maxLines = if (paneAdaptiveInfo.isCompactHeight) 1 else 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                            subtitle = {
                                Text(
                                    text = "${config.provider.displayName} · ${config.model.ifBlank { "Default" }}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(
                                        imageVector = ClinRefIcons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back",
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            },
                            actions = {
                                if (onNavigateToSettings != null) {
                                    IconButton(
                                        onClick = onNavigateToSettings,
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(
                                            imageVector = ClinRefIcons.Filled.Settings,
                                            contentDescription = "AI Settings",
                                            tint = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            },
                            scrollBehavior = scrollBehavior,
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            )
                        )
                    }
                ) { padding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .consumeWindowInsets(padding)
                            .then(if (!isOverlayActive || isSupportingPaneActive) Modifier.imePadding() else Modifier)
                    ) {
                if (isLoadingConversation) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            } else if (chatItems.isEmpty() && !isLoadingOlder && activeAssistantId == null) {
                ChatEmptyState(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                )
            } else {
                CenteredReadableContainer {
                    val hasAssistantInPersisted = remember(chatItems, activeAssistantId) {
                        activeAssistantId != null && chatItems.any {
                            it is ChatListItem.Message && it.uiModel.id == activeAssistantId
                        }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .suppressTransientSelectAllContextMenu(),
                        contentPadding = PaddingValues(
                            top = 8.dp,
                            bottom = if (chatInputHeightDp > 0.dp) chatInputHeightDp + 16.dp else 88.dp
                        ),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Permanent top pagination slot while hasMoreMessages is true so
                            // toggling isLoadingOlder never shifts item indices by 1.
                            if (hasMoreMessages) {
                                item(key = ChatListKeys.TOP_PAGINATION_SLOT) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(36.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isLoadingOlder) {
                                            LoadingIndicator(
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            items(
                                items = chatItems,
                                key = { it.key }
                            ) { item ->
                                when (item) {
                                    is ChatListItem.Message -> ChatMessageItem(
                                        message = item.uiModel,
                                        isStreaming = false,
                                        isTurnSuccessful = item.isTurnSuccessful,
                                        onSourceClick = { ref ->
                                            if (ref.isGraphic) {
                                                handleGraphicSelected(ref.topicId)
                                            } else {
                                                handleNavigateToContent(ref.topicId, ref.sectionId.ifBlank { null })
                                            }
                                        },
                                        onCopyMessage = { content ->
                                            coroutineScope.launch {
                                                clipboard.setPlainText(content)
                                                snackbarHostState.showSnackbar("Copied content to workspace clipboard")
                                            }
                                        },
                                        onEditMessage = { msg ->
                                            editingUserMessageId = msg.id
                                            textFieldState.edit {
                                                replace(0, length, msg.content)
                                                placeCursorAtEnd()
                                            }
                                        },
                                        onRetryTurn = { id -> viewModel.retryTurn(id) }
                                    )

                                    is ChatListItem.ClinicalReferences -> ClinicalReferencesSection(
                                        articles = item.articles,
                                        tables = item.tables,
                                        onNavigateToContent = handleNavigateToContent,
                                        onGraphicSelected = handleGraphicSelected,
                                        modifier = Modifier.padding(horizontal = paneAdaptiveInfo.horizontalMargin)
                                    )
                                }
                            }

                            if (activeAssistantId != null && !hasAssistantInPersisted) {
                                item(key = activeAssistantId) {
                                    StreamingAssistantMessage(
                                        activeAssistantId = activeAssistantId!!,
                                        viewModel = viewModel,
                                        onSourceClick = { ref ->
                                            if (ref.isGraphic) {
                                                handleGraphicSelected(ref.topicId)
                                            } else {
                                                handleNavigateToContent(ref.topicId, ref.sectionId.ifBlank { null })
                                            }
                                        },
                                        onCopyMessage = { content ->
                                            coroutineScope.launch {
                                                clipboard.setPlainText(content)
                                                snackbarHostState.showSnackbar("Copied content to workspace clipboard")
                                            }
                                        }
                                    )
                                }
                            }

                            item(key = ChatListKeys.BOTTOM_ANCHOR) {
                                Spacer(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(1.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

            if (isSupportingPaneActive) {
                VerticalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant
                )
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(0.52f)
                        .fillMaxHeight()
                        .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))
                ) {
                    ProvidePaneAdaptiveInfo(paneWidthDp = maxWidth, paneHeightDp = maxHeight) {
                        movableArticlePane(
                            activeArticleOverlay,
                            Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }

        // Full-screen scrim covering TopAppBar, chat list, and any supporting pane while editing
        EditModeScrim(
            visible = editingUserMessageId != null,
            onDismiss = dismissEditMode
        )

        // Floating input bar, scroll FAB, and snackbar aligned over the chat pane above EditModeScrim
        Row(modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(if (isSupportingPaneActive) 0.48f else 1f)
                    .fillMaxHeight()
                    .windowInsetsPadding(
                        if (isSupportingPaneActive) WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
                        else HorizontalSafeInsets
                    )
                    .then(if (!isOverlayActive || isSupportingPaneActive) Modifier.imePadding() else Modifier)
            ) {
                ProvidePaneAdaptiveInfo(paneWidthDp = maxWidth, paneHeightDp = maxHeight) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                        SnackbarHost(
                            hostState = snackbarHostState,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )

                        // Remains visible during generation whenever the clinician has scrolled up
                        ScrollToBottomFAB(
                            visible = scrollController.showScrollToBottomFab && editingUserMessageId == null,
                            onClick = {
                                coroutineScope.launch {
                                    scrollController.scrollToBottom(animated = true)
                                }
                            },
                            modifier = Modifier.padding(bottom = 8.dp)
                        )

                        ChatInputBar(
                            state = textFieldState,
                            onSendMessage = { text ->
                                val trimmed = text.trim()
                                if (trimmed.isBlank()) return@ChatInputBar
                                val editId = editingUserMessageId
                                val accepted = if (editId != null) {
                                    viewModel.submitEditedMessage(editId, trimmed).also { ok ->
                                        if (ok) {
                                            editingUserMessageId = null
                                            focusManager.clearFocus()
                                            keyboardController?.hide()
                                        }
                                    }
                                } else {
                                    viewModel.sendMessage(trimmed).also { ok ->
                                        if (ok) {
                                            focusManager.clearFocus()
                                            keyboardController?.hide()
                                        }
                                    }
                                }
                                if (accepted) {
                                    textFieldState.clearText()
                                } else {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(
                                            message = "AI generation is currently in progress. Please wait for it to finish.",
                                            withDismissAction = true
                                        )
                                    }
                                }
                            },
                            onCancel = { viewModel.cancelGeneration() },
                            isGenerating = isGenerating,
                            isEditing = editingUserMessageId != null,
                            patientProfile = patientProfile,
                            focusRequester = inputFocusRequester,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged { chatInputHeightPx = it.height }
                        )
                        }
                    }
                }
            }

            if (isSupportingPaneActive) {
                Spacer(modifier = Modifier.weight(0.52f))
            }
        }

        if (!isSupportingPaneActive) {
            when (val overlay = activeOverlay) {
                is ChatOverlay.Article -> {
                    movableArticlePane(
                        overlay,
                        Modifier
                            .fillMaxSize()
                            .zIndex(100f)
                    )
                }
                is ChatOverlay.Graphic -> {
                    GraphicSheet(
                        graphicId = overlay.graphicId,
                        onDismiss = { activeOverlay = null }
                    )
                }
                null -> {}
            }
        }
    }
}

@Composable
private fun ArticleOverlayPane(
    overlay: ChatOverlay.Article,
    articleStoreOwner: ViewModelStoreOwner,
    inArticleGraphicId: String?,
    backEnabled: Boolean,
    onInArticleGraphicSelected: (String) -> Unit,
    onDismissInArticleGraphic: () -> Unit,
    onInArticleTopicSelected: (String, String?) -> Unit,
    onDismiss: () -> Unit,
    onNavigateToHome: () -> Unit,
    modifier: Modifier = Modifier
) {
    var pathwayStack by rememberSaveable(overlay.topicId) { mutableStateOf(emptyList<String>()) }
    val pathwayStoreOwners = remember(overlay.topicId) { mutableMapOf<String, ViewModelStoreOwner>() }
    DisposableEffect(pathwayStack) {
        val activeKeys = pathwayStack.mapIndexed { idx, pid -> "${idx + 1}:$pid" }.toSet()
        val staleKeys = pathwayStoreOwners.keys.filter { it !in activeKeys }
        staleKeys.forEach { key -> pathwayStoreOwners.remove(key)?.viewModelStore?.clear() }
        onDispose { }
    }
    DisposableEffect(overlay.topicId) {
        onDispose {
            pathwayStoreOwners.values.forEach { it.viewModelStore.clear() }
            pathwayStoreOwners.clear()
        }
    }

    val isCoveredBySubOverlay = inArticleGraphicId != null || pathwayStack.isNotEmpty()
    BackHandler(enabled = backEnabled && !isCoveredBySubOverlay) {
        onDismiss()
    }
    BackHandler(enabled = backEnabled && inArticleGraphicId == null && pathwayStack.isNotEmpty()) {
        pathwayStack = pathwayStack.dropLast(1)
    }
    BackHandler(enabled = backEnabled && inArticleGraphicId != null) {
        onDismissInArticleGraphic()
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides articleStoreOwner
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                ContentScreen(
                    topicId = overlay.topicId,
                    sectionId = overlay.sectionId,
                    isModal = true,
                    backEnabled = backEnabled && !isCoveredBySubOverlay,
                    onBack = onDismiss,
                    onHome = {
                        onDismiss()
                        onNavigateToHome()
                    },
                    onGraphicSelected = onInArticleGraphicSelected,
                    onPathwaySelected = { pid ->
                        if (pathwayStack.lastOrNull() != pid) {
                            pathwayStack = pathwayStack + pid
                        }
                    }
                )

                val activePathwayId = pathwayStack.lastOrNull()
                if (activePathwayId != null) {
                    val ownerKey = "${pathwayStack.size}:$activePathwayId"
                    val pathwayStoreOwner = pathwayStoreOwners.getOrPut(ownerKey) {
                        object : ViewModelStoreOwner {
                            override val viewModelStore = ViewModelStore()
                        }
                    }
                    CompositionLocalProvider(
                        LocalViewModelStoreOwner provides pathwayStoreOwner
                    ) {
                        com.clinref.app.ui.pathways.PathwayViewerScreen(
                            pathwayId = activePathwayId,
                            onBack = { pathwayStack = pathwayStack.dropLast(1) },
                            onHome = {
                                pathwayStack = emptyList()
                                onDismiss()
                                onNavigateToHome()
                            },
                            onOpenTopic = { tid, sid ->
                                pathwayStack = emptyList()
                                onInArticleTopicSelected(tid, sid)
                            },
                            onOpenGraphic = onInArticleGraphicSelected,
                            onOpenPathway = { nextId ->
                                if (pathwayStack.lastOrNull() != nextId) {
                                    pathwayStack = pathwayStack + nextId
                                }
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(10f)
                        )
                    }
                }

                inArticleGraphicId?.let { graphicId ->
                    GraphicSheet(
                        graphicId = graphicId,
                        onDismiss = onDismissInArticleGraphic
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatEmptyState(
    modifier: Modifier = Modifier
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = ClinRefIcons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "ClinRef Clinical Workspace",
            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "Evidence-based decision support powered by UpToDate clinical reference topics and calculators.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
    }
}

@Composable
private fun StreamingAssistantMessage(
    activeAssistantId: String,
    viewModel: ChatViewModel,
    onSourceClick: (TopicRef) -> Unit,
    onCopyMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    // Single atomic StateFlow collection (no torn reads across phase/steps/sources/text)
    val streamingState by viewModel.streamingUiState.collectAsStateWithLifecycle()

    ChatMessageItem(
        message = MessageUiModel(
            id = activeAssistantId,
            role = "assistant",
            content = streamingState.streamingText,
            timestamp = 0L
        ),
        isStreaming = true,
        streamingState = streamingState,
        onSourceClick = onSourceClick,
        onCopyMessage = onCopyMessage,
        modifier = modifier
    )
}

/**
 * Workaround for Compose Foundation bug b/519816995:
 * https://issuetracker.google.com/issues/519816995
 * "New Context Menu implementation flickers on item changes, showing 'select all' on disposing"
 *
 * When tapping outside a [androidx.compose.foundation.text.selection.SelectionContainer] to dismiss,
 * SelectionManager clears the selection a frame before ActionMode.finish() runs, causing Android to
 * briefly flash a "Select all"-only floating toolbar (Copy drops out, Select all stays eligible).
 *
 * Compose guarantees all [appendTextContextMenuComponents] run before any [filterTextContextMenuComponents]
 * on every menu build pass, and SelectionManager always emits [TextContextMenuKeys.CopyKey] before
 * [TextContextMenuKeys.SelectAllKey]. We use the append block to reset a per-pass flag and drop
 * [TextContextMenuKeys.SelectAllKey] whenever [TextContextMenuKeys.CopyKey] is absent, yielding an empty
 * menu on the dismiss frame while keeping Copy, Select all, and system actions (Share, Translate,
 * Web search, PROCESS_TEXT) intact while text is selected.
 *
 * Scoped to the message list only (must not wrap ChatInputBar). Safe to remove once upstream
 * b/519816995 is fixed in Compose Foundation.
 */
@Composable
private fun Modifier.suppressTransientSelectAllContextMenu(): Modifier {
    val sawCopyInCurrentPass = remember { booleanArrayOf(false) }
    return this
        .appendTextContextMenuComponents {
            sawCopyInCurrentPass[0] = false
        }
        .filterTextContextMenuComponents { component ->
            when (component.key) {
                TextContextMenuKeys.CopyKey -> {
                    sawCopyInCurrentPass[0] = true
                    true
                }
                TextContextMenuKeys.SelectAllKey -> sawCopyInCurrentPass[0]
                else -> true
            }
        }
}

@Composable
private fun EditModeScrim(
    visible: Boolean,
    onDismiss: () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec()),
        exit = fadeOut(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec())
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
                .semantics {
                    onClick(label = "Cancel editing") {
                        onDismiss()
                        true
                    }
                }
        )
    }
}
