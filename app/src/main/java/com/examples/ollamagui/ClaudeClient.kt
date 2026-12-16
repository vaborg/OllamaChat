package com.examples.ollamagui

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.http.StreamResponse
import com.anthropic.helpers.BetaMessageAccumulator
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent
import com.anthropic.models.beta.messages.BetaRefusalStopDetails
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive
import com.anthropic.models.beta.messages.BetaWebSearchTool20260318
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.IOException

/** Claude through the official Anthropic Java SDK (beta Messages endpoint, so
 *  the server-side refusal fallback can be used). Pure mapping lives in
 *  [ClaudeMapping] / [ClaudeStreamState]. */
class ClaudeClient : ChatProvider {

    @Volatile
    private var active: StreamResponse<BetaRawMessageStreamEvent>? = null

    @Volatile
    private var cancelled = false

    private var sdk: AnthropicClient? = null
    private var sdkKey = ""

    override val isCancelled: Boolean get() = cancelled

    override fun cancel() {
        cancelled = true
        try {
            active?.close()   // unblocks the stream read
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun client(key: String): AnthropicClient {
        val k = key.trim()
        val c = sdk
        if (c != null && k == sdkKey) return c
        return AnthropicOkHttpClient.builder().apiKey(k).build().also {
            sdk = it
            sdkKey = k
        }
    }

    override fun listModels(params: GenParams): List<String> =
        client(params.claudeKey).models().list().autoPager()
            .asSequence().take(200).map { it.id() }.toList()

    override fun stream(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): Flow<Ev> = flow {
        cancelled = false
        val st = ClaudeStreamState()
        var resumes = 0
        try {
            val model = params.model.trim()
            val b = baseParams(model, ClaudeMapping.maxTokens(params.numPredict), params.think)
            ClaudeMapping.systemText(history)?.let { b.system(it) }
            if (params.web) b.addTool(BetaWebSearchTool20260318.builder().build())
            for (t in ClaudeMapping.turns(history, userText, images, params.history)) {
                if (t.role == "user") b.addUserMessageOfContentBlockParams(blocks(t))
                else b.addAssistantMessage(t.text)
            }
            while (true) {
                if (cancelled) throw IOException("Canceled")
                val acc = BetaMessageAccumulator.create()
                var stop: BetaStopReason? = null
                var details: BetaRefusalStopDetails? = null
                val resp = client(params.claudeKey).beta().messages().createStreaming(b.build())
                active = resp
                if (cancelled) resp.close()
                resp.use {
                    for (ev in it.stream().iterator()) {
                        acc.accumulate(ev)
                        for (e in events(ev, st)) emit(e)
                        ev.messageDelta().orElse(null)?.let { md ->
                            md.delta().stopReason().orElse(null)?.let { r -> stop = r }
                            md.delta().stopDetails().orElse(null)?.let { d -> details = d }
                        }
                    }
                }
                active = null
                // A long server-side search can pause the turn: send it back to continue.
                if (stop == BetaStopReason.PAUSE_TURN && resumes < MAX_RESUMES) {
                    resumes++
                    b.addMessage(acc.message())
                    continue
                }
                for (e in st.finish()) emit(e)
                when (stop) {
                    BetaStopReason.REFUSAL -> emit(
                        Ev.Err(ClaudeMapping.refusalText(details?.category()?.orElse(null)?.toString()))
                    )
                    BetaStopReason.MAX_TOKENS -> emit(Ev.Done("Done (max tokens reached)"))
                    else -> emit(Ev.Done("Done"))
                }
                break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            for (ev in st.finish()) emit(ev)
            if (cancelled) emit(Ev.Done("Stopped"))
            else emit(Ev.Err(e.message ?: e.toString()))
        } finally {
            active = null
        }
    }.flowOn(Dispatchers.IO)

    override fun complete(params: GenParams, system: String, prompt: String): String {
        cancelled = false
        val model = params.model.trim()
        val b = baseParams(model, ClaudeMapping.SUMMARY_MAX_TOKENS, think = false)
        if (system.isNotBlank()) b.system(system)
        b.addUserMessage(prompt)
        // Streamed (not create()) so Stop can close it mid-reply.
        val acc = BetaMessageAccumulator.create()
        try {
            val resp = client(params.claudeKey).beta().messages().createStreaming(b.build())
            active = resp
            if (cancelled) resp.close()
            resp.use { r -> r.stream().forEach { acc.accumulate(it) } }
        } catch (e: Exception) {
            if (cancelled) throw IOException("Canceled")
            throw e
        } finally {
            active = null
        }
        if (cancelled) throw IOException("Canceled")
        val msg = acc.message()
        if (msg.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
            throw IOException(
                ClaudeMapping.refusalText(msg.stopDetails().orElse(null)?.category()?.orElse(null)?.toString())
            )
        }
        return msg.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
    }

    // ---- helpers -------------------------------------------------------------

    private fun baseParams(model: String, maxTokens: Long, think: Boolean): MessageCreateParams.Builder {
        val b = MessageCreateParams.builder().model(model).maxTokens(maxTokens)
        if (ClaudeMapping.adaptiveThinking(model)) {
            b.thinking(
                BetaThinkingConfigAdaptive.builder()
                    .display(
                        if (think) BetaThinkingConfigAdaptive.Display.SUMMARIZED
                        else BetaThinkingConfigAdaptive.Display.OMITTED
                    )
                    .build()
            )
        }
        if (ClaudeMapping.supportsFallback(model)) {
            b.fallbacksDefault()
            b.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
        }
        return b
    }

    private fun blocks(t: ClaudeTurn): List<BetaContentBlockParam> {
        val out = ArrayList<BetaContentBlockParam>()
        for (img in t.images) {
            val source = BetaBase64ImageSource.builder()
                .data(img.base64)
                .mediaType(mediaType(img.mime))
                .build()
            out.add(BetaContentBlockParam.ofImage(BetaImageBlockParam.builder().source(source).build()))
        }
        if (t.text.isNotEmpty() || out.isEmpty()) {
            out.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(t.text.ifEmpty { " " }).build()))
        }
        return out
    }

    private fun mediaType(mime: String): BetaBase64ImageSource.MediaType =
        when (mime.lowercase()) {
            "image/png" -> BetaBase64ImageSource.MediaType.IMAGE_PNG
            "image/gif" -> BetaBase64ImageSource.MediaType.IMAGE_GIF
            "image/webp" -> BetaBase64ImageSource.MediaType.IMAGE_WEBP
            else -> BetaBase64ImageSource.MediaType.IMAGE_JPEG   // converted images are JPEG
        }

    private fun events(ev: BetaRawMessageStreamEvent, st: ClaudeStreamState): List<Ev> {
        ev.contentBlockStart().orElse(null)?.let { s ->
            val cb = s.contentBlock()
            val idx = s.index()
            cb.serverToolUse().orElse(null)?.let { tool ->
                return st.onBlockStart(idx, "server_tool_use", tool.name().toString())
            }
            cb.webSearchToolResult().orElse(null)?.let { r ->
                val list = r.content().resultBlocks().orElse(null).orEmpty()
                return st.onBlockStart(idx, "web_search_tool_result", null) +
                        st.onSearchResults(list.map { it.title() to it.url() })
            }
            val type = when {
                cb.thinking().isPresent -> "thinking"
                cb.text().isPresent -> "text"
                else -> "other"
            }
            return st.onBlockStart(idx, type, null)
        }
        ev.contentBlockDelta().orElse(null)?.let { d ->
            val delta = d.delta()
            delta.text().orElse(null)?.let { return st.onTextDelta(it.text()) }
            delta.thinking().orElse(null)?.let { return st.onThinkingDelta(it.thinking()) }
            delta.inputJson().orElse(null)?.let { return st.onInputJson(d.index(), it.partialJson()) }
            return emptyList()
        }
        ev.contentBlockStop().orElse(null)?.let { s -> return st.onBlockStop(s.index()) }
        return emptyList()
    }

    companion object {
        private const val MAX_RESUMES = 3
    }
}
