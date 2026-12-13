package com.jarvis.app

/**
 * Provedores de IA suportados. Todos, menos a Anthropic, falam o formato "chat completions" da OpenAI.
 * [fallbackModels] só vale até você tocar em "Atualizar lista" nos Ajustes (a lista real vem da API do provedor).
 */
enum class Provider(
    val id: String,
    val label: String,
    val baseUrl: String,
    val fallbackModels: List<String>,
) {
    ANTHROPIC(
        "anthropic", "Claude (Anthropic)", "https://api.anthropic.com/v1",
        listOf("claude-sonnet-5-5", "claude-opus-5-5", "claude-haiku-5-5", "claude-fable-5-2")
    ),
    OPENAI(
        "openai", "ChatGPT (OpenAI)", "https://api.openai.com/v1",
        listOf("gpt-6.2-sol", "gpt-6.2-astra", "gpt-5.6-luna")
    ),
    GEMINI(
        "gemini", "Gemini (Google)", "https://generativelanguage.googleapis.com/v1beta/openai",
        listOf("gemini-3.8-flash", "gemini-3.7-flash")
    ),
    GROK(
        "grok", "Grok (xAI)", "https://api.x.ai/v1",
        listOf("grok-4.6", "grok-4.3")
    ),
    OPENROUTER(
        "openrouter", "OpenRouter (vários modelos)", "https://openrouter.ai/api/v1",
        listOf("openrouter/auto")
    );

    val isAnthropic: Boolean get() = this == ANTHROPIC

    companion object {
        fun fromId(id: String): Provider = values().firstOrNull { it.id == id } ?: ANTHROPIC
    }
}
