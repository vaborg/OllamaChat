package com.examples.ollamagui

import org.json.JSONArray
import org.json.JSONObject

/** Per-stream parse state: thinking open, searches/sources already shown. */
class GeminiState {
    var thinkOpen = false
    var maxTokens = false          // reply cut at maxOutputTokens
    val queries: MutableSet<String> = HashSet()
    val sources: MutableSet<String> = HashSet()
}

/** Pure request/response mapping for the Gemini REST API (JVM-tested). */
object GeminiMapping {

    /** Finish reasons that are a normal end; any other one is reported as an error. */
    private val OK_REASONS = setOf("", "STOP", "MAX_TOKENS", "FINISH_REASON_UNSPECIFIED")

    /** streamGenerateContent / generateContent body for a chat turn. */
    fun requestBody(
        params: GenParams,
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>
    ): String {
        val root = JSONObject()
        systemInstruction(history.filter { it.role == "system" && it.content.isNotBlank() }
            .joinToString("\n\n") { it.content })?.let { root.put("systemInstruction", it) }

        // Gemini wants alternating user/model turns: merge neighbours of the same role.
        val turns = ArrayList<Pair<String, JSONArray>>()
        fun add(role: String, parts: JSONArray) {
            if (parts.length() == 0) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                for (i in 0 until parts.length()) last.second.put(parts.get(i))
            } else {
                turns.add(role to parts)
            }
        }
        if (params.history) {
            for (m in history) {
                if (m.role == "system") continue
                if (m.role == "assistant" && m.content.isEmpty()) continue
                add(if (m.role == "user") "user" else "model", parts(m.content, m.images))
            }
        }
        add("user", parts(userText, images))
        val contents = JSONArray()
        for ((role, p) in turns) contents.put(JSONObject().put("role", role).put("parts", p))
        root.put("contents", contents)

        generationConfig(params, params.think)?.let { root.put("generationConfig", it) }
        if (params.web) {
            root.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }
        return root.toString()
    }

    /** generateContent body for a summary: system rules + one user message. */
    fun completeBody(params: GenParams, system: String, prompt: String): String {
        val root = JSONObject()
        systemInstruction(system)?.let { root.put("systemInstruction", it) }
        root.put(
            "contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", parts(prompt, emptyList()))
            )
        )
        // Summaries need the whole reply: no num_predict cap (thinking counts toward it).
        generationConfig(params.copy(numPredict = ""), think = false)?.let { root.put("generationConfig", it) }
        return root.toString()
    }

    /** Events for one streamed JSON chunk. */
    fun parseChunk(json: String, st: GeminiState): List<Ev> {
        val o = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }
        o.optJSONObject("error")?.let { return listOf(Ev.Err(it.optString("message", "Gemini error"))) }
        val block = o.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
        if (block.isNotEmpty()) return listOf(Ev.Err("Blocked by Gemini: $block"))

        val out = ArrayList<Ev>()
        val cand = o.optJSONArray("candidates")?.optJSONObject(0) ?: return out
        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val text = part.optString("text", "")
            if (text.isEmpty()) continue
            if (part.optBoolean("thought", false)) {
                if (!st.thinkOpen) {
                    out.add(Ev.ThinkStart)
                    st.thinkOpen = true
                }
                out.add(Ev.Think(text))
            } else {
                if (st.thinkOpen) {
                    out.add(Ev.ThinkEnd)
                    st.thinkOpen = false
                }
                out.add(Ev.Content(text))
            }
        }

        cand.optJSONObject("groundingMetadata")?.let { g ->
            val qs = g.optJSONArray("webSearchQueries") ?: JSONArray()
            for (i in 0 until qs.length()) {
                val q = qs.optString(i, "")
                if (q.isNotEmpty() && st.queries.add(q)) out.add(Ev.Activity("🔎 searching: $q"))
            }
            val chunks = g.optJSONArray("groundingChunks") ?: JSONArray()
            for (i in 0 until chunks.length()) {
                val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                val uri = web.optString("uri", "")
                if (uri.isEmpty() || !st.sources.add(uri)) continue
                out.add(Ev.Activity("🔗 ${web.optString("title", "").ifEmpty { uri }} — $uri"))
            }
        }

        val reason = cand.optString("finishReason", "")
        if (reason == "MAX_TOKENS") st.maxTokens = true
        if (reason !in OK_REASONS) out.add(Ev.Err("Gemini stopped the reply: $reason"))
        return out
    }

    /** Model ids that can chat (`models/` stripped) and the next page token. */
    fun parseModels(json: String): Pair<List<String>, String?> {
        val o = JSONObject(json)
        val arr = o.optJSONArray("models") ?: JSONArray()
        val names = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
            val canChat = (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            if (canChat) names.add(m.optString("name", "").removePrefix("models/"))
        }
        return names.filter { it.isNotEmpty() } to o.optString("nextPageToken", "").ifEmpty { null }
    }

    /** Non-thought text of a whole (non-streamed) response. */
    fun replyText(json: String): String {
        val parts = JSONObject(json).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        return (0 until parts.length()).mapNotNull { parts.optJSONObject(it) }
            .filter { !it.optBoolean("thought", false) }
            .joinToString("") { it.optString("text", "") }
    }

    fun errorText(code: Int, body: String): String {
        val msg = try {
            JSONObject(body).optJSONObject("error")?.optString("message", "")
        } catch (e: Exception) {
            null
        }
        return "HTTP $code: ${msg?.ifEmpty { null } ?: body.take(300)}"
    }

    // ---- helpers -------------------------------------------------------------

    private fun systemInstruction(text: String): JSONObject? =
        if (text.isBlank()) null
        else JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))

    private fun parts(text: String, images: List<ImageData>): JSONArray {
        val p = JSONArray()
        if (text.isNotEmpty()) p.put(JSONObject().put("text", text))
        for (img in images) {
            p.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().put("mimeType", img.mime).put("data", img.base64)
                )
            )
        }
        return p
    }

    private fun generationConfig(params: GenParams, think: Boolean): JSONObject? {
        val gc = JSONObject()
        fun num(s: String) = s.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
        num(params.temperature)?.let { gc.put("temperature", it) }
        num(params.topP)?.let { gc.put("topP", it) }
        params.numPredict.trim().toLongOrNull()?.takeIf { it > 0 }?.let { gc.put("maxOutputTokens", it) }
        params.seed.trim().toLongOrNull()?.let { gc.put("seed", it) }
        if (think) gc.put("thinkingConfig", JSONObject().put("includeThoughts", true))
        return if (gc.length() > 0) gc else null
    }
}
