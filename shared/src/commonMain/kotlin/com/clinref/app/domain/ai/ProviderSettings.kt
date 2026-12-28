package com.clinref.app.domain.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Provider-specific settings. Each provider has its own settings class
 * with relevant configuration options.
 */
@Serializable
sealed class ProviderSettings {
    /** Common settings shared by all providers */
    abstract val maxTokens: Int

    @Serializable
    @SerialName("Google")
    data class Google(
        override val maxTokens: Int = 16384,
        val includeThoughts: Boolean = false,
        val thinkingBudget: Int? = null,        // Gemini 2.0: token limit for reasoning
        val thinkingLevel: String? = null       // Gemini 3.0+: "low", "medium", or "high"
    ) : ProviderSettings()

    @Serializable
    @SerialName("OpenAI")
    data class OpenAI(
        override val maxTokens: Int = 16384,
        val reasoningEffort: String? = null,      // "low", "medium", "high"
        val store: Boolean? = null
    ) : ProviderSettings()

    @Serializable
    @SerialName("Anthropic")
    data class Anthropic(
        override val maxTokens: Int = 16384,
        val enableThinking: Boolean = false,
        val thinkingBudget: Int? = null
    ) : ProviderSettings()

    @Serializable
    @SerialName("MistralAI")
    data class MistralAI(
        override val maxTokens: Int = 16384
    ) : ProviderSettings()

    @Serializable
    @SerialName("OpenRouter")
    data class OpenRouter(
        override val maxTokens: Int = 16384
    ) : ProviderSettings()

    @Serializable
    @SerialName("Nvidia")
    data class Nvidia(
        override val maxTokens: Int = 16384
    ) : ProviderSettings()

    @Serializable
    @SerialName("Ollama")
    data class Ollama(
        override val maxTokens: Int = 4096
    ) : ProviderSettings()

    fun withCommonParams(
        maxTokens: Int? = null
    ): ProviderSettings = when (this) {
        is Google -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is OpenAI -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is Anthropic -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is MistralAI -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is OpenRouter -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is Nvidia -> copy(maxTokens = maxTokens ?: this.maxTokens)
        is Ollama -> copy(maxTokens = maxTokens ?: this.maxTokens)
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
