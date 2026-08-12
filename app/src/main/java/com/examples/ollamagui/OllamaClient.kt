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
    data class Done(val status: String) : Ev()
    data class Err(val message: String) : Ev()
}

class OllamaClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)   // streaming: never time out mid-reply
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    /** Abort the in-flight streaming request, if any (wired to the Stop button). */
    fun cancel() {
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

    /** Assemble the exact JSON body that will be POSTed. */
    fun buildBody(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        imagesB64: List<String>
    ): String {
        val root = JSONObject()
        root.put("model", params.model)
        root.put("stream", params.stream)
        if (params.think) root.put("think", true)

        val options = JSONObject()
        putDouble(options, "temperature", params.temperature)
        putDouble(options, "top_p", params.topP)
        putInt(options, "num_ctx", params.numCtx)
        putInt(options, "num_predict", params.numPredict)
        putInt(options, "seed", params.seed)
        if (options.length() > 0) root.put("options", options)
        if (params.keepAlive.isNotBlank()) root.put("keep_alive", params.keepAlive.trim())

        if (params.endpoint == "/api/chat") {
            val messages = JSONArray()
            if (params.history) {
                for (m in history) {
                    messages.put(
                        JSONObject()
                            .put("role", m.role)
                            .put("content", m.content)
                    )
                }
            }
            val user = JSONObject()
                .put("role", "user")
                .put("content", userText)
            if (imagesB64.isNotEmpty()) user.put("images", JSONArray(imagesB64))
            messages.put(user)
            root.put("messages", messages)
        } else {
            root.put("prompt", userText)
            if (imagesB64.isNotEmpty()) root.put("images", JSONArray(imagesB64))
        }
        return root.toString()
    }

    /** POST the request and stream events. Cancellation-safe: pressing Stop
     *  cancels the OkHttp call, which unblocks the read and ends the flow. */
    fun stream(params: GenParams, body: String): Flow<Ev> = flow {
        val url = params.host.trimEnd('/') + params.endpoint
        val req = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .auth(params.apiKey)
            .build()

        val call = http.newCall(req)
        activeCall = call
        try {
            call.execute().use { resp ->
                val respBody = resp.body
                if (respBody == null) {
                    emit(Ev.Err("Empty response (HTTP ${resp.code})"))
                    return@use
                }
                if (!resp.isSuccessful) {
                    val txt = respBody.string()
                    val msg = try {
                        JSONObject(txt).optString("error", txt)
                    } catch (e: Exception) {
                        txt
                    }
                    emit(Ev.Err("HTTP ${resp.code}: ${msg.take(300)}"))
                    return@use
                }

                var thinkOpen = false
                if (params.stream) {
                    val source = respBody.source()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isBlank()) continue
                        thinkOpen = handleLine(line, params.endpoint, thinkOpen)
                    }
                } else {
                    thinkOpen = handleLine(respBody.string(), params.endpoint, thinkOpen)
                }
                if (thinkOpen) emit(Ev.ThinkEnd)
                emit(Ev.Done("Done"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (call.isCanceled()) emit(Ev.Done("Stopped"))
            else emit(Ev.Err(e.message ?: e.toString()))
        } finally {
            activeCall = null
        }
    }.flowOn(Dispatchers.IO)

    private fun putDouble(o: JSONObject, key: String, raw: String) {
        val s = raw.trim()
        if (s.isEmpty()) return
        s.toDoubleOrNull()?.let { o.put(key, it) }
    }

    private fun putInt(o: JSONObject, key: String, raw: String) {
        val s = raw.trim()
        if (s.isEmpty()) return
        s.toLongOrNull()?.let { o.put(key, it) }
    }
}

/** Parse one NDJSON object and emit the pieces. Returns the new thinking state. */
private suspend fun FlowCollector<Ev>.handleLine(
    line: String,
    endpoint: String,
    thinkOpenIn: Boolean
): Boolean {
    var thinkOpen = thinkOpenIn
    val obj = try {
        JSONObject(line)
    } catch (e: Exception) {
        return thinkOpen   // skip keep-alive blanks / partial noise
    }

    val error = obj.optString("error", "")
    if (error.isNotEmpty()) {
        emit(Ev.Err(error))
        return thinkOpen
    }

    var piece = ""
    var think = ""
    if (endpoint == "/api/chat") {
        obj.optJSONObject("message")?.let { m ->
            piece = m.optString("content", "")
            think = m.optString("thinking", "")
        }
    } else {
        piece = obj.optString("response", "")
        think = obj.optString("thinking", "")
    }

    if (think.isNotEmpty()) {
        if (!thinkOpen) {
            emit(Ev.ThinkStart)
            thinkOpen = true
        }
        emit(Ev.Think(think))
    }
    if (piece.isNotEmpty()) {
        if (thinkOpen) {
            emit(Ev.ThinkEnd)
            thinkOpen = false
        }
        emit(Ev.Content(piece))
    }
    return thinkOpen
}
