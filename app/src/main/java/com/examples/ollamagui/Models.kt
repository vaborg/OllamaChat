package com.examples.ollamagui

/** One turn in the transcript. `thinking` holds the model's reasoning stream. */
data class ChatMessage(
    val role: String,            // "user" or "assistant"
    var content: String = "",
    var thinking: String = "",
    var activity: String = "",       // web-tool lines ("🔎 searching: …"); never sent to the model
    var error: String = "",          // "[Error] …" lines; shown, never sent to the model
    var images: List<ImageData> = emptyList(),   // user turns; resent with history
    var expanded: Boolean = false,   // is the thinking block open?
    var streaming: Boolean = false
)

/** An attached image: MIME type (Claude and Gemini need it) + base64 bytes. */
data class ImageData(val mime: String, val base64: String)

/** GitHub summary settings (⋮ → GitHub…). `repo` is "owner/name" or just
 *  "name" (owner = login); `model` empty means the current chat model. */
data class GitHubConfig(
    var login: String = "",
    var token: String = "",
    var repo: String = "",
    var model: String = ""
)

/** Everything the request builder needs. Strings are kept raw and parsed lazily
 *  so an empty field simply drops out of the JSON rather than sending 0.
 *
 *  Default host is Ollama Cloud (https://ollama.com). For a local server use
 *  http://<machine-ip>:11434, or http://10.0.2.2:11434 from the emulator.
 *  `apiKey` is sent as "Authorization: Bearer <key>" and is required for cloud
 *  and for web search (always https://ollama.com, whatever the chat host). */
data class GenParams(
    var host: String = "https://ollama.com",
    var model: String = "",
    var apiKey: String = "",
    var endpoint: String = "/api/chat",   // or "/api/generate"
    var stream: Boolean = true,
    var think: Boolean = false,
    var history: Boolean = true,
    var web: Boolean = false,             // offer web_search / web_fetch tools (/api/chat only)
    var temperature: String = "",
    var topP: String = "",
    var numCtx: String = "",
    var numPredict: String = "",
    var seed: String = "",
    var keepAlive: String = "",
    var provider: String = "ollama",      // Provider.id; `model` is this provider's model
    var geminiKey: String = "",
    var claudeKey: String = ""            // `apiKey` stays the Ollama key
) {
    val activeProvider: Provider get() = Provider.of(provider)
    val activeKey: String get() = keyFor(activeProvider)

    fun keyFor(p: Provider): String = when (p) {
        Provider.OLLAMA -> apiKey
        Provider.GEMINI -> geminiKey
        Provider.CLAUDE -> claudeKey
    }
}
