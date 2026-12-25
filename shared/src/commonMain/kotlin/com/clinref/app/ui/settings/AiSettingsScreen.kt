package com.clinref.app.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.verticalScroll
import com.clinref.app.ui.icons.ClinRefIcons
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clinref.app.domain.ai.AiConfiguration
import com.clinref.app.domain.ai.AiProvider
import com.clinref.app.domain.ai.DecisionMode
import com.clinref.app.domain.embeddings.EmbeddingPackStatus
import com.clinref.app.domain.ai.ProviderSettings
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.BottomAndHorizontalSafeInsetsExcludingIme
import com.clinref.app.ui.adaptive.CenteredReadableContainer
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.adaptive.TopAndHorizontalSafeInsets
import com.clinref.app.ui.common.AdaptiveTopAppBar
import com.clinref.app.ui.common.nonBouncyExitSpring
import kotlin.math.abs
import kotlin.math.roundToInt
import org.koin.compose.viewmodel.koinViewModel

/**
 * Stateful entry point collecting MVI StateFlows from SettingsViewModel.
 */
@Composable
fun AiSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = koinViewModel()
) {
    val configuration by viewModel.configuration.collectAsStateWithLifecycle()
    val apiKey by viewModel.apiKey.collectAsStateWithLifecycle()
    val decisionApiKey by viewModel.decisionApiKey.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val embeddingPackStatus by viewModel.embeddingPackStatus.collectAsStateWithLifecycle()

    AiSettingsContent(
        configuration = configuration,
        apiKey = apiKey,
        availableModels = availableModels,
        testResult = testResult,
        isSaving = isSaving,
        onBack = onBack,
        onSave = { viewModel.save(onSaved = onBack) },
        onTestConnection = { viewModel.testConnection() },
        onUpdateProvider = { viewModel.updateProvider(it) },
        onUpdateModel = { viewModel.updateModel(it) },
        onUpdateApiKey = { viewModel.updateApiKey(it) },
        onUpdateBaseUrl = { viewModel.updateBaseUrl(it) },
        onUpdateTemperature = { viewModel.updateTemperature(it) },
        onUpdateMaxTokens = { viewModel.updateMaxTokens(it) },
        onUpdateProviderSettings = { viewModel.updateProviderSettings(it) },
        decisionApiKey = decisionApiKey,
        onUpdateDecisionMode = { viewModel.updateDecisionMode(it) },
        onUpdateDecisionApiKey = { viewModel.updateDecisionApiKey(it) },
        embeddingPackStatus = embeddingPackStatus,
        onRefreshEmbeddingStatus = { viewModel.refreshEmbeddingPackStatus() },
        modifier = modifier
    )
}

