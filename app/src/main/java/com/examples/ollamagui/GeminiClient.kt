package com.examples.ollamagui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Google Gemini over REST (generativelanguage.googleapis.com, v1beta).
 *  Mapping lives in [GeminiMapping]; this class only does HTTP. */
class GeminiClient(private val http: OkHttpClient = defaultHttp()) : ChatProvider {

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var cancelled = false

    override val isCancelled: Boolean get() = cancelled

    override fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    override fun listModels(params: GenParams): List<String> {
        val out = ArrayList<String>()
        var token: String? = null
        for (page in 0 until MAX_PAGES) {
            val url = BASE.newBuilder().addPathSegment("models")
                .addQueryParameter("pageSize", "100")
                .apply { token?.let { addQueryParameter("pageToken", it) } }
                .build()
            val body = send(request(url, params.geminiKey).get().build())
            val (names, next) = GeminiMapping.parseModels(body)
            out.addAll(names)
            token = next ?: break
        }
        return out
    }

    override fun stream(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): Flow<Ev> = flow {
        cancelled = false
        val st = GeminiState()
        try {
            val body = GeminiMapping.requestBody(params, history, userText, images)
            val method = if (params.stream) "streamGenerateContent" else "generateContent"
            val req = request(modelUrl(params.model, method, sse = params.stream), params.geminiKey)
                .post(body.toRequestBody(JSON))
                .build()
            val call = startCall(req)
            call.execute().use { resp ->
                val rb = resp.body
                if (!resp.isSuccessful || rb == null) {
                    emit(Ev.Err(GeminiMapping.errorText(resp.code, rb?.string().orEmpty())))
                    return@flow
                }
                var failed = false
                suspend fun handle(json: String) {
                    for (ev in GeminiMapping.parseChunk(json, st)) {
                        if (ev is Ev.Err) failed = true
                        emit(ev)
                    }
                }
                if (params.stream) {
                    val source = rb.source()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (line.startsWith("data:")) handle(line.removePrefix("data:").trim())
                    }
                } else {
                    handle(rb.string())
                }
                if (st.thinkOpen) emit(Ev.ThinkEnd)
                if (!failed) emit(Ev.Done(if (st.maxTokens) "Done (max tokens reached)" else "Done"))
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

    override fun complete(params: GenParams, system: String, prompt: String): String {
        cancelled = false
        val req = request(modelUrl(params.model, "generateContent", sse = false), params.geminiKey)
            .post(GeminiMapping.completeBody(params, system, prompt).toRequestBody(JSON))
            .build()
        try {
            return GeminiMapping.replyText(send(req, track = true))
        } finally {
            activeCall = null
        }
    }

    // ---- plumbing -------------------------------------------------------------

    private fun modelUrl(model: String, method: String, sse: Boolean): HttpUrl =
        BASE.newBuilder()
            .addPathSegment("models")
            .addPathSegment("${model.trim().removePrefix("models/")}:$method")
            .apply { if (sse) addQueryParameter("alt", "sse") }
            .build()

    private fun request(url: HttpUrl, key: String): Request.Builder =
        Request.Builder().url(url).header("x-goog-api-key", key.trim())

    private fun startCall(req: Request): Call {
        if (cancelled) throw IOException("Canceled")
        val call = http.newCall(req)
        activeCall = call
        if (cancelled) call.cancel()
        return call
    }

    private fun send(req: Request, track: Boolean = false): String {
        val call = if (track) startCall(req) else http.newCall(req)
        return call.execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException(GeminiMapping.errorText(resp.code, txt))
            txt
        }
    }

    companion object {
        private val BASE = "https://generativelanguage.googleapis.com/v1beta/".toHttpUrl()
        private val JSON = "application/json".toMediaType()
        private const val MAX_PAGES = 5

        private fun defaultHttp() = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)   // streaming: never time out mid-reply
            .build()
    }
}
