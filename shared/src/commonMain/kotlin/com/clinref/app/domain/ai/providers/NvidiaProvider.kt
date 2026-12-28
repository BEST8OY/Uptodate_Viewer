package com.clinref.app.domain.ai.providers

import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.params.LLMParams
import com.clinref.app.domain.ai.AiConfiguration
import com.clinref.app.domain.ai.ProviderSettings

/**
 * NVIDIA NIM provider implementation using Koog's OpenAI-compatible client.
 *
 * Connects to NVIDIA's hosted OpenAI-compatible endpoint
 * (https://integrate.api.nvidia.com/v1/chat/completions) or any self-hosted NIM gateway.
 */
class NvidiaProvider(
    private val httpClientFactory: KoogHttpClient.Factory
) : AiProviderFactory {

    override fun resolveModel(config: AiConfiguration): LLModel {
        val modelId = config.model.trim().ifEmpty { DEFAULT_MODEL }
        val isReasoning = modelId.contains("r1", ignoreCase = true) ||
            modelId.contains("qwq", ignoreCase = true) ||
            modelId.contains("reason", ignoreCase = true) ||
            modelId.contains("thinking", ignoreCase = true) ||
            modelId.contains("nemotron", ignoreCase = true) ||
            modelId.contains("kimi", ignoreCase = true) ||
            modelId.contains("qwen4", ignoreCase = true)

        val capabilities = buildList {
            add(LLMCapability.Completion)
            add(LLMCapability.Tools)
            add(LLMCapability.Temperature)
            add(LLMCapability.OpenAIEndpoint.Completions)
            if (isReasoning) {
                add(LLMCapability.Thinking)
            }
        }

        val contextLength = when (modelId.lowercase()) {
            "moonshotai/kimi-k3.1-pro",
            "qwen/qwen4-35b-a3b" -> 1_048_576L
            else -> 128_000L
        }

        return LLModel(
            provider = LLM_PROVIDER,
            id = modelId,
            capabilities = capabilities,
            contextLength = contextLength
        )
    }

    override suspend fun createExecutor(config: AiConfiguration, apiKey: String): PromptExecutor? {
        val key = apiKey.trim()
        if (key.isBlank()) return null

        val (baseUrl, chatCompletionsPath) = normalizeEndpoint(config.baseUrl)

        val settings = OpenAIClientSettings(
            baseUrl = baseUrl,
            chatCompletionsPath = chatCompletionsPath,
            timeoutConfig = ConnectionTimeoutConfig(
                requestTimeoutMillis = 120_000L,
                connectTimeoutMillis = 30_000L,
                socketTimeoutMillis = 120_000L
            )
        )

        val client = OpenAILLMClient(
            apiKey = key,
            settings = settings,
            httpClientFactory = httpClientFactory
        )

        return MultiLLMPromptExecutor(
            mapOf(
                LLM_PROVIDER to client,
                LLMProvider.OpenAI to client
            )
        )
    }

    override fun createParams(config: AiConfiguration): LLMParams {
        val settings = config.providerSettings as? ProviderSettings.Nvidia
            ?: return LLMParams(maxTokens = config.maxTokens)

        return OpenAIChatParams(maxTokens = settings.maxTokens)
    }

    override fun getAvailableModels(): List<String> {
        return listOf(
            DEFAULT_MODEL,
            "nvidia/nemotron-3-ultra-550b-a55b",
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
            "nvidia/nemotron-3.5-bolt-e4b",
            "qwen/qwen4-35b-a3b",
            "moonshotai/kimi-k3.1-pro",
            "minimaxai/minimax-m3.1-flash",
            "z-ai/glm-5.3-flash",
            "stepfun-ai/step-5-preview",
            "thinkingmachines/inkling-2-small",
            "thinkingmachines/inkling-2-mini",
            "google/gemma-3-12b-it",
            "google/gemma-3-4b-it"
        ).distinct()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://integrate.api.nvidia.com"
        const val DEFAULT_CHAT_COMPLETIONS_PATH = "v1/chat/completions"
        const val DEFAULT_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"
        val LLM_PROVIDER = LLMProvider(id = "nvidia", display = "NVIDIA")

        private const val V1_COMPLETIONS_SUFFIX = "/v1/chat/completions"
        private const val COMPLETIONS_SUFFIX = "/chat/completions"
        private const val V1_SUFFIX = "/v1"

        /**
         * Normalizes user-supplied NVIDIA / self-hosted NIM endpoint URLs into the
         * `(baseUrl, chatCompletionsPath)` pair expected by [OpenAIClientSettings].
         */
        internal fun normalizeEndpoint(rawBaseUrl: String): Pair<String, String> {
            val cleaned = rawBaseUrl.trim().trimEnd('/')
            if (cleaned.isBlank()) {
                return DEFAULT_BASE_URL to DEFAULT_CHAT_COMPLETIONS_PATH
            }
            if (cleaned.endsWith(V1_COMPLETIONS_SUFFIX, ignoreCase = true)) {
                val base = cleaned.dropLast(V1_COMPLETIONS_SUFFIX.length).trimEnd('/')
                return base.ifBlank { DEFAULT_BASE_URL } to DEFAULT_CHAT_COMPLETIONS_PATH
            }
            if (cleaned.endsWith(COMPLETIONS_SUFFIX, ignoreCase = true)) {
                val withoutEndpoint = cleaned.dropLast(COMPLETIONS_SUFFIX.length).trimEnd('/')
                val schemeSep = withoutEndpoint.indexOf("://")
                val pathStart = if (schemeSep >= 0) {
                    withoutEndpoint.indexOf('/', schemeSep + 3)
                } else {
                    withoutEndpoint.indexOf('/')
                }
                if (pathStart >= 0) {
                    val origin = withoutEndpoint.substring(0, pathStart)
                    val prefixPath = withoutEndpoint.substring(pathStart + 1).trim('/')
                    val fullPath = if (prefixPath.isEmpty()) "chat/completions" else "$prefixPath/chat/completions"
                    return origin.ifBlank { DEFAULT_BASE_URL } to fullPath
                }
                return withoutEndpoint.ifBlank { DEFAULT_BASE_URL } to "chat/completions"
            }
            if (cleaned.endsWith(V1_SUFFIX, ignoreCase = true)) {
                val base = cleaned.dropLast(V1_SUFFIX.length).trimEnd('/')
                return base.ifBlank { DEFAULT_BASE_URL } to DEFAULT_CHAT_COMPLETIONS_PATH
            }
            return cleaned to DEFAULT_CHAT_COMPLETIONS_PATH
        }
    }
}
