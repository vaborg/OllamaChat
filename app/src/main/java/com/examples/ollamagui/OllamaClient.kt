package com.examples.ollamagui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Streaming events, mirroring the desktop client's thinking/content split. */
sealed class Ev {
    object ThinkStart : Ev()
    data class Think(val text: String) : Ev()
    object ThinkEnd : Ev()
    data class Content(val text: String) : Ev()
    data class Activity(val text: String) : Ev()   // web tool use, shown above the reply
    data class Done(val status: String) : Ev()
    data class Err(val message: String) : Ev()
}

class OllamaClient : ChatProvider {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)   // streaming: never time out mid-reply
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    /** Same pool, but web tool calls must not hang forever. */
    private val webHttp = http.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var cancelled = false

    /** True after Stop, until the next request starts. */
    override val isCancelled: Boolean get() = cancelled

    /** Abort the in-flight request, if any (wired to the Stop button). Also
     *  stops a web-tool round between HTTP calls. */
    override fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    /** Attach "Authorization: Bearer <key>" when a key is present (required for
     *  Ollama Cloud at https://ollama.com; harmless/ignored for local servers). */
    private fun Request.Builder.auth(key: String): Request.Builder =
        if (key.isNotBlank()) header("Authorization", "Bearer ${key.trim()}") else this

    /** GET /api/tags — blocking; call from a background dispatcher.
     *  Note: against the cloud host this may return an empty list rather than the
     *  cloud catalogue, so the caller falls back to a preset list. */
    fun listModels(host: String, apiKey: String): List<String> {
        val url = host.trimEnd('/') + "/api/tags"
        val req = Request.Builder().url(url).get().auth(apiKey).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            val arr = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                out.add(arr.getJSONObject(i).getString("name"))
            }
            return out
        }
    }

    override fun listModels(params: GenParams): List<String> =
        listModels(params.host, params.apiKey)

    override fun stream(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): Flow<Ev> = stream(params, buildBody(params, history, userText, images))

    /** Assemble the exact JSON body that will be POSTed. */
    fun buildBody(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): String {
        val root = JSONObject()
        root.put("model", params.model)
        root.put("stream", params.stream)
        if (params.think) root.put("think", true)

        putOptions(root, params)

        // A loaded GitHub summary (role "system") is background for every
        // request, so it is sent even with History off.
        val system = history.filter { it.role == "system" && it.content.isNotBlank() }

        if (params.endpoint == "/api/chat") {
            val messages = JSONArray()
            for (s in system) {
                messages.put(JSONObject().put("role", "system").put("content", s.content))
            }
            if (params.history) {
                for (m in history) {
                    if (m.role == "system") continue
                    // A reply that failed or was stopped before any text has
                    // nothing useful to resend.
                    if (m.role == "assistant" && m.content.isEmpty()) continue
                    val o = JSONObject()
                        .put("role", m.role)
                        .put("content", m.content)
                    if (m.images.isNotEmpty()) o.put("images", JSONArray(m.images.map { it.base64 }))
                    messages.put(o)
                }
            }
            val user = JSONObject()
                .put("role", "user")
                .put("content", userText)
            if (images.isNotEmpty()) user.put("images", JSONArray(images.map { it.base64 }))
            messages.put(user)
            root.put("messages", messages)
            if (params.web) root.put("tools", WebTools.toolsJson())
        } else {
            if (system.isNotEmpty()) {
                root.put("system", system.joinToString("\n\n") { it.content })
            }
            root.put("prompt", userText)
            if (images.isNotEmpty()) root.put("images", JSONArray(images.map { it.base64 }))
        }
        return root.toString()
    }

    /** POST the request and stream events. Cancellation-safe: pressing Stop
     *  cancels the OkHttp call, which unblocks the read and ends the flow.
     *
     *  With web tools on (/api/chat + params.web), this is a loop: when the
     *  model answers with tool_calls, run them against Ollama's web API, add
     *  the assistant + tool messages to the request and POST again. After
     *  MAX_ROUNDS tool rounds the tools are removed so the model must answer. */
    fun stream(params: GenParams, body: String): Flow<Ev> = flow {
        cancelled = false
        var useTools = params.web && params.endpoint == "/api/chat"
        val root = JSONObject(body)
        var rounds = 0
        var anyContent = false
        var keyWarned = false
        try {
            while (true) {
                val st = RoundState(separator = if (anyContent) "\n\n" else "")
                if (!runRound(params, root.toString(), st)) return@flow   // error emitted
                if (st.content.isNotEmpty()) anyContent = true

                if (!useTools || st.calls.isEmpty()) {
                    emit(Ev.Done("Done"))
                    return@flow
                }

                rounds++
                val messages = root.getJSONArray("messages")
                messages.put(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", st.content.toString())
                        .put("tool_calls", WebTools.normalizeToolCalls(st.rawCalls))
                )
                for (call in st.calls) {
                    emit(Ev.Activity(WebTools.activityLine(call)))
                    val result = if (params.apiKey.isBlank()) {
                        if (!keyWarned) {
                            emit(Ev.Activity(NO_KEY_MSG))
                            keyWarned = true
                        }
                        "Error: no Ollama API key configured"
                    } else {
                        runTool(call, params.apiKey)
                    }
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_name", call.name)
                            .put("content", result)
                    )
                }
                if (rounds >= WebTools.MAX_ROUNDS) {
                    root.remove("tools")
                    useTools = false   // next round is final whatever the model sends
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cancelled) emit(Ev.Done("Stopped"))
            else emit(Ev.Err(e.message ?: e.toString()))
        } finally {
            activeCall = null
        }
    }.flowOn(Dispatchers.IO)

    /** One POST to the chat host; emits thinking/content events and collects
     *  tool calls into [st]. Returns false if an error event was emitted. */
    private suspend fun FlowCollector<Ev>.runRound(
        params: GenParams,
        body: String,
        st: RoundState
    ): Boolean {
        val url = params.host.trimEnd('/') + params.endpoint
        val req = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .auth(params.apiKey)
            .build()

        val call = startCall(http, req)
        call.execute().use { resp ->
            val respBody = resp.body
            if (respBody == null) {
                emit(Ev.Err("Empty response (HTTP ${resp.code})"))
                return false
            }
            if (!resp.isSuccessful) {
                val txt = respBody.string()
                val msg = try {
                    JSONObject(txt).optString("error", txt)
                } catch (e: Exception) {
                    txt
                }
                emit(Ev.Err("HTTP ${resp.code}: ${msg.take(300)}"))
                return false
            }

            if (params.stream) {
                val source = respBody.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    handleLine(line, params.endpoint, st)
                }
            } else {
                handleLine(respBody.string(), params.endpoint, st)
            }
            if (st.thinkOpen) {
                emit(Ev.ThinkEnd)
                st.thinkOpen = false
            }
            return !st.failed
        }
    }

    /** Sampling options + keep_alive from Parameters; empty fields are left out. */
    private fun putOptions(root: JSONObject, params: GenParams) {
        val options = JSONObject()
        putDouble(options, "temperature", params.temperature)
        putDouble(options, "top_p", params.topP)
        putInt(options, "num_ctx", params.numCtx)
        putInt(options, "num_predict", params.numPredict)
        putInt(options, "seed", params.seed)
        if (options.length() > 0) root.put("options", options)
        if (params.keepAlive.isNotBlank()) root.put("keep_alive", params.keepAlive.trim())
    }

    /** Body of [complete]: system + user message, the user's options, no
     *  streaming, thinking or tools. */
    fun completeBody(params: GenParams, system: String, prompt: String): String {
        val root = JSONObject()
            .put("model", params.model)
            .put("stream", false)
            .put("think", false)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", prompt))
            )
        putOptions(root, params)
        return root.toString()
    }

    /** One-shot, non-streaming /api/chat call that returns the reply text.
     *  Blocking: call from Dispatchers.IO. Stop ([cancel]) aborts it with an
     *  IOException. */
    override fun complete(params: GenParams, system: String, prompt: String): String {
        cancelled = false
        val body = completeBody(params, system, prompt)
        val req = Request.Builder()
            .url(params.host.trimEnd('/') + "/api/chat")
            .post(body.toRequestBody("application/json".toMediaType()))
            .auth(params.apiKey)
            .build()
        try {
            return startCall(http, req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = try {
                        JSONObject(txt).optString("error", txt)
                    } catch (e: Exception) {
                        txt
                    }
                    throw IOException("HTTP ${resp.code}: ${msg.take(300)}")
                }
                JSONObject(txt).optJSONObject("message")?.optString("content", "").orEmpty()
            }
        } finally {
            activeCall = null
        }
    }

    /** Run one web tool against ollama.com. Returns the text handed back to the
     *  model; failures become "Error: …" text so the model can carry on. A Stop
     *  press is rethrown so the whole flow ends. */
    private fun runTool(call: ToolCall, apiKey: String): String {
        val (url, payload) = when (call.name) {
            "web_search" -> WebTools.SEARCH_URL to JSONObject()
                .put("query", call.args.optString("query", ""))
                .put("max_results", WebTools.MAX_RESULTS)
            "web_fetch" -> WebTools.FETCH_URL to JSONObject()
                .put("url", call.args.optString("url", ""))
            else -> return "Error: unknown tool ${call.name}"
        }
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .auth(apiKey)
            .build()
        return try {
            startCall(webHttp, req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) "Error: HTTP ${resp.code}"
                else if (call.name == "web_search") WebTools.formatSearch(txt)
                else WebTools.formatFetch(txt)
            }
        } catch (e: IOException) {
            if (cancelled) throw e
            "Error: ${e.message ?: e.toString()}"
        } catch (e: Exception) {
            "Error: bad response (${e.message})"
        } finally {
            activeCall = null
        }
    }

    /** Register the call so Stop can cancel it; refuse to start after Stop. */
    private fun startCall(client: OkHttpClient, req: Request): Call {
        if (cancelled) throw IOException("Canceled")
        val call = client.newCall(req)
        activeCall = call
        if (cancelled) call.cancel()   // Stop raced in between
        return call
    }

    companion object {
        const val NO_KEY_MSG = "Web search needs an API key (Config)"
    }

    private fun putDouble(o: JSONObject, key: String, raw: String) {
        val s = raw.trim()
        if (s.isEmpty()) return
        s.replace(',', '.').toDoubleOrNull()?.let { o.put(key, it) }
    }

    private fun putInt(o: JSONObject, key: String, raw: String) {
        val s = raw.trim()
        if (s.isEmpty()) return
        s.toLongOrNull()?.let { o.put(key, it) }
    }
}

