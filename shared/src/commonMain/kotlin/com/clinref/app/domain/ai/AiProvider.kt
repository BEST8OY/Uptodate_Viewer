package com.clinref.app.domain.ai

enum class AiProvider(val displayName: String) {
    OPENAI("OpenAI"),
    ANTHROPIC("Anthropic"),
    GOOGLE("Google"),
    MISTRAL("Mistral AI"),
    OPENROUTER("OpenRouter"),
    NVIDIA("NVIDIA"),
    OLLAMA("Ollama (Local)")
}
