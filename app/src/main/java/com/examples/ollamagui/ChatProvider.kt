package com.examples.ollamagui

import kotlinx.coroutines.flow.Flow

/** One chat service (Ollama, Gemini, Claude). All of them report progress as
 *  the same [Ev] events, so the UI does not care which one is active.
 *  Blocking calls must run on Dispatchers.IO. */
interface ChatProvider {
    /** Model names for the dropdown (blocking). */
    fun listModels(params: GenParams): List<String>

    /** Stream a reply to [userText] (+ [images]) after [history]. */
    fun stream(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): Flow<Ev>

    /** One-shot reply text (summaries; blocking). */
    fun complete(params: GenParams, system: String, prompt: String): String

    /** Stop the running request (Stop button). */
    fun cancel()

    /** True after Stop, until the next request starts. */
    val isCancelled: Boolean
}
