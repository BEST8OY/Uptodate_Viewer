package com.clinref.app.ui.pathways

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clinref.app.domain.pathways.EvaluatedExtensionTrace
import com.clinref.app.domain.pathways.ExtensionCompletionStatus
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwayExtension
import com.clinref.app.domain.pathways.PathwayHtmlSanitizer
import com.clinref.app.domain.pathways.PathwayLinkReference
import com.clinref.app.domain.pathways.PathwayLinkTarget
import com.clinref.app.domain.pathways.PathwaySession
import com.clinref.app.domain.pathways.PathwaySessionSnapshot
import com.clinref.app.domain.pathways.ReviewPlanStep
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.BottomSafeInsetsExcludingIme
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.common.BackHandler
import com.clinref.app.ui.common.ClinRefErrorState
import com.clinref.app.ui.common.setPlainText
import com.clinref.app.ui.icons.ClinRefIcons
import org.koin.compose.viewmodel.koinViewModel

private const val RES_SECTION = "section"
private const val RES_AUTHORS = "utd-authors"
private const val RES_GRAPHIC = "utd-Graphic"
private const val RES_PATHWAY = "utd-Pathway"
private const val RES_POPUP = "infoPopup"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PathwayViewerScreen(
    pathwayId: String,
    onBack: () -> Unit,
    onHome: () -> Unit,
    onOpenTopic: (topicId: String, sectionId: String?) -> Unit,
    onOpenGraphic: (graphicId: String) -> Unit,
    onOpenPathway: (pathwayId: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PathwayViewerViewModel = koinViewModel()
) {
    LaunchedEffect(pathwayId) {
        viewModel.open(pathwayId)
    }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    // Check pane width (not outer window width) so split supporting panes don't crush two columns.
    val useTwoPane = adaptiveInfo.widthDp >= AdaptiveTokens.BreakpointWidthExpanded && !adaptiveInfo.isCompactHeight
    var selectedTab by rememberSaveable(pathwayId) { mutableIntStateOf(0) }
    var showRestartDialog by remember { mutableStateOf(false) }
    var showAbbreviationsSheet by remember { mutableStateOf(false) }
    var showReviewPlanSheet by remember { mutableStateOf(false) }

    val stepListState = rememberLazyListState()
    var savedScale by remember(pathwayId) { mutableFloatStateOf(0.85f) }
    var savedOffset by remember(pathwayId) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(uiState.noticeMessage) {
        val msg = uiState.noticeMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.dismissNotice()
    }

    LaunchedEffect(uiState.snapshot?.currentNodeId) {
        stepListState.scrollToItem(0)
    }

    BackHandler(
        enabled = uiState.activePopup != null || showRestartDialog || showAbbreviationsSheet || showReviewPlanSheet
    ) {
        when {
            showRestartDialog -> showRestartDialog = false
            showAbbreviationsSheet -> showAbbreviationsSheet = false
            showReviewPlanSheet -> showReviewPlanSheet = false
            else -> viewModel.dismissPopup()
        }
    }

    val openReviewPlan: () -> Unit = {
        if (useTwoPane) showReviewPlanSheet = true else selectedTab = 2
    }

    val copyReviewPlan: () -> Unit = {
        val session = viewModel.getSession()
        if (session != null) {
            val text = session.formatReviewPlanPlainText()
            if (text.isNotBlank()) {
                clipboard.setPlainText(text)
                viewModel.showNotice("Review plan copied")
            }
        }
    }

    val handleLinkClick: (PathwayLinkReference) -> Unit = { ref ->
        when (val target = viewModel.resolveLink(ref)) {
            is PathwayLinkTarget.NativeTopic -> onOpenTopic(target.topicId, target.sectionId)
            is PathwayLinkTarget.NativeGraphic -> onOpenGraphic(target.graphicId)
            is PathwayLinkTarget.NativePathway -> {
                if (target.pathwayId != pathwayId) onOpenPathway(target.pathwayId)
            }
            is PathwayLinkTarget.InfoPopup -> viewModel.showPopup(target)
            is PathwayLinkTarget.Unavailable -> viewModel.showNotice(target.reason)
            is PathwayLinkTarget.BlockedExternal -> viewModel.showNotice("External link blocked offline: ${target.url}")
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(TopAndHorizontalSafeInsets),
        contentWindowInsets = BottomSafeInsetsExcludingIme,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = uiState.document?.title ?: "Pathway",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)) {
                        Icon(ClinRefIcons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    val notifCount = uiState.document?.notifications?.size ?: 0
                    if (notifCount > 0) {
                        IconButton(
                            onClick = {
                                val nextShow = !uiState.showNotifications
                                viewModel.toggleNotifications(nextShow)
                                if (nextShow && !useTwoPane) selectedTab = 0
                            },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = ClinRefIcons.Filled.Info,
                                contentDescription = if (uiState.showNotifications) "Hide clinical updates" else "Show clinical updates ($notifCount)",
                                tint = if (uiState.showNotifications) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (useTwoPane && uiState.document != null) {
                        IconButton(
                            onClick = { showReviewPlanSheet = true },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(ClinRefIcons.Filled.Description, contentDescription = "Review plan")
                        }
                    }
                    if (uiState.document?.abbreviationsResource != null) {
                        IconButton(
                            onClick = { showAbbreviationsSheet = true },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(ClinRefIcons.AutoMirrored.Filled.MenuBook, contentDescription = "Abbreviations")
                        }
                    }
                    IconButton(onClick = { showRestartDialog = true }, modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)) {
                        Icon(ClinRefIcons.Filled.Refresh, contentDescription = "Restart pathway")
                    }
                    IconButton(onClick = onHome, modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)) {
                        Icon(ClinRefIcons.Filled.Home, contentDescription = "Home")
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
        ) {
            val doc = uiState.document
            val snap = uiState.snapshot
            val graph = uiState.graph
            val session = viewModel.getSession()

            when {
                uiState.isLoading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                    }
                }
                uiState.error != null || doc == null || snap == null || graph == null || session == null -> {
                    ClinRefErrorState(
                        message = uiState.error ?: "Unable to open pathway.",
                        onRetry = { viewModel.open(pathwayId) }
                    )
                }
                useTwoPane -> {
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1.05f).fillMaxHeight()) {
                            PathwayFlowchartCanvas(
                                graph = graph,
                                snapshot = snap,
                                initialScale = savedScale,
                                initialOffset = savedOffset,
                                onViewportChanged = { sc, off ->
                                    savedScale = sc
                                    savedOffset = off
                                },
                                onNodeClick = viewModel::jumpToNode
                            )
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        StepPanel(
                            document = doc,
                            session = session,
                            snapshot = snap,
                            extensionTraces = uiState.extensionTraces,
                            showNotifications = uiState.showNotifications,
                            listState = stepListState,
                            onLinkClick = handleLinkClick,
                            onOpenReviewPlan = openReviewPlan,
                            viewModel = viewModel,
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        )
                    }
                }
                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        PrimaryTabRow(selectedTabIndex = selectedTab) {
                            Tab(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                text = { Text("Step") }
                            )
                            Tab(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                text = { Text("Flowchart") }
                            )
                            Tab(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                text = { Text("Review plan") }
                            )
                        }
                        when (selectedTab) {
                            0 -> StepPanel(
                                document = doc,
                                session = session,
                                snapshot = snap,
                                extensionTraces = uiState.extensionTraces,
                                showNotifications = uiState.showNotifications,
                                listState = stepListState,
                                onLinkClick = handleLinkClick,
                                onOpenReviewPlan = openReviewPlan,
                                viewModel = viewModel,
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                            1 -> PathwayFlowchartCanvas(
                                graph = graph,
                                snapshot = snap,
                                initialScale = savedScale,
                                initialOffset = savedOffset,
                                onViewportChanged = { sc, off ->
                                    savedScale = sc
                                    savedOffset = off
                                },
                                onNodeClick = { nodeId ->
                                    viewModel.jumpToNode(nodeId)
                                    selectedTab = 0
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                            )
                            else -> {
                                val planSteps = remember(doc, snap) { session.buildReviewPlan() }
                                ReviewPlanContent(
                                    steps = planSteps,
                                    variables = snap.variables,
                                    onLinkClick = handleLinkClick,
                                    onJumpToStep = { nodeId ->
                                        viewModel.jumpToNode(nodeId)
                                        selectedTab = 0
                                    },
                                    onCopyPlan = copyReviewPlan,
                                    modifier = Modifier.weight(1f).fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRestartDialog) {
        AlertDialog(
            onDismissRequest = { showRestartDialog = false },
            title = { Text("Restart pathway?") },
            text = { Text("This clears your current progress and entered calculator/checklist values.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestartDialog = false
                        viewModel.restart()
                    }
                ) {
                    Text("Restart")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    uiState.activePopup?.let { popup ->
        ModalBottomSheet(onDismissRequest = viewModel::dismissPopup) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = popup.title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                )
                PathwayHtmlContent(
                    html = popup.htmlContent,
                    variables = uiState.snapshot?.variables.orEmpty(),
                    onLinkClick = { ref ->
                        viewModel.dismissPopup()
                        handleLinkClick(ref)
                    }
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showAbbreviationsSheet) {
        val abbr = uiState.document?.abbreviationsResource
        if (abbr != null) {
            ModalBottomSheet(onDismissRequest = { showAbbreviationsSheet = false }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Abbreviations",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    PathwayHtmlContent(
                        html = abbr.content,
                        variables = uiState.snapshot?.variables.orEmpty(),
                        onLinkClick = { ref ->
                            showAbbreviationsSheet = false
                            handleLinkClick(ref)
                        }
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    if (showReviewPlanSheet) {
        val doc = uiState.document
        val snap = uiState.snapshot
        val session = viewModel.getSession()
        if (doc != null && snap != null && session != null) {
            val planSteps = remember(doc, snap) { session.buildReviewPlan() }
            ModalBottomSheet(onDismissRequest = { showReviewPlanSheet = false }) {
                ReviewPlanContent(
                    steps = planSteps,
                    variables = snap.variables,
                    onLinkClick = { ref ->
                        showReviewPlanSheet = false
                        handleLinkClick(ref)
                    },
                    onJumpToStep = { nodeId ->
                        showReviewPlanSheet = false
                        viewModel.jumpToNode(nodeId)
                    },
                    onCopyPlan = copyReviewPlan,
                    title = "Review plan",
                    modifier = Modifier.fillMaxWidth().height(520.dp)
                )
            }
        }
    }
}

@Composable
private fun StepPanel(
    document: PathwayDocument,
    session: PathwaySession,
    snapshot: PathwaySessionSnapshot,
    extensionTraces: Map<String, EvaluatedExtensionTrace>,
    showNotifications: Boolean,
    listState: LazyListState,
    onLinkClick: (PathwayLinkReference) -> Unit,
    onOpenReviewPlan: () -> Unit,
    viewModel: PathwayViewerViewModel,
    modifier: Modifier = Modifier
) {
    val currentNode = document.contentNode(snapshot.currentNodeId)
    val outgoingLinks = remember(document, snapshot.currentNodeId) {
        session.getOutgoingLinks(snapshot.currentNodeId).distinctBy { it.id }
    }
    val visibleExtensions = remember(document, snapshot.currentNodeId, snapshot.variables) {
        session.getVisibleExtensionLinks(snapshot.currentNodeId).distinctBy { it.id }
    }
    val allInteractiveDone = remember(visibleExtensions, extensionTraces, snapshot.extensionStates, document) {
        visibleExtensions.all { extLink ->
            val ext = document.extensionNode(extLink.to)?.extension ?: return@all true
            if (ext is PathwayExtension.Content) return@all true
            val status = extensionTraces[ext.id]?.status ?: session.getExtensionState(ext.id).status
            status == ExtensionCompletionStatus.COMPLETED || status == ExtensionCompletionStatus.SKIPPED
        }
    }
    val matchedAutoLink = remember(outgoingLinks, snapshot.variables) {
        outgoingLinks.firstOrNull { PathwaySession.shouldAutoRoute(it, snapshot.variables) }
    }
    val linksToShow = remember(currentNode, outgoingLinks, allInteractiveDone, matchedAutoLink) {
        when {
            currentNode == null || outgoingLinks.isEmpty() -> emptyList()
            !currentNode.hideQuestionAnswersBlock -> outgoingLinks
            !allInteractiveDone -> emptyList()
            matchedAutoLink != null -> listOf(matchedAutoLink)
            else -> outgoingLinks
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.imePadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 72.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (showNotifications && document.notifications.isNotEmpty()) {
            val notifs = document.notifications.distinctBy { it.resourceId }
            items(notifs, key = { "notif_${it.resourceId}" }) { notif ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = PathwayHtmlSanitizer.stripToPlainText(notif.title).ifBlank { "Clinical Update" },
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        PathwayHtmlContent(
                            html = notif.content,
                            variables = snapshot.variables,
                            onLinkClick = onLinkClick,
                            baseTextStyle = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        item(key = "nav_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Step ${snapshot.activePathNodeIds.size}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                if (snapshot.activePathNodeIds.size > 1) {
                    OutlinedButton(
                        onClick = { viewModel.goBackStep() },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(ClinRefIcons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Previous step")
                    }
                }
            }
        }

        if (currentNode != null && currentNode.title.isNotBlank()) {
            item(key = "title_${currentNode.id}") {
                val titleHtml = remember(currentNode.title) {
                    PathwayHtmlSanitizer.collapseFlowchartBreaks(currentNode.title)
                }
                PathwayHtmlContent(
                    html = titleHtml,
                    variables = snapshot.variables,
                    onLinkClick = onLinkClick,
                    baseTextStyle = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        lineHeight = 26.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            }
        }

        items(visibleExtensions, key = { "ext_${it.id}" }) { extLink ->
            val extNode = document.extensionNode(extLink.to) ?: return@items
            val ext = extNode.extension
            val runState = session.getExtensionState(ext.id)
            val trace = extensionTraces[ext.id] ?: session.evaluateExtension(ext)
            PathwayExtensionCard(
                extension = ext,
                titleOverride = extLink.title.ifBlank { extNode.title },
                runState = runState,
                trace = trace,
                variables = snapshot.variables,
                onLinkClick = onLinkClick,
                onSelectRadio = { innerId, optId -> viewModel.selectRadioOption(ext, innerId, optId) },
                onToggleMulti = { innerId, optId -> viewModel.toggleMultiOption(ext, innerId, optId) },
                onInputChange = { innerId, value -> viewModel.updateInputValue(ext, innerId, value) },
                onSelectMatrix = { innerId, rowId, respVal -> viewModel.selectMatrixResponse(ext, innerId, rowId, respVal) },
                onSkip = { viewModel.skipExtension(ext) },
                onReset = { viewModel.resetExtension(ext) }
            )
        }

        if (currentNode != null && linksToShow.isNotEmpty()) {
            if (!currentNode.hideQuestionAnswersBlock) {
                item(key = "question_header_${currentNode.id}") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (visibleExtensions.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        if (currentNode.questionForChildren.isNotBlank()) {
                            val questionHtml = remember(currentNode.questionForChildren) {
                                PathwayHtmlSanitizer.collapseFlowchartBreaks(currentNode.questionForChildren)
                            }
                            PathwayHtmlContent(
                                html = questionHtml,
                                variables = snapshot.variables,
                                onLinkClick = onLinkClick,
                                baseTextStyle = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                            )
                        } else if (linksToShow.size > 1) {
                            Text(
                                text = "Select next step",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                            )
                        }
                    }
                }
            }

            items(linksToShow, key = { "link_${it.id}" }) { link ->
                val isSelected = snapshot.selectedLinkByNode[currentNode.id] == link.id
                val candidateLabel = link.title.ifBlank { link.shortLabel }
                val rawLabelHtml = if (PathwayHtmlSanitizer.stripToPlainText(candidateLabel).equals("Fill in Option Label", ignoreCase = true)) {
                    "Continue"
                } else {
                    candidateLabel.ifBlank { "Continue" }
                }
                val labelHtml = remember(rawLabelHtml) {
                    PathwayHtmlSanitizer.collapseFlowchartBreaks(rawLabelHtml)
                }
                if (linksToShow.size == 1) {
                    FilledTonalButton(
                        onClick = { viewModel.selectContentLink(link.id) },
                        modifier = Modifier.fillMaxWidth().pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Text(PathwayHtmlSanitizer.stripToPlainText(labelHtml).ifBlank { "Continue" })
                        Spacer(Modifier.width(8.dp))
                        Icon(ClinRefIcons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(
                            1.dp,
                            if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { viewModel.selectContentLink(link.id) }
                            .pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                PathwayHtmlContent(
                                    html = labelHtml,
                                    variables = snapshot.variables,
                                    onLinkClick = onLinkClick,
                                    baseTextStyle = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                )
                            }
                            Icon(
                                imageVector = ClinRefIcons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        } else if (currentNode != null && outgoingLinks.isEmpty()) {
            item(key = "end_card") {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = ClinRefIcons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "End of pathway branch",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(
                            onClick = onOpenReviewPlan,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Text("Review plan")
                        }
                    }
                }
            }
        }

        if (currentNode != null && currentNode.displayedResourceIds.isNotEmpty()) {
            val resources = currentNode.displayedResourceIds
                .distinct()
                .mapNotNull { document.resources[it] }
                .filter { it.resourceType != RES_SECTION && it.resourceType != RES_AUTHORS }
                .distinctBy { it.resourceId }
            if (resources.isNotEmpty()) {
                item(key = "refs_header") {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = "References",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                items(resources, key = { "res_${it.resourceId}" }) { res ->
                    val label = PathwayHtmlSanitizer.stripToPlainText(res.title.ifBlank { res.text })
                        .ifBlank { res.resourceType }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                onLinkClick(
                                    PathwayLinkReference(
                                        href = res.url,
                                        resourceId = res.resourceId,
                                        label = label,
                                        isPopup = res.resourceType == RES_POPUP
                                    )
                                )
                            }
                            .pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = when (res.resourceType) {
                                    RES_GRAPHIC -> ClinRefIcons.Filled.Image
                                    RES_PATHWAY -> ClinRefIcons.Filled.AccountTree
                                    else -> ClinRefIcons.AutoMirrored.Filled.Article
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewPlanContent(
    steps: List<ReviewPlanStep>,
    variables: Map<String, com.clinref.app.domain.pathways.PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    onJumpToStep: (String) -> Unit,
    onCopyPlan: () -> Unit,
    title: String? = null,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 72.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "plan_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title ?: "Decision path (${steps.size} ${if (steps.size == 1) "step" else "steps"})",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    if (title != null) {
                        Text(
                            text = "${steps.size} ${if (steps.size == 1) "step" else "steps"} reviewed",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                OutlinedButton(
                    onClick = onCopyPlan,
                    enabled = steps.isNotEmpty(),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Icon(ClinRefIcons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy")
                }
            }
        }

        if (steps.isEmpty()) {
            item(key = "plan_empty") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "No decisions recorded yet. Answer a step, complete a calculator or order set, or reach a recommendation to build your review plan.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        items(steps, key = { "plan_${it.stepNumber}_${it.nodeId}" }) { step ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (step.isCurrentStep) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                contentColor = if (step.isCurrentStep) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = if (step.isCurrentStep) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onJumpToStep(step.nodeId) }
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (step.isCurrentStep) "Step ${step.stepNumber} · Current" else "Step ${step.stepNumber}",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary
                        )
                        Icon(
                            imageVector = ClinRefIcons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Jump to step ${step.stepNumber}",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (step.titleHtml.isNotBlank()) {
                        PathwayHtmlContent(
                            html = step.titleHtml,
                            variables = variables,
                            onLinkClick = onLinkClick,
                            baseTextStyle = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }

                    step.selectedAnswerHtml?.let { answerHtml ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = "Selected:",
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                PathwayHtmlContent(
                                    html = answerHtml,
                                    variables = variables,
                                    onLinkClick = onLinkClick,
                                    baseTextStyle = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    step.summaryItems.forEach { summaryItem ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            summaryItem.label?.let { lbl ->
                                Text(
                                    text = lbl,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            PathwayHtmlContent(
                                html = summaryItem.htmlContent,
                                variables = variables,
                                onLinkClick = onLinkClick,
                                baseTextStyle = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}