/** Per-request parse state. `separator` is emitted once before the first
 *  content of this round, so answers from successive tool rounds don't run
 *  together. */
internal class RoundState(var separator: String = "") {
    var thinkOpen = false
    var failed = false
    val content = StringBuilder()
    val rawCalls = JSONArray()
    val calls = ArrayList<ToolCall>()
}

/** Parse one NDJSON object, emit the pieces and collect tool calls into [st]. */
private suspend fun FlowCollector<Ev>.handleLine(
    line: String,
    endpoint: String,
    st: RoundState
) {
    val obj = try {
        JSONObject(line)
    } catch (e: Exception) {
        return   // skip keep-alive blanks / partial noise
    }

    val error = obj.optString("error", "")
    if (error.isNotEmpty()) {
        emit(Ev.Err(error))
        st.failed = true
        return
    }

    var piece = ""
    var think = ""
    if (endpoint == "/api/chat") {
        obj.optJSONObject("message")?.let { m ->
            piece = m.optString("content", "")
            think = m.optString("thinking", "")
            // Tool calls may arrive in any chunk (often one with empty content).
            m.optJSONArray("tool_calls")?.let { arr ->
                for (i in 0 until arr.length()) st.rawCalls.put(arr.get(i))
            }
            st.calls.addAll(WebTools.parseToolCalls(m))
        }
    } else {
        piece = obj.optString("response", "")
        think = obj.optString("thinking", "")
    }

    if (think.isNotEmpty()) {
        if (!st.thinkOpen) {
            emit(Ev.ThinkStart)
            st.thinkOpen = true
        }
        emit(Ev.Think(think))
    }
    if (piece.isNotEmpty()) {
        if (st.thinkOpen) {
            emit(Ev.ThinkEnd)
            st.thinkOpen = false
        }
        if (st.separator.isNotEmpty()) {
            emit(Ev.Content(st.separator))
            st.separator = ""
        }
        st.content.append(piece)
        emit(Ev.Content(piece))
    }
}
