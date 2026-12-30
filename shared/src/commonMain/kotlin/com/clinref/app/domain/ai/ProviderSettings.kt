package com.clinref.app.domain.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Provider-specific settings. Each provider has its own settings class
 * with relevant configuration options.
 */
@Serializable
sealed class ProviderSettings {
    /**
     * Optional output token cap shared across providers.
     * `null` omits `max_tokens` so the provider uses its own model limit.
     * Anthropic, OpenRouter, and NVIDIA default to [DEFAULT_MAX_TOKENS] because their APIs
     * require a limit, pre-check credits against max output, or apply small server defaults.
     */
    abstract val maxTokens: Int?

    @Serializable
    @SerialName("Google")
    data class Google(
        override val maxTokens: Int? = null,
        val includeThoughts: Boolean = false,
        val thinkingBudget: Int? = null,        // Gemini 2.0: token limit for reasoning
        val thinkingLevel: String? = null       // Gemini 3.0+: "low", "medium", or "high"
    ) : ProviderSettings()

    @Serializable
    @SerialName("OpenAI")
    data class OpenAI(
        override val maxTokens: Int? = null,
        val reasoningEffort: String? = null,      // "low", "medium", "high"
        val store: Boolean? = null
    ) : ProviderSettings()

    @Serializable
    @SerialName("Anthropic")
    data class Anthropic(
        override val maxTokens: Int? = DEFAULT_MAX_TOKENS,
        val enableThinking: Boolean = false,
        val thinkingBudget: Int? = null
    ) : ProviderSettings()

    @Serializable
    @SerialName("MistralAI")
    data class MistralAI(
        override val maxTokens: Int? = null
    ) : ProviderSettings()

    @Serializable
    @SerialName("OpenRouter")
    data class OpenRouter(
        override val maxTokens: Int? = DEFAULT_MAX_TOKENS
    ) : ProviderSettings()

    @Serializable
    @SerialName("Nvidia")
    data class Nvidia(
        override val maxTokens: Int? = DEFAULT_MAX_TOKENS
    ) : ProviderSettings()

    @Serializable
    @SerialName("Ollama")
    data class Ollama(
        override val maxTokens: Int? = null
    ) : ProviderSettings()

    fun withMaxTokens(maxTokens: Int?): ProviderSettings = when (this) {
        is Google -> copy(maxTokens = maxTokens)
        is OpenAI -> copy(maxTokens = maxTokens)
        is Anthropic -> copy(maxTokens = maxTokens)
        is MistralAI -> copy(maxTokens = maxTokens)
        is OpenRouter -> copy(maxTokens = maxTokens)
        is Nvidia -> copy(maxTokens = maxTokens)
        is Ollama -> copy(maxTokens = maxTokens)
    }

    companion object {
        const val DEFAULT_MAX_TOKENS = 16384
    }
}

/**
 * Default settings for each provider.
 */
fun defaultSettingsForProvider(provider: AiProvider): ProviderSettings = when (provider) {
    AiProvider.GOOGLE -> ProviderSettings.Google()
    AiProvider.OPENAI -> ProviderSettings.OpenAI()
    AiProvider.ANTHROPIC -> ProviderSettings.Anthropic()
    AiProvider.MISTRAL -> ProviderSettings.MistralAI()
    AiProvider.OPENROUTER -> ProviderSettings.OpenRouter()
    AiProvider.NVIDIA -> ProviderSettings.Nvidia()
    AiProvider.OLLAMA -> ProviderSettings.Ollama()
}
