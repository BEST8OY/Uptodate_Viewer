package com.clinref.app.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clinref.app.domain.ai.AiConfiguration
import com.clinref.app.domain.ai.AiProvider
import com.clinref.app.domain.ai.ProviderSettings
import com.clinref.app.domain.embeddings.EmbeddingPackStatus
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.BottomAndHorizontalSafeInsetsExcludingIme
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.common.AdaptiveTopAppBar
import com.clinref.app.ui.common.nonBouncyExitSpring
import com.clinref.app.ui.icons.ClinRefIcons
import kotlin.math.abs
import kotlin.math.roundToInt
import org.koin.compose.viewmodel.koinViewModel

/**
 * Stateful single-screen AI & Retrieval settings entry point.
 */
@Composable
fun AiSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = koinViewModel()
) {
    val configuration by viewModel.configuration.collectAsStateWithLifecycle()
    val apiKey by viewModel.apiKey.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val hasUnsavedChanges by viewModel.hasUnsavedChanges.collectAsStateWithLifecycle()
    val embeddingPackStatus by viewModel.embeddingPackStatus.collectAsStateWithLifecycle()

    AiSettingsContent(
        configuration = configuration,
        apiKey = apiKey,
        availableModels = availableModels,
        testResult = testResult,
        isSaving = isSaving,
        hasUnsavedChanges = hasUnsavedChanges,
        onBack = onBack,
        onSave = { viewModel.save(onSaved = onBack) },
        onDiscard = { viewModel.discard() },
        onTestConnection = { viewModel.testConnection() },
        onUpdateProvider = { viewModel.updateProvider(it) },
        onUpdateModel = { viewModel.updateModel(it) },
        onUpdateApiKey = { viewModel.updateApiKey(it) },
        onUpdateBaseUrl = { viewModel.updateBaseUrl(it) },
        onUpdateTemperature = { viewModel.updateTemperature(it) },
        onUpdateMaxTokens = { viewModel.updateMaxTokens(it) },
        onUpdateProviderSettings = { viewModel.updateProviderSettings(it) },
        onUpdatePlannerModel = { viewModel.updatePlannerModel(it) },
        onUpdatePlannerThinkingLevel = { viewModel.updatePlannerThinkingLevel(it) },
        embeddingPackStatus = embeddingPackStatus,
        onRefreshEmbeddingStatus = { viewModel.refreshEmbeddingPackStatus() },
        modifier = modifier
    )
}

