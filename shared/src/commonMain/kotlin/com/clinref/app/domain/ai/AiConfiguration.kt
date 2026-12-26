package com.clinref.app.domain.ai

import kotlinx.serialization.Serializable

@Serializable
data class AiConfiguration(
    val provider: AiProvider = AiProvider.OPENAI,
    val baseUrl: String = "",
    val model: String = "",
    val providerSettings: ProviderSettings = ProviderSettings.OpenAI(),
    val isConfigured: Boolean = false,
    val plannerModel: String = "",
    /** Optional thinking/reasoning level override for Planner & Selector ("low", "medium", "high", or null to inherit primary model). */
    val plannerThinkingLevel: String? = null
) {
    // Convenience accessors for common settings
    val temperature: Float get() = providerSettings.temperature
    val maxTokens: Int get() = providerSettings.maxTokens
}
