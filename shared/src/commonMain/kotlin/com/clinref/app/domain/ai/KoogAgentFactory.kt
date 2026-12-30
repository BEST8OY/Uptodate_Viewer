package com.clinref.app.domain.ai

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import com.clinref.app.domain.ai.providers.AiProviderFactory
import com.clinref.app.domain.ai.providers.AnthropicProvider
import com.clinref.app.domain.ai.providers.GoogleProvider
import com.clinref.app.domain.ai.providers.MistralAIProvider
import com.clinref.app.domain.ai.providers.NvidiaProvider
import com.clinref.app.domain.ai.providers.OllamaProvider
import com.clinref.app.domain.ai.providers.OpenAIProvider
import com.clinref.app.domain.ai.providers.OpenRouterProvider
import com.clinref.shared.platform.PlatformLogger as Log
import com.clinref.shared.secure.SecurePreferences
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "KoogAgentFactory"

class KoogAgentFactory(
    private val securePreferences: SecurePreferences
) {

    private val httpClientFactory: ai.koog.http.client.KoogHttpClient.Factory = SafeKoogHttpClientFactory()
    private val executorCache = ConcurrentHashMap<String, PromptExecutor>()

    private val providers: Map<AiProvider, AiProviderFactory> by lazy {
        mapOf(
            AiProvider.GOOGLE to GoogleProvider(httpClientFactory),
            AiProvider.OPENAI to OpenAIProvider(httpClientFactory),
            AiProvider.MISTRAL to MistralAIProvider(httpClientFactory),
            AiProvider.ANTHROPIC to AnthropicProvider(httpClientFactory),
            AiProvider.OPENROUTER to OpenRouterProvider(httpClientFactory),
            AiProvider.NVIDIA to NvidiaProvider(httpClientFactory),
            AiProvider.OLLAMA to OllamaProvider(httpClientFactory)
        )
    }

    private fun getProvider(provider: AiProvider): AiProviderFactory? = providers[provider]

    suspend fun resolveRuntime(config: AiConfiguration): Triple<PromptExecutor, LLModel, LLMParams?>? {
        val apiKey = securePreferences.getApiKey(config.provider)
        if (apiKey.isBlank() && config.provider != AiProvider.OLLAMA) return null

        val providerFactory = getProvider(config.provider) ?: return null
        val cacheKey = "${config.provider}_${apiKey.hashCode()}_${config.baseUrl}"
        val executor = executorCache[cacheKey] ?: run {
            val created = providerFactory.createExecutor(config, apiKey) ?: return null
            executorCache[cacheKey] = created
            created
        }
        val model = providerFactory.resolveModel(config)
        val providerParams = providerFactory.createParams(config)
        return Triple(executor, model, providerParams)
    }

    /**
     * Resolves the runtime for Planner & Selector steps.
     * Uses [AiConfiguration.plannerModel] when set and honors [AiConfiguration.plannerThinkingLevel]
     * (`"low"`, `"medium"`, `"high"`, or `null` to inherit the primary model's thinking setting).
     */
    suspend fun resolvePlannerRuntime(config: AiConfiguration): Triple<PromptExecutor, LLModel, LLMParams?>? {
        val plannerConfig = if (config.plannerModel.isNotBlank()) {
            config.copy(model = config.plannerModel.trim())
        } else {
            config
        }
        val level = config.plannerThinkingLevel
            ?.trim()
            ?.lowercase()
            ?.takeIf { it == "low" || it == "medium" || it == "high" }
        // Omit maxTokens when unset (Auto); when explicitly configured, apply a 2048 floor so
        // thinking tokens sharing maxOutputTokens cannot truncate planner/selector JSON.
        val plannerMaxTokens = plannerConfig.maxTokens?.let { maxOf(it, 2048) }
        val tunedSettings = when (val ps = plannerConfig.providerSettings) {
            is ProviderSettings.Google -> if (level != null) {
                ps.copy(
                    maxTokens = plannerMaxTokens,
                    includeThoughts = true,
                    thinkingBudget = null,
                    thinkingLevel = level
                )
            } else {
                ps.copy(maxTokens = plannerMaxTokens)
            }
            is ProviderSettings.OpenAI -> if (level != null) {
                ps.copy(
                    maxTokens = plannerMaxTokens,
                    reasoningEffort = level
                )
            } else {
                ps.copy(maxTokens = plannerMaxTokens)
            }
            is ProviderSettings.Anthropic -> if (level != null) {
                val budget = when (level) {
                    "low" -> 1024
                    "medium" -> 2048
                    else -> 4096
                }
                ps.copy(
                    maxTokens = plannerMaxTokens,
                    enableThinking = true,
                    thinkingBudget = budget
                )
            } else {
                ps.copy(maxTokens = plannerMaxTokens)
            }
            else -> ps.withMaxTokens(plannerMaxTokens)
        }
        return resolveRuntime(plannerConfig.copy(providerSettings = tunedSettings))
    }

    fun clearExecutors() {
        executorCache.values.forEach { executor ->
            try { (executor as? AutoCloseable)?.close() } catch (_: Exception) {}
        }
        executorCache.clear()
    }

    suspend fun testConnection(config: AiConfiguration, apiKeyOverride: String? = null): Result<Unit> {
        val apiKey = apiKeyOverride ?: securePreferences.getApiKey(config.provider)
        if (apiKey.isBlank() && config.provider != AiProvider.OLLAMA) {
            return Result.failure(IllegalStateException("API key is not configured for ${config.provider.displayName}"))
        }

        val providerFactory = getProvider(config.provider)
            ?: return Result.failure(IllegalStateException("Unsupported provider: ${config.provider.displayName}"))

        val cacheKey = "${config.provider}_${apiKey.hashCode()}_${config.baseUrl}"
        val cached = executorCache[cacheKey]
        val (executor, shouldCache) = if (cached != null) {
            cached to false
        } else {
            val created = providerFactory.createExecutor(config, apiKey)
                ?: return Result.failure(IllegalStateException("Failed to initialize client for ${config.provider.displayName}"))
            created to true
        }
        val model = providerFactory.resolveModel(config)
        val providerParams = providerFactory.createParams(config)

        return try {
            val pingPrompt = prompt(id = "test-connection-ping", params = providerParams) {
                user("ping")
            }
            executor.execute(
                prompt = pingPrompt,
                model = model,
                tools = emptyList()
            )
            if (shouldCache) {
                val old = executorCache.put(cacheKey, executor)
                if (old != null && old !== executor) {
                    try { (old as? AutoCloseable)?.close() } catch (_: Exception) {}
                }
            }
            Result.success(Unit)
        } catch (e: Throwable) {
            if (shouldCache) {
                try { (executor as? AutoCloseable)?.close() } catch (_: Exception) {}
            }
            val rootCause = e.cause ?: e
            Result.failure(rootCause)
        }
    }

    suspend fun getAvailableModels(provider: AiProvider, baseUrl: String = ""): List<String> {
        return getProvider(provider)?.getAvailableModels()?.distinct() ?: emptyList()
    }
}
