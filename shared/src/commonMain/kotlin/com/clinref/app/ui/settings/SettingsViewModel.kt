package com.clinref.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.clinref.app.data.EmbeddingDao
import com.clinref.app.domain.ai.AiConfiguration
import com.clinref.app.domain.ai.AiProvider
import com.clinref.app.domain.ai.KoogAgentFactory
import com.clinref.app.domain.ai.ReliabilityManager
import com.clinref.app.domain.ai.defaultSettingsForProvider
import com.clinref.app.domain.embeddings.EmbeddingPackStatus
import com.clinref.shared.secure.SecurePreferences
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val securePreferences: SecurePreferences,
    private val koogAgentFactory: KoogAgentFactory,
    private val reliabilityManager: ReliabilityManager = ReliabilityManager(),
    private val embeddingDao: EmbeddingDao? = null
) : ViewModel() {

    private val _configuration = MutableStateFlow(AiConfiguration())
    val configuration: StateFlow<AiConfiguration> = _configuration.asStateFlow()

    private val _savedConfig = MutableStateFlow(AiConfiguration())
    private val _savedApiKey = MutableStateFlow("")

    private val _apiKey = MutableStateFlow("")
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()

    val hasUnsavedChanges: StateFlow<Boolean> = combine(
        _configuration,
        _savedConfig,
        _apiKey,
        _savedApiKey
    ) { current, saved, key, savedKey ->
        current != saved || key != savedKey
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _availableModels = MutableStateFlow<List<String>>(emptyList())
    val availableModels: StateFlow<List<String>> = _availableModels.asStateFlow()

    private val _testResult = MutableStateFlow<TestResult?>(null)
    val testResult: StateFlow<TestResult?> = _testResult.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _embeddingPackStatus = MutableStateFlow(EmbeddingPackStatus.UNAVAILABLE)
    val embeddingPackStatus: StateFlow<EmbeddingPackStatus> = _embeddingPackStatus.asStateFlow()

    private var reloadJob: Job? = null
    private var loadModelsJob: Job? = null

    init {
        reload()
    }

    fun reload() {
        reloadJob?.cancel()
        loadModelsJob?.cancel()
        reloadJob = viewModelScope.launch {
            val loaded = securePreferences.configuration.first()
            val loadedKey = securePreferences.getApiKey(loaded.provider)
            _savedConfig.value = loaded
            _savedApiKey.value = loadedKey
            _configuration.value = loaded
            _apiKey.value = loadedKey
            refreshEmbeddingPackStatus()
            loadModels(loaded.provider, loaded.baseUrl)
            _testResult.value = null
        }
    }

    fun discard() = reload()

    fun refreshEmbeddingPackStatus() {
        val dao = embeddingDao ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            dao.clearCache()
            _embeddingPackStatus.value = dao.getStatus()
        }
    }

    fun updateProvider(provider: AiProvider) {
        val defaultModel = when (provider) {
            AiProvider.OPENROUTER -> com.clinref.app.domain.ai.providers.OpenRouterProvider.DEFAULT_MODEL
            AiProvider.GOOGLE -> "gemini-2.5-flash"
            AiProvider.OPENAI -> "gpt-4o"
            AiProvider.ANTHROPIC -> "claude-3-5-sonnet-latest"
            AiProvider.MISTRAL -> "open-mistral-nemo"
            AiProvider.OLLAMA -> "llama3.2"
        }
        _configuration.value = _configuration.value.copy(
            provider = provider,
            baseUrl = "",
            model = defaultModel,
            providerSettings = defaultSettingsForProvider(provider)
        )
        reloadJob?.cancel()
        loadModelsJob?.cancel()
        loadModelsJob = viewModelScope.launch {
            val storedKey = securePreferences.getApiKey(provider)
            _savedApiKey.value = storedKey
            _apiKey.value = storedKey
            loadModels(provider, "")
        }
    }

    fun updateApiKey(key: String) {
        _apiKey.value = key
    }

    fun updateBaseUrl(url: String) {
        _configuration.value = _configuration.value.copy(baseUrl = url)
    }

    fun updateModel(model: String) {
        _configuration.value = _configuration.value.copy(model = model)
    }

    fun updatePlannerModel(model: String) {
        _configuration.value = _configuration.value.copy(plannerModel = model.trim())
    }

    fun updatePlannerThinkingLevel(level: String?) {
        val normalized = level?.trim()?.lowercase()?.takeIf { it == "low" || it == "medium" || it == "high" }
        _configuration.value = _configuration.value.copy(plannerThinkingLevel = normalized)
    }

    private fun updateCommonParams(temperature: Float? = null, maxTokens: Int? = null) {
        val current = _configuration.value
        _configuration.value = current.copy(
            providerSettings = current.providerSettings.withCommonParams(
                temperature = temperature,
                maxTokens = maxTokens
            )
        )
    }

    fun updateTemperature(temp: Float) = updateCommonParams(temperature = temp)

    fun updateMaxTokens(tokens: Int) = updateCommonParams(maxTokens = tokens)

    fun updateProviderSettings(settings: com.clinref.app.domain.ai.ProviderSettings) {
        _configuration.value = _configuration.value.copy(providerSettings = settings)
    }

    fun testConnection() {
        viewModelScope.launch {
            _testResult.value = TestResult.Loading
            try {
                val config = _configuration.value
                val testConfig = config.copy(isConfigured = true)
                val result = reliabilityManager.runWithTimeout(timeoutMs = 15_000L) {
                    koogAgentFactory.testConnection(testConfig, apiKeyOverride = _apiKey.value)
                }

                _testResult.value = result.fold(
                    onSuccess = { TestResult.Success },
                    onFailure = { err ->
                        val rootCause = err.cause ?: err
                        TestResult.Error("Connection failed: ${rootCause.message ?: rootCause::class.simpleName}")
                    }
                )
            } catch (e: Throwable) {
                val rootCause = e.cause ?: e
                _testResult.value = TestResult.Error(
                    "Connection failed: ${rootCause.message ?: rootCause::class.simpleName}"
                )
            }
        }
    }

    fun save(onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            _isSaving.value = true
            try {
                val config = _configuration.value.copy(isConfigured = true)
                securePreferences.saveApiKey(config.provider, _apiKey.value)
                securePreferences.saveConfiguration(config)
                _configuration.value = config
                _savedConfig.value = config
                _savedApiKey.value = _apiKey.value
                _testResult.value = null
                onSaved()
            } finally {
                _isSaving.value = false
            }
        }
    }

    private suspend fun loadModels(provider: AiProvider, baseUrl: String) {
        val models = koogAgentFactory.getAvailableModels(provider, baseUrl).distinct()
        _availableModels.value = models
        // Inherent package models serve as suggestions/defaults.
        // NEVER overwrite the user's custom-typed model for any provider!
        if (_configuration.value.model.isBlank()) {
            models.firstOrNull()?.let { updateModel(it) }
        }
    }

    sealed class TestResult {
        data object Loading : TestResult()
        data object Success : TestResult()
        data class Error(val message: String) : TestResult()
    }
}
