package com.examples.ollamagui

/** One turn in the transcript. `thinking` holds the model's reasoning stream. */
data class ChatMessage(
    val role: String,            // "user" or "assistant"
    var content: String = "",
    var thinking: String = "",
    var expanded: Boolean = false,   // is the thinking block open?
    var streaming: Boolean = false
)

/** Everything the request builder needs. Strings are kept raw and parsed lazily
 *  so an empty field simply drops out of the JSON rather than sending 0. */
data class GenParams(
    var host: String = "http://10.0.2.2:11434",
    var model: String = "",
    var endpoint: String = "/api/chat",   // or "/api/generate"
    var stream: Boolean = true,
    var think: Boolean = false,
    var history: Boolean = true,
    var temperature: String = "",
    var topP: String = "",
    var numCtx: String = "",
    var numPredict: String = "",
    var seed: String = "",
    var keepAlive: String = ""
)
