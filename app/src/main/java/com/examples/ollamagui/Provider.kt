package com.examples.ollamagui

/** Which service answers the chat. `presets` fill the model dropdown when the
 *  provider's model list can't be loaded. */
enum class Provider(val id: String, val label: String, val presets: List<String>) {
    OLLAMA(
        "ollama", "Ollama",
        listOf("gpt-oss:120b", "gpt-oss:20b", "qwen3-vl:235b-cloud", "glm-5:cloud", "deepseek-v3.1:671b-cloud")
    ),
    GEMINI(
        "gemini", "Gemini",
        listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.1-pro-preview")
    ),
    CLAUDE(
        "claude", "Claude",
        listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2")
    );

    companion object {
        fun of(id: String): Provider = values().firstOrNull { it.id == id } ?: OLLAMA
    }
}