/**
 * Single-screen Material 3 Expressive settings UI:
 * - Collapsing top bar + Live Setup Hero Card with inline connection test
 * - Segmented settings groups (Provider & Access, Model & Reasoning, Retrieval & Index)
 * - Progressive disclosure for Query Planner and Advanced Tuning
 * - Floating dirty-state Save/Discard pill bar (shown only when modified)
 * - Adaptive 2-column split on expanded widths (tablets/foldables/desktop)
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AiSettingsContent(
    configuration: AiConfiguration,
    apiKey: String,
    availableModels: List<String>,
    testResult: SettingsViewModel.TestResult?,
    isSaving: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onTestConnection: () -> Unit,
    onUpdateProvider: (AiProvider) -> Unit,
    onUpdateModel: (String) -> Unit,
    onUpdateApiKey: (String) -> Unit,
    onUpdateBaseUrl: (String) -> Unit,
    onUpdateTemperature: (Float) -> Unit,
    onUpdateMaxTokens: (Int) -> Unit,
    onUpdateProviderSettings: (ProviderSettings) -> Unit,
    modifier: Modifier = Modifier,
    onUpdatePlannerModel: (String) -> Unit = {},
    onUpdatePlannerThinkingLevel: (String?) -> Unit = {},
    hasUnsavedChanges: Boolean = true,
    onDiscard: () -> Unit = {},
    embeddingPackStatus: EmbeddingPackStatus = EmbeddingPackStatus.UNAVAILABLE,
    onRefreshEmbeddingStatus: () -> Unit = {}
) {
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var showModelSheet by rememberSaveable { mutableStateOf(false) }
    var isPlannerExpanded by rememberSaveable { mutableStateOf(false) }
    var isAdvancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showCustomTempSlider by rememberSaveable { mutableStateOf(false) }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val isTwoColumn = adaptiveInfo.isExpanded

    val maxTokensState = rememberSyncedTextFieldState(
        value = configuration.maxTokens.toString(),
        onValueChange = { text ->
            val parsed = text.toIntOrNull()
            if (parsed != null && parsed in 256..131_072) {
                onUpdateMaxTokens(parsed)
            }
        },
        resetKey = configuration.provider
    )
    val maxTokensText = maxTokensState.text.toString()
    val parsedTokens = maxTokensText.toIntOrNull()
    val isTokensOutOfRange = maxTokensText.isNotEmpty() && (parsedTokens == null || parsedTokens !in 256..131_072)
    val isSaveEnabled = !isSaving && !isTokensOutOfRange && maxTokensText.isNotEmpty()

    if (showModelSheet) {
        ModelSelectionSheet(
            currentModel = configuration.model,
            availableModels = availableModels,
            onModelSelected = onUpdateModel,
            onDismiss = { showModelSheet = false }
        )
    }

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = TopAndHorizontalSafeInsets,
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            AdaptiveTopAppBar(
                title = {
                    Text(
                        text = "AI & Retrieval",
                        maxLines = if (adaptiveInfo.isCompactHeight) 1 else 2
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = ClinRefIcons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Navigate back"
                        )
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
                .imePadding()
        ) {
            val bottomContentPad = if (hasUnsavedChanges) 104.dp else 28.dp

            val heroContent: @Composable () -> Unit = {
                SetupHeroCard(
                    configuration = configuration,
                    testResult = testResult,
                    embeddingPackStatus = embeddingPackStatus,
                    onTestConnection = onTestConnection
                )
            }

            val indexAndPrivacyContent: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    OfflineIndexCard(
                        status = embeddingPackStatus,
                        onRefresh = onRefreshEmbeddingStatus
                    )
                    PrivacyFooterNote(isLocal = configuration.provider == AiProvider.OLLAMA)
                }
            }

            val formGroupsContent: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    // 1. Provider & Access
                    ProviderAccessGroup(
                        configuration = configuration,
                        apiKey = apiKey,
                        showApiKey = showApiKey,
                        onToggleApiKeyVisibility = { showApiKey = !showApiKey },
                        onUpdateProvider = onUpdateProvider,
                        onUpdateBaseUrl = onUpdateBaseUrl,
                        onUpdateApiKey = onUpdateApiKey
                    )

                    // 2. Model & Reasoning
                    ModelReasoningGroup(
                        configuration = configuration,
                        onOpenModelSheet = { showModelSheet = true },
                        onUpdateProviderSettings = onUpdateProviderSettings
                    )

                    // 3. Retrieval Planner (collapsible segmented item)
                    RetrievalPlannerGroup(
                        configuration = configuration,
                        expanded = isPlannerExpanded,
                        onToggleExpand = { isPlannerExpanded = !isPlannerExpanded },
                        onUpdatePlannerModel = onUpdatePlannerModel,
                        onUpdatePlannerThinkingLevel = onUpdatePlannerThinkingLevel
                    )

                    // 4. Advanced Tuning (collapsed by default)
                    AdvancedTuningGroup(
                        configuration = configuration,
                        maxTokensState = maxTokensState,
                        isTokensOutOfRange = isTokensOutOfRange,
                        expanded = isAdvancedExpanded,
                        onToggleExpand = { isAdvancedExpanded = !isAdvancedExpanded },
                        showCustomTempSlider = showCustomTempSlider,
                        onToggleCustomTempSlider = { showCustomTempSlider = !showCustomTempSlider },
                        onUpdateTemperature = onUpdateTemperature,
                        onUpdateMaxTokens = onUpdateMaxTokens
                    )
                }
            }

            if (isTwoColumn) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Row(
                        modifier = Modifier
                            .widthIn(max = 1120.dp)
                            .fillMaxSize()
                            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.42f)
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = bottomContentPad),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            heroContent()
                            indexAndPrivacyContent()
                        }
                        Column(
                            modifier = Modifier
                                .weight(0.58f)
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = bottomContentPad)
                        ) {
                            formGroupsContent()
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = AdaptiveTokens.MaxFormWidth)
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 12.dp)
                            .padding(bottom = bottomContentPad),
                        verticalArrangement = Arrangement.spacedBy(20.dp)
                    ) {
                        heroContent()
                        formGroupsContent()
                        indexAndPrivacyContent()
                    }
                }
            }

            // Floating dirty-state pill bar: appears only when changes exist.
            AnimatedVisibility(
                visible = hasUnsavedChanges,
                enter = slideInVertically(
                    initialOffsetY = { it },
                    animationSpec = MaterialTheme.motionScheme.fastSpatialSpec()
                ) + fadeIn(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()),
                exit = slideOutVertically(
                    targetOffsetY = { it },
                    animationSpec = nonBouncyExitSpring()
                ) + fadeOut(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(BottomAndHorizontalSafeInsetsExcludingIme)
                    .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 16.dp)
            ) {
                FloatingSaveToolbar(
                    isSaving = isSaving,
                    isSaveEnabled = isSaveEnabled,
                    onDiscard = onDiscard,
                    onSave = onSave
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SetupHeroCard(
    configuration: AiConfiguration,
    testResult: SettingsViewModel.TestResult?,
    embeddingPackStatus: EmbeddingPackStatus,
    onTestConnection: () -> Unit
) {
    val isLocal = configuration.provider == AiProvider.OLLAMA
    val isVerified = testResult is SettingsViewModel.TestResult.Success
    val isFailed = testResult is SettingsViewModel.TestResult.Error
    val isTesting = testResult is SettingsViewModel.TestResult.Loading

    val containerColor by animateColorAsState(
        targetValue = when {
            isFailed -> MaterialTheme.colorScheme.errorContainer
            isVerified -> MaterialTheme.colorScheme.primaryContainer
            isLocal -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "hero_container"
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            isFailed -> MaterialTheme.colorScheme.onErrorContainer
            isVerified -> MaterialTheme.colorScheme.onPrimaryContainer
            isLocal -> MaterialTheme.colorScheme.onTertiaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "hero_content"
    )
    val badgeShape = when {
        isVerified -> MaterialShapes.Cookie9Sided.toShape()
        isLocal -> MaterialShapes.SoftBurst.toShape()
        else -> MaterialShapes.Circle.toShape()
    }
    val badgeColor = when {
        isFailed -> MaterialTheme.colorScheme.error
        isVerified -> MaterialTheme.colorScheme.primary
        isLocal -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val badgeIconTint = when {
        isFailed -> MaterialTheme.colorScheme.onError
        isVerified -> MaterialTheme.colorScheme.onPrimary
        isLocal -> MaterialTheme.colorScheme.onTertiary
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }

    val indexSummary = when {
        embeddingPackStatus.isAvailable && !embeddingPackStatus.isStale -> "Hybrid index ready"
        embeddingPackStatus.isAvailable && embeddingPackStatus.isStale -> "Index needs rebuild"
        else -> "Lexical search active"
    }

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = nonBouncyExitSpring())
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(badgeShape)
                        .background(badgeColor),
                    contentAlignment = Alignment.Center
                ) {
                    if (isTesting) {
                        ContainedLoadingIndicator(
                            modifier = Modifier.size(34.dp),
                            containerColor = badgeColor,
                            indicatorColor = badgeIconTint
                        )
                    } else {
                        Icon(
                            imageVector = when {
                                isFailed -> ClinRefIcons.Filled.Error
                                isVerified -> ClinRefIcons.Filled.CheckCircle
                                isLocal -> ClinRefIcons.Filled.Security
                                else -> ClinRefIcons.Filled.AutoAwesome
                            },
                            contentDescription = null,
                            tint = badgeIconTint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = configuration.model.ifBlank { "Choose a model" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${configuration.provider.displayName} · $indexSummary",
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                FilledTonalButton(
                    onClick = onTestConnection,
                    enabled = !isTesting,
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.pointerHoverIcon(if (!isTesting) PointerIcon.Hand else PointerIcon.Default)
                ) {
                    val fastEffects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                    AnimatedContent(
                        targetState = testResult,
                        transitionSpec = {
                            fadeIn(fastEffects) togetherWith fadeOut(fastEffects)
                        },
                        label = "test_button_label"
                    ) { state ->
                        Text(
                            text = when (state) {
                                SettingsViewModel.TestResult.Loading -> "Testing…"
                                is SettingsViewModel.TestResult.Success -> "Verified"
                                is SettingsViewModel.TestResult.Error -> "Retry"
                                null -> "Test"
                            },
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (testResult is SettingsViewModel.TestResult.Error) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = testResult.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroPill(
                        label = if (isLocal) "On-device private" else "Cloud · Key encrypted",
                        containerColor = contentColor.copy(alpha = 0.10f),
                        contentColor = contentColor
                    )
                    if (isVerified) {
                        HeroPill(
                            label = "Connected",
                            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                            contentColor = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroPill(
    label: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Surface(
        shape = CircleShape,
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProviderAccessGroup(
    configuration: AiConfiguration,
    apiKey: String,
    showApiKey: Boolean,
    onToggleApiKeyVisibility: () -> Unit,
    onUpdateProvider: (AiProvider) -> Unit,
    onUpdateBaseUrl: (String) -> Unit,
    onUpdateApiKey: (String) -> Unit
) {
    val showBaseUrl = configuration.provider == AiProvider.OLLAMA ||
        configuration.provider == AiProvider.OPENROUTER ||
        configuration.provider == AiProvider.MISTRAL
    val showApiKeyField = configuration.provider != AiProvider.OLLAMA
    val itemCount = 1 + (if (showBaseUrl || showApiKeyField) 1 else 0)

    SegmentedSettingsGroup(title = "Provider & Access") {
        SegmentedSurfaceItem(shape = segmentedItemShape(0, itemCount)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "AI Provider",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                ProviderConnectedGrid(
                    selectedProvider = configuration.provider,
                    onProviderSelected = onUpdateProvider
                )
            }
        }

        if (showBaseUrl || showApiKeyField) {
            SegmentedSurfaceItem(shape = segmentedItemShape(1, itemCount)) {
                Column(
                    modifier = Modifier.animateContentSize(animationSpec = nonBouncyExitSpring()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (showApiKeyField) {
                        ApiKeyField(
                            value = apiKey,
                            onValueChange = onUpdateApiKey,
                            label = "API Key",
                            visible = showApiKey,
                            onToggleVisibility = onToggleApiKeyVisibility
                        )
                    }
                    if (showBaseUrl) {
                        val baseUrlState = rememberSyncedTextFieldState(
                            value = configuration.baseUrl,
                            onValueChange = onUpdateBaseUrl,
                            resetKey = configuration.provider
                        )
                        OutlinedTextField(
                            state = baseUrlState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = { Text("Server URL") },
                            placeholder = {
                                Text(
                                    when (configuration.provider) {
                                        AiProvider.OLLAMA -> "http://localhost:11434"
                                        AiProvider.MISTRAL -> "https://api.mistral.ai"
                                        else -> "https://openrouter.ai/api/v1"
                                    }
                                )
                            },
                            supportingText = {
                                Text(
                                    if (configuration.provider == AiProvider.OLLAMA) {
                                        "Runs locally — data never leaves your device."
                                    } else {
                                        "Leave blank for the provider's default endpoint."
                                    }
                                )
                            },
                            shape = MaterialTheme.shapes.medium,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProviderConnectedGrid(
    selectedProvider: AiProvider,
    onProviderSelected: (AiProvider) -> Unit
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val columns = if (adaptiveInfo.isCompact) 2 else 3
    val rows = remember(columns) { AiProvider.entries.chunked(columns) }
    val colors = ToggleButtonDefaults.colors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        checkedContainerColor = MaterialTheme.colorScheme.primary,
        checkedContentColor = MaterialTheme.colorScheme.onPrimary
    )

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { rowProviders ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
            ) {
                rowProviders.forEachIndexed { colIndex, provider ->
                    val isSelected = selectedProvider == provider
                    val shapes = when {
                        rowProviders.size == 1 -> ToggleButtonDefaults.shapesFor(ToggleButtonDefaults.size)
                        colIndex == 0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        colIndex == rowProviders.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    }
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = { if (it || !isSelected) onProviderSelected(provider) },
                        shapes = shapes,
                        colors = colors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .semantics {
                                role = Role.RadioButton
                                contentDescription = if (provider == AiProvider.OLLAMA) {
                                    "${provider.displayName}, private local runtime"
                                } else {
                                    provider.displayName
                                }
                            }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = ClinRefIcons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            } else if (provider == AiProvider.OLLAMA) {
                                Icon(
                                    imageVector = ClinRefIcons.Filled.Security,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                            Text(
                                text = provider.displayName,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                repeat(columns - rowProviders.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ModelReasoningGroup(
    configuration: AiConfiguration,
    onOpenModelSheet: () -> Unit,
    onUpdateProviderSettings: (ProviderSettings) -> Unit
) {
    val hasProviderControls = configuration.providerSettings is ProviderSettings.Google ||
        configuration.providerSettings is ProviderSettings.OpenAI ||
        configuration.providerSettings is ProviderSettings.Anthropic
    val itemCount = if (hasProviderControls) 2 else 1

    SegmentedSettingsGroup(title = "Model & Reasoning") {
        SegmentedSurfaceItem(
            shape = segmentedItemShape(0, itemCount),
            onClick = onOpenModelSheet
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SettingsIconBadge(
                    icon = ClinRefIcons.Filled.AutoAwesome,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "Primary Model",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = configuration.model.ifBlank { "Select a model…" },
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = ClinRefIcons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Change model",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (hasProviderControls) {
            SegmentedSurfaceItem(shape = segmentedItemShape(1, itemCount)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(animationSpec = nonBouncyExitSpring())
                ) {
                    when (val settings = configuration.providerSettings) {
                        is ProviderSettings.Google ->
                            GoogleSettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                        is ProviderSettings.OpenAI ->
                            OpenAISettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                        is ProviderSettings.Anthropic ->
                            AnthropicSettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RetrievalPlannerGroup(
    configuration: AiConfiguration,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onUpdatePlannerModel: (String) -> Unit,
    onUpdatePlannerThinkingLevel: (String?) -> Unit
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "planner_chevron"
    )
    val modelSummary = configuration.plannerModel.ifBlank { "Same as primary" }
    val supportsThinkingOverride = configuration.provider == AiProvider.GOOGLE ||
        configuration.provider == AiProvider.OPENAI
    val thinkingSummary = if (supportsThinkingOverride) {
        " · ${configuration.plannerThinkingLevel?.replaceFirstChar { it.uppercase() } ?: "Default"} thinking"
    } else {
        ""
    }

    SegmentedSettingsGroup(title = "Query Planning") {
        SegmentedSurfaceItem(
            shape = segmentedItemShape(0, 1),
            contentPadding = PaddingValues(0.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = nonBouncyExitSpring())
            ) {
                Surface(
                    onClick = onToggleExpand,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SettingsIconBadge(icon = ClinRefIcons.Filled.Bolt)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "Retrieval Planner",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "$modelSummary$thinkingSummary",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = ClinRefIcons.Filled.ExpandMore,
                            contentDescription = if (expanded) "Collapse planner options" else "Expand planner options",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.rotate(chevronRotation)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        expandVertically(animationSpec = nonBouncyExitSpring()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(animationSpec = nonBouncyExitSpring())
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        val plannerModelState = rememberSyncedTextFieldState(
                            value = configuration.plannerModel,
                            onValueChange = onUpdatePlannerModel
                        )
                        OutlinedTextField(
                            state = plannerModelState,
                            label = { Text("Fast Planner Model (optional)") },
                            supportingText = { Text("Leave blank to reuse your primary model.") },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (supportsThinkingOverride) {
                            SettingsChipGroup(
                                title = if (configuration.provider == AiProvider.GOOGLE) {
                                    "Planner Thinking Level"
                                } else {
                                    "Planner Reasoning Effort"
                                },
                                options = listOf(null, "low", "medium", "high"),
                                selectedOption = configuration.plannerThinkingLevel,
                                onOptionSelected = onUpdatePlannerThinkingLevel,
                                labelProvider = { it?.replaceFirstChar { c -> c.uppercase() } ?: "Default" },
                                helperText = "Default inherits your primary model setting."
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineIndexCard(
    status: EmbeddingPackStatus,
    onRefresh: () -> Unit
) {
    val statusLabel = when {
        !status.isAvailable -> "Not installed"
        status.isStale -> "Needs rebuild (${status.tier})"
        else -> "Ready · ${status.tier.replaceFirstChar { it.uppercase() }}"
    }
    val statusTint = if (status.isAvailable && !status.isStale) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    SegmentedSettingsGroup(title = "Offline Search Index") {
        SegmentedSurfaceItem(shape = segmentedItemShape(0, 1)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SettingsIconBadge(
                        icon = ClinRefIcons.Filled.Description,
                        containerColor = if (status.isAvailable && !status.isStale) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (status.isAvailable && !status.isStale) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = statusTint
                        )
                        Text(
                            text = if (status.isAvailable) {
                                status.modelId.ifBlank { "embeddinggemma-2-text-270m" }
                            } else {
                                "Lexical search stays active automatically"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FilledTonalIconButton(
                        onClick = onRefresh,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(
                            imageVector = ClinRefIcons.Filled.Refresh,
                            contentDescription = "Refresh offline index status",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                if (status.isAvailable) {
                    val total = (status.topicCount + status.sectionCount + status.tableCount + status.calcCount)
                        .coerceAtLeast(1)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(CircleShape),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val sFrac = (status.sectionCount.toFloat() / total).coerceAtLeast(0.08f)
                        val tFrac = (status.topicCount.toFloat() / total).coerceAtLeast(0.06f)
                        val tblFrac = (status.tableCount.toFloat() / total).coerceAtLeast(0.04f)
                        val cFrac = (status.calcCount.toFloat() / total).coerceAtLeast(0.02f)
                        Box(Modifier.weight(sFrac).height(8.dp).background(MaterialTheme.colorScheme.primary))
                        Box(Modifier.weight(tFrac).height(8.dp).background(MaterialTheme.colorScheme.secondary))
                        Box(Modifier.weight(tblFrac).height(8.dp).background(MaterialTheme.colorScheme.tertiary))
                        Box(Modifier.weight(cFrac).height(8.dp).background(MaterialTheme.colorScheme.outline))
                    }
                    Text(
                        text = "${formatCompactCount(status.topicCount)} topics · " +
                            "${formatCompactCount(status.sectionCount)} sections · " +
                            "${formatCompactCount(status.tableCount)} tables · " +
                            "${status.calcCount} calcs",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                status.error?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

private fun formatCompactCount(count: Int): String = when {
    count >= 1000 -> {
        val tenths = (count / 100)
        "${tenths / 10}.${tenths % 10}k"
    }
    else -> count.toString()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AdvancedTuningGroup(
    configuration: AiConfiguration,
    maxTokensState: TextFieldState,
    isTokensOutOfRange: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    showCustomTempSlider: Boolean,
    onToggleCustomTempSlider: () -> Unit,
    onUpdateTemperature: (Float) -> Unit,
    onUpdateMaxTokens: (Int) -> Unit
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "advanced_chevron"
    )
    val tempLabel = when {
        abs(configuration.temperature - 0.1f) < 0.06f -> "Precise"
        abs(configuration.temperature - 0.5f) < 0.06f -> "Balanced"
        abs(configuration.temperature - 0.8f) < 0.06f -> "Flexible"
        else -> {
            val hundredths = (configuration.temperature * 100).roundToInt()
            "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
        }
    }
    val tokenSummary = if (configuration.maxTokens % 1024 == 0) {
        "${configuration.maxTokens / 1024}K tokens"
    } else {
        "${configuration.maxTokens} tokens"
    }

    SegmentedSettingsGroup(title = "Tuning") {
        SegmentedSurfaceItem(
            shape = segmentedItemShape(0, 1),
            contentPadding = PaddingValues(0.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = nonBouncyExitSpring())
            ) {
                Surface(
                    onClick = onToggleExpand,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SettingsIconBadge(icon = ClinRefIcons.Filled.Tune)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "Advanced Tuning",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "$tempLabel · $tokenSummary",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = ClinRefIcons.Filled.ExpandMore,
                            contentDescription = if (expanded) "Collapse advanced tuning" else "Expand advanced tuning",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.rotate(chevronRotation)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        expandVertically(animationSpec = nonBouncyExitSpring()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(animationSpec = nonBouncyExitSpring())
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        val tempPresets = listOf(0.1f, 0.5f, 0.8f)
                        val selectedTempPreset = tempPresets.firstOrNull { abs(configuration.temperature - it) < 0.03f }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsChipGroup(
                                title = "Response Style",
                                options = tempPresets,
                                selectedOption = selectedTempPreset,
                                onOptionSelected = onUpdateTemperature,
                                labelProvider = {
                                    when (it) {
                                        0.1f -> "Precise"
                                        0.5f -> "Balanced"
                                        else -> "Flexible"
                                    }
                                }
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = onToggleCustomTempSlider) {
                                    Text(if (showCustomTempSlider) "Hide slider" else "Fine-tune temperature")
                                }
                                val hundredths = (configuration.temperature * 100).roundToInt()
                                val tempFormatted = "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer
                                ) {
                                    Text(
                                        text = tempFormatted,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            AnimatedVisibility(visible = showCustomTempSlider) {
                                val sliderState = rememberSliderState(
                                    value = configuration.temperature,
                                    steps = 19,
                                    trackRange = 0f..1f
                                )
                                LaunchedEffect(configuration.provider, configuration.temperature) {
                                    if (abs(sliderState.value - configuration.temperature) > 0.001f) {
                                        sliderState.value = configuration.temperature
                                    }
                                }
                                Column {
                                    Slider(
                                        state = sliderState,
                                        onValueChange = onUpdateTemperature,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("0.0", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text("0.5", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text("1.0", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }

                        val tokenPresets = listOf(4096, 8192, 16384, 32768)
                        val selectedTokenPreset = tokenPresets.firstOrNull { it == configuration.maxTokens }
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SettingsChipGroup(
                                title = "Max Output Length",
                                options = tokenPresets,
                                selectedOption = selectedTokenPreset,
                                onOptionSelected = onUpdateMaxTokens,
                                labelProvider = { "${it / 1024}K" }
                            )
                            val digitsMax6Transformation = remember {
                                InputTransformation.maxLengthReject(6).then {
                                    val chars = asCharSequence()
                                    for (i in 0 until chars.length) {
                                        if (!chars[i].isDigit()) {
                                            revertAllChanges()
                                            break
                                        }
                                    }
                                }
                            }
                            OutlinedTextField(
                                state = maxTokensState,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                inputTransformation = digitsMax6Transformation,
                                isError = isTokensOutOfRange,
                                supportingText = if (isTokensOutOfRange) {
                                    { Text("Enter a value between 256 and 131,072") }
                                } else null,
                                label = { Text("Custom Token Limit") },
                                shape = MaterialTheme.shapes.medium,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivacyFooterNote(isLocal: Boolean) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (isLocal) ClinRefIcons.Filled.Security else ClinRefIcons.Filled.Info,
                contentDescription = null,
                tint = if (isLocal) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = if (isLocal) {
                    "Ollama runs locally — prompts and patient context stay on your device."
                } else {
                    "Cloud providers receive your prompt and patient profile. API keys stay encrypted on device."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FloatingSaveToolbar(
    isSaving: Boolean,
    isSaveEnabled: Boolean,
    onDiscard: () -> Unit,
    onSave: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
        shadowElevation = 6.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TextButton(
                onClick = onDiscard,
                enabled = !isSaving,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text("Discard", style = MaterialTheme.typography.labelLarge)
            }
            Button(
                onClick = onSave,
                enabled = isSaveEnabled,
                shapes = ButtonDefaults.shapes(),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
                modifier = Modifier.pointerHoverIcon(if (isSaveEnabled) PointerIcon.Hand else PointerIcon.Default)
            ) {
                Text(
                    text = if (isSaving) "Saving…" else "Save Changes",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun rememberSyncedTextFieldState(
    value: String,
    onValueChange: (String) -> Unit,
    resetKey: Any? = Unit
): TextFieldState {
    val state = key(resetKey) { rememberTextFieldState(value) }
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)

    var lastDispatchedText by remember(state) { mutableStateOf(state.text.toString()) }
    var lastSyncedExternalValue by remember(state) { mutableStateOf(value) }

    LaunchedEffect(state, value) {
        if (value != lastSyncedExternalValue && value != lastDispatchedText) {
            lastSyncedExternalValue = value
            if (state.text.toString() != value) {
                lastDispatchedText = value
                state.setTextAndPlaceCursorAtEnd(value)
            }
        } else {
            lastSyncedExternalValue = value
        }
    }

    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }
            .collect { newText ->
                if (newText != latestValue) {
                    lastDispatchedText = newText
                    latestOnValueChange(newText)
                }
            }
    }

    return state
}

@Composable
private fun ApiKeyField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    visible: Boolean,
    onToggleVisibility: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state = rememberSyncedTextFieldState(
        value = value,
        onValueChange = onValueChange
    )

    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        supportingText = { Text("Stored encrypted in device keystore.") },
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done
        ),
        trailingIcon = {
            IconButton(onClick = onToggleVisibility) {
                Icon(
                    imageVector = if (visible) ClinRefIcons.Filled.VisibilityOff else ClinRefIcons.Filled.Visibility,
                    contentDescription = if (visible) "Hide API key" else "Show API key"
                )
            }
        }
    )
}
