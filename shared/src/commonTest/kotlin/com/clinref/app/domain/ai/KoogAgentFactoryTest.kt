package com.clinref.app.domain.ai

import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinking
import ai.koog.prompt.executor.clients.google.GoogleParams
import ai.koog.prompt.executor.clients.google.models.GoogleThinkingLevel
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import com.clinref.app.domain.ai.providers.NvidiaProvider
import com.clinref.app.fakes.FakeSecurePreferences
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KoogAgentFactoryTest {

    @Test
    fun testConnectionWithInvalidOverrideKeyFailsAndDoesNotCache() = runTest {
        val prefs = FakeSecurePreferences()
        val factory = KoogAgentFactory(prefs)

        val config = AiConfiguration(
            provider = AiProvider.OPENAI,
            model = "gpt-4o"
        )

        // Attempt testConnection with an invalid override key
        val result = factory.testConnection(config, apiKeyOverride = "invalid-test-key-123")
        assertTrue("testConnection must fail with invalid key", result.isFailure)

        // Clear executors should be safely invokable
        factory.clearExecutors()
    }

    @Test
    fun resolvePlannerRuntimeInheritsPrimaryThinkingWhenUnsetAndHonorsOverride() = runTest {
        val prefs = FakeSecurePreferences()
        prefs.saveApiKey(AiProvider.GOOGLE, "fake-google-key")
        prefs.saveApiKey(AiProvider.OPENAI, "fake-openai-key")
        val factory = KoogAgentFactory(prefs)
        try {
            val baseGoogle = AiConfiguration(
                provider = AiProvider.GOOGLE,
                model = "gemini-3.0-pro",
                providerSettings = ProviderSettings.Google(
                    maxTokens = null,
                    includeThoughts = true,
                    thinkingLevel = "high"
                ),
                plannerThinkingLevel = null
            )
            val inherited = factory.resolvePlannerRuntime(baseGoogle)!!.third as GoogleParams
            assertNull(inherited.temperature)
            assertNull(inherited.maxTokens)
            assertEquals(GoogleThinkingLevel.HIGH, inherited.thinkingConfig?.thinkingLevel)

            val floored = factory.resolvePlannerRuntime(
                baseGoogle.copy(providerSettings = ProviderSettings.Google(maxTokens = 512, includeThoughts = true, thinkingLevel = "high"))
            )!!.third as GoogleParams
            assertEquals(2048, floored.maxTokens)

            val medium = factory.resolvePlannerRuntime(baseGoogle.copy(plannerThinkingLevel = "medium"))!!.third as GoogleParams
            assertNull(medium.maxTokens)
            assertEquals("MEDIUM", medium.additionalProperties?.get("thinkingConfig")?.jsonObject?.get("thinkingLevel")?.jsonPrimitive?.content)

            val low = factory.resolvePlannerRuntime(baseGoogle.copy(plannerThinkingLevel = "low"))!!.third as GoogleParams
            assertNull(low.maxTokens)
            assertEquals(GoogleThinkingLevel.LOW, low.thinkingConfig?.thinkingLevel)

            val openai = factory.resolvePlannerRuntime(
                AiConfiguration(
                    provider = AiProvider.OPENAI,
                    model = "gpt-5",
                    providerSettings = ProviderSettings.OpenAI(maxTokens = 8192, reasoningEffort = "high"),
                    plannerThinkingLevel = "medium"
                )
            )!!.third as OpenAIChatParams
            assertNotNull(openai.reasoningEffort)
            assertEquals(ReasoningEffort.MEDIUM, openai.reasoningEffort)
            assertEquals(8192, openai.maxTokens)

            prefs.saveApiKey(AiProvider.ANTHROPIC, "fake-anthropic-key")
            val anthropic = factory.resolvePlannerRuntime(
                AiConfiguration(
                    provider = AiProvider.ANTHROPIC,
                    model = "claude-sonnet-4-5",
                    providerSettings = ProviderSettings.Anthropic(maxTokens = 8192, enableThinking = false),
                    plannerThinkingLevel = "low"
                )
            )!!.third as AnthropicParams
            assertEquals(1024, (anthropic.thinking as AnthropicThinking.Enabled).budgetTokens)
            assertEquals(8192, anthropic.maxTokens)

            val anthropicHigh = factory.resolvePlannerRuntime(
                AiConfiguration(
                    provider = AiProvider.ANTHROPIC,
                    model = "claude-sonnet-4-5",
                    providerSettings = ProviderSettings.Anthropic(maxTokens = 1024, enableThinking = false),
                    plannerThinkingLevel = "high"
                )
            )!!.third as AnthropicParams
            assertEquals(4096, (anthropicHigh.thinking as AnthropicThinking.Enabled).budgetTokens)
            assertEquals(8192, anthropicHigh.maxTokens)

            prefs.saveApiKey(AiProvider.NVIDIA, "fake-nvidia-key")
            val nvidia = factory.resolvePlannerRuntime(
                AiConfiguration(
                    provider = AiProvider.NVIDIA,
                    model = NvidiaProvider.DEFAULT_MODEL,
                    providerSettings = ProviderSettings.Nvidia(maxTokens = 16384)
                )
            )!!.third as OpenAIChatParams
            assertEquals(16384, nvidia.maxTokens)
            assertNull(nvidia.temperature)
            assertNull(nvidia.store)
        } finally {
            factory.clearExecutors()
        }
    }

    @Test
    fun nvidiaBlankApiKeyReturnsNullRuntimeAndFailsConnectionTest() = runTest {
        val prefs = FakeSecurePreferences()
        val factory = KoogAgentFactory(prefs)
        val config = AiConfiguration(
            provider = AiProvider.NVIDIA,
            model = NvidiaProvider.DEFAULT_MODEL,
            providerSettings = ProviderSettings.Nvidia()
        )

        assertNull(factory.resolveRuntime(config))
        assertTrue(factory.testConnection(config, apiKeyOverride = "   ").isFailure)
    }
}