/**
 * Pure stateless settings content composable, adhering to M3 and UDF principles.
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
    decisionApiKey: String = "",
    onUpdateDecisionMode: (DecisionMode) -> Unit = {},
    onUpdateDecisionApiKey: (String) -> Unit = {},
    embeddingPackStatus: EmbeddingPackStatus = EmbeddingPackStatus.UNAVAILABLE,
    onRefreshEmbeddingStatus: () -> Unit = {}
) {
    var showApiKey by rememberSaveable { mutableStateOf(false) }
    var showDecisionApiKey by rememberSaveable { mutableStateOf(false) }
    var showModelSheet by rememberSaveable { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val adaptiveInfo = LocalWindowAdaptiveInfo.current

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

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = TopAndHorizontalSafeInsets,
        topBar = {
            AdaptiveTopAppBar(
                title = {
                    Text(
                        text = "AI Orchestration",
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
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .widthIn(max = AdaptiveTokens.MaxFormWidth)
                            .fillMaxWidth()
                            .windowInsetsPadding(BottomAndHorizontalSafeInsetsExcludingIme)
                            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val canTest = testResult !is SettingsViewModel.TestResult.Loading
                        OutlinedButton(
                            onClick = onTestConnection,
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                                .pointerHoverIcon(if (canTest) PointerIcon.Hand else PointerIcon.Default),
                            shape = ButtonDefaults.outlinedShape,
                            enabled = canTest
                        ) {
                            Text("Test Connection", style = MaterialTheme.typography.labelLarge)
                        }

                        Button(
                            onClick = onSave,
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                                .pointerHoverIcon(if (isSaveEnabled) PointerIcon.Hand else PointerIcon.Default),
                            shape = ButtonDefaults.shape,
                            enabled = isSaveEnabled
                        ) {
                            Text("Save", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    ) { padding ->
        CenteredReadableContainer(
            maxWidth = AdaptiveTokens.MaxFormWidth,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {

                // PANEL 1: API CONNECTION & PROVIDER SELECTION
                SettingsGroupCard(
                    title = "Endpoint Configuration",
                    icon = ClinRefIcons.Filled.Cloud
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Gateway Provider", style = MaterialTheme.typography.labelMedium)
                            Text(
                                text = "Select an API inference backend or local on-device runtime",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // Modern Selectable Provider Cards (2 or 3 column responsive layout)
                        ProviderSelectionGrid(
                            selectedProvider = configuration.provider,
                            onProviderSelected = onUpdateProvider
                        )

                        // Base URL for custom endpoints
                        if (configuration.provider == AiProvider.OLLAMA ||
                            configuration.provider == AiProvider.OPENROUTER ||
                            configuration.provider == AiProvider.MISTRAL
                        ) {
                            val baseUrlState = rememberSyncedTextFieldState(
                                value = configuration.baseUrl,
                                onValueChange = onUpdateBaseUrl,
                                resetKey = configuration.provider
                            )
                            OutlinedTextField(
                                state = baseUrlState,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = { Text("Base Gateway URL") },
                                placeholder = {
                                    Text(
                                        when (configuration.provider) {
                                            AiProvider.OLLAMA -> "http://localhost:11434"
                                            AiProvider.MISTRAL -> "https://api.mistral.ai"
                                            else -> "https://openrouter.ai/api/v1"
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

                        // API Key
                        if (configuration.provider != AiProvider.OLLAMA) {
                            ApiKeyField(
                                value = apiKey,
                                onValueChange = onUpdateApiKey,
                                label = "API Credential Key",
                                visible = showApiKey,
                                onToggleVisibility = { showApiKey = !showApiKey }
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)
                            ) {
                                Icon(
                                    imageVector = ClinRefIcons.Filled.Security,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Keystore Encrypted (Local Storage)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // PANEL 2: MODEL PARAMETERS
                SettingsGroupCard(
                    title = "Model Parameters",
                    icon = ClinRefIcons.Filled.Tune
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        // Accessible Model Picker
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Inference Model", style = MaterialTheme.typography.labelMedium)
                            ModelPickerField(
                                model = configuration.model,
                                onClick = { showModelSheet = true }
                            )
                        }

                        if (showModelSheet) {
                            ModelSelectionSheet(
                                currentModel = configuration.model,
                                availableModels = availableModels,
                                onModelSelected = onUpdateModel,
                                onDismiss = { showModelSheet = false }
                            )
                        }

                        // Temperature Presets & Fine-Tuning Slider
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Inference Temperature", style = MaterialTheme.typography.labelMedium)
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.padding(vertical = 2.dp)
                                ) {
                                    val hundredths = (configuration.temperature * 100).roundToInt()
                                    val tempFormatted = "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
                                    Text(
                                        text = tempFormatted,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))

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

                        // Token Limits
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
                            label = { Text("Max Output Tokens") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Done
                            )
                        )

                        // Provider-Specific Settings
                        when (val settings = configuration.providerSettings) {
                            is ProviderSettings.Google ->
                                GoogleSettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                            is ProviderSettings.OpenAI ->
                                OpenAISettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                            is ProviderSettings.Anthropic ->
                                AnthropicSettingsPanel(settings, onUpdate = onUpdateProviderSettings)
                            is ProviderSettings.MistralAI -> {
                                ProviderSettingsHeader("Mistral AI Settings")
                                Text(
                                    text = "Mistral AI models utilize the standard gateway endpoint and inference parameters (Temperature and Max Output Tokens) configured above.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            is ProviderSettings.OpenRouter -> {
                                ProviderSettingsHeader("OpenRouter Settings")
                                Text(
                                    text = "OpenRouter routes inference across 300+ upstream LLMs using your chosen model identifier. Common parameters like Temperature and Max Output Tokens are configured above.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            is ProviderSettings.Ollama -> {
                                ProviderSettingsHeader("Ollama Settings")
                                Text(
                                    text = "Ollama runs open-weights models locally via your local server endpoint configured above.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // PANEL 2B: RETRIEVAL INTELLIGENCE (GEMINI DECISIONS API)
                SettingsGroupCard(
                    title = "Retrieval Intelligence",
                    icon = ClinRefIcons.Filled.AutoAwesome
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(
                                animationSpec = nonBouncyExitSpring()
                            )
                    ) {
                        Text(
                            text = "Uses Gemini Decisions (gemini-decision-2) during search and topic overview " +
                                "inspection to score candidate topics, sections, and clinical tables.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))

                        val modes = DecisionMode.entries
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            modes.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    selected = configuration.decisionSettings.mode == mode,
                                    onClick = { onUpdateDecisionMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                                    label = {
                                        Text(
                                            text = when (mode) {
                                                DecisionMode.OFF -> "Off"
                                                DecisionMode.RERANK -> "Rerank"
                                            }
                                        )
                                    }
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = configuration.decisionSettings.mode != DecisionMode.OFF,
                            enter = fadeIn(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) +
                                expandVertically(
                                    expandFrom = Alignment.Top,
                                    animationSpec = nonBouncyExitSpring()
                                ),
                            exit = fadeOut(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) +
                                shrinkVertically(
                                    shrinkTowards = Alignment.Top,
                                    animationSpec = nonBouncyExitSpring()
                                )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                if (configuration.provider != AiProvider.GOOGLE) {
                                    ApiKeyField(
                                        value = decisionApiKey,
                                        onValueChange = onUpdateDecisionApiKey,
                                        label = "Google Gemini API Key (Decisions API)",
                                        visible = showDecisionApiKey,
                                        onToggleVisibility = { showDecisionApiKey = !showDecisionApiKey }
                                    )
                                    Text(
                                        text = "Saved locally as your Google Gemini credential so Decisions API works alongside ${configuration.provider.displayName}.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    Text(
                                        text = "Uses your active Google Gemini API key configured above.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                // PANEL 2C: LOCAL EMBEDDING INDEX (OFFLINE SEMANTIC RETRIEVAL)
                SettingsGroupCard(
                    title = "Offline Semantic Index",
                    icon = ClinRefIcons.Filled.AutoAwesome
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val badgeLabel = when {
                            !embeddingPackStatus.isAvailable -> "Not installed"
                            embeddingPackStatus.isStale -> "Stale (${embeddingPackStatus.tier})"
                            else -> embeddingPackStatus.tier.replaceFirstChar { it.uppercase() }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Status: $badgeLabel",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (embeddingPackStatus.isAvailable && !embeddingPackStatus.isStale) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            TextButton(onClick = onRefreshEmbeddingStatus) {
                                Text("Refresh")
                            }
                        }
                        if (embeddingPackStatus.isAvailable) {
                            Text(
                                text = "Model: ${embeddingPackStatus.modelId.ifBlank { "embeddinggemma-2-text-270m" }}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Topics: ${embeddingPackStatus.topicCount} • Sections: ${embeddingPackStatus.sectionCount} • " +
                                    "Tables: ${embeddingPackStatus.tableCount} • Calcs: ${embeddingPackStatus.calcCount} • " +
                                    "UI Algorithms: ${embeddingPackStatus.mediaCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "Place clinref_embeddings.db in the database folder to enable offline hybrid search and section jump. " +
                                    "Lexical search remains active automatically when absent.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        embeddingPackStatus.error?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }

                // PANEL 3: DATA COMPLIANCE NOTICE
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = ClinRefIcons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Data Handling",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Cloud providers receive your question and patient profile content. " +
                                    "Local models (Ollama) do not send data externally. " +
                                    "API keys are stored on device only.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // DYNAMIC CONNECTION TEST AREA WITH MONOTONIC EXIT MOTION
                var lastResult by remember { mutableStateOf(testResult) }
                LaunchedEffect(testResult) {
                    if (testResult != null) {
                        lastResult = testResult
                    }
                }

                AnimatedVisibility(
                    visible = testResult != null,
                    enter = fadeIn(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) +
                        expandVertically(
                            expandFrom = Alignment.Top,
                            animationSpec = nonBouncyExitSpring()
                        ),
                    exit = fadeOut(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(
                            shrinkTowards = Alignment.Top,
                            animationSpec = nonBouncyExitSpring()
                        )
                ) {
                    (testResult ?: lastResult)?.let { result ->
                        val statusColor = when (result) {
                            is SettingsViewModel.TestResult.Success -> MaterialTheme.colorScheme.primaryContainer
                            is SettingsViewModel.TestResult.Error -> MaterialTheme.colorScheme.errorContainer
                            SettingsViewModel.TestResult.Loading -> MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                        val textColor = when (result) {
                            is SettingsViewModel.TestResult.Success -> MaterialTheme.colorScheme.onPrimaryContainer
                            is SettingsViewModel.TestResult.Error -> MaterialTheme.colorScheme.onErrorContainer
                            SettingsViewModel.TestResult.Loading -> MaterialTheme.colorScheme.onSurfaceVariant
                        }

                        Surface(
                            color = statusColor,
                            shape = MaterialTheme.shapes.large,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                when (result) {
                                    SettingsViewModel.TestResult.Loading -> {
                                        ContainedLoadingIndicator(
                                            modifier = Modifier.size(36.dp),
                                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                            indicatorColor = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    is SettingsViewModel.TestResult.Success -> {
                                        Icon(
                                            ClinRefIcons.Filled.CheckCircle,
                                            contentDescription = "Succeeded",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    is SettingsViewModel.TestResult.Error -> {
                                        Icon(
                                            ClinRefIcons.Filled.Error,
                                            contentDescription = "Failed",
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                Text(
                                    text = when (result) {
                                        SettingsViewModel.TestResult.Loading -> "Testing active connection..."
                                        is SettingsViewModel.TestResult.Success -> "Gateway verified successfully!"
                                        is SettingsViewModel.TestResult.Error -> "Failed: ${result.message}"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = textColor
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

/**
 * Accessible Model Picker Control replacing the disabled OutlinedTextField anti-pattern.
 */
@Composable
private fun ModelPickerField(
    model: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics {
                role = Role.Button
                contentDescription = if (model.isBlank()) {
                    "Choose inference model"
                } else {
                    "Selected model: $model. Tap to change."
                }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Model Identifier",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = model.ifBlank { "Select a model..." },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (model.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Tap to choose from presets or enter custom slug",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = ClinRefIcons.Filled.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun ProviderSelectionGrid(
    selectedProvider: AiProvider,
    onProviderSelected: (AiProvider) -> Unit,
    modifier: Modifier = Modifier
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val columns = if (adaptiveInfo.isCompact) 2 else 3

    val providers = remember { AiProvider.entries }
    val chunkedProviders = remember(columns) { providers.chunked(columns) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        chunkedProviders.forEach { rowProviders ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowProviders.forEach { provider ->
                    ProviderCard(
                        provider = provider,
                        isSelected = selectedProvider == provider,
                        onClick = { onProviderSelected(provider) },
                        modifier = Modifier.weight(1f)
                    )
                }
                repeat(columns - rowProviders.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ProviderCard(
    provider: AiProvider,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isLocal = provider == AiProvider.OLLAMA
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest
    }
    val contentColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    OutlinedCard(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.outlinedCardColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor),
        modifier = modifier
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics {
            role = Role.RadioButton
            selected = isSelected
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (isLocal) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else if (isSelected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isLocal) {
                            Icon(
                                imageVector = ClinRefIcons.Filled.Security,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        } else {
                            val monogram = when (provider) {
                                AiProvider.GOOGLE -> "G"
                                AiProvider.ANTHROPIC -> "A"
                                AiProvider.OPENAI -> "OA"
                                AiProvider.MISTRAL -> "M"
                                AiProvider.OPENROUTER -> "OR"
                                AiProvider.OLLAMA -> "OL"
                            }
                            Text(
                                text = monogram,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }

                if (isSelected) {
                    Icon(
                        imageVector = ClinRefIcons.Filled.CheckCircle,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = provider.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = when {
                    isLocal -> "Private (Local)"
                    provider == AiProvider.OPENROUTER -> "200+ Models"
                    else -> "Cloud Gateway"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (isLocal) {
                    MaterialTheme.colorScheme.secondary
                } else if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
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
