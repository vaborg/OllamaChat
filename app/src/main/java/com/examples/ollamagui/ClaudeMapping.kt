package com.examples.ollamagui

import org.json.JSONObject

/** One Claude message: role "user" or "assistant". */
data class ClaudeTurn(val role: String, val text: String, val images: List<ImageData>)

/** Pure request mapping for Claude (JVM-tested; no SDK types here). */
object ClaudeMapping {

    const val DEFAULT_MAX_TOKENS = 32000L
    const val SUMMARY_MAX_TOKENS = 16000L

    /** Models that accept the server-side refusal fallback. */
    private val FALLBACK_MODELS = setOf(
        "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5"
    )

    /** Older models take budget-based thinking only; send them no thinking config. */
    private val NO_ADAPTIVE_PREFIXES = listOf(
        "claude-3", "claude-haiku-4-5", "claude-sonnet-4-5", "claude-opus-4-5",
        "claude-opus-4-1", "claude-opus-4-0", "claude-sonnet-4-0",
        "claude-opus-4-2025", "claude-sonnet-4-2025"
    )

    /** Num predict → max_tokens; empty or invalid → [DEFAULT_MAX_TOKENS]. */
    fun maxTokens(numPredict: String): Long =
        numPredict.trim().toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS

    fun supportsFallback(model: String): Boolean = model.trim() in FALLBACK_MODELS

    fun adaptiveThinking(model: String): Boolean =
        NO_ADAPTIVE_PREFIXES.none { model.trim().startsWith(it) }

    /** System rows (e.g. a loaded summary) joined; null when none. */
    fun systemText(history: List<ChatMessage>): String? =
        history.filter { it.role == "system" && it.content.isNotBlank() }
            .joinToString("\n\n") { it.content }
            .ifEmpty { null }

    /** Messages for the request: history (if on) + the new user turn. System and
     *  empty assistant rows are skipped, neighbours of the same role merged, and
     *  leading assistant turns dropped (the conversation must start with user). */
    fun turns(
        history: List<ChatMessage>,
        userText: String,
        images: List<ImageData>,
        includeHistory: Boolean
    ): List<ClaudeTurn> {
        val out = ArrayList<ClaudeTurn>()
        fun add(role: String, text: String, imgs: List<ImageData>) {
            if (text.isEmpty() && imgs.isEmpty()) return
            if (out.isEmpty() && role != "user") return
            val last = out.lastOrNull()
            if (last != null && last.role == role) {
                val merged = listOf(last.text, text).filter { it.isNotEmpty() }.joinToString("\n\n")
                out[out.size - 1] = ClaudeTurn(role, merged, last.images + imgs)
            } else {
                out.add(ClaudeTurn(role, text, imgs))
            }
        }
        if (includeHistory) {
            for (m in history) {
                when (m.role) {
                    "user" -> add("user", m.content, m.images)
                    "assistant" -> add("assistant", m.content, emptyList())
                }
            }
        }
        add("user", userText, images)
        return out
    }

    fun refusalText(category: String?): String =
        "Claude declined to answer" +
                (if (category.isNullOrBlank()) "" else " ($category)") +
                ". Try rephrasing, or another model."
}

/** Turns Claude stream callbacks into [Ev]s: thinking open/close, web search
 *  queries (from the tool input JSON) and sources, each source shown once. */
class ClaudeStreamState {
    private var thinkOpen = false
    private val searchBlocks = HashMap<Long, StringBuilder>()
    private val sources = HashSet<String>()

    fun onBlockStart(index: Long, type: String, toolName: String?): List<Ev> {
        if (type == "server_tool_use" && toolName == "web_search") searchBlocks[index] = StringBuilder()
        return if (type != "thinking") closeThinking() else emptyList()
    }

    fun onThinkingDelta(text: String): List<Ev> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Ev>()
        if (!thinkOpen) {
            out.add(Ev.ThinkStart)
            thinkOpen = true
        }
        out.add(Ev.Think(text))
        return out
    }

    fun onTextDelta(text: String): List<Ev> {
        val out = ArrayList(closeThinking())
        if (text.isNotEmpty()) out.add(Ev.Content(text))
        return out
    }

    fun onInputJson(index: Long, partial: String): List<Ev> {
        searchBlocks[index]?.append(partial)
        return emptyList()
    }

    fun onBlockStop(index: Long): List<Ev> {
        val out = ArrayList(closeThinking())
        val json = searchBlocks.remove(index) ?: return out
        val q = try {
            JSONObject(json.toString()).optString("query", "")
        } catch (e: Exception) {
            ""
        }
        if (q.isNotEmpty()) out.add(Ev.Activity("🔎 searching: $q"))
        return out
    }

    /** [results]: (title, url) pairs. */
    fun onSearchResults(results: List<Pair<String, String>>): List<Ev> {
        val out = ArrayList(closeThinking())
        for ((title, url) in results) {
            if (url.isEmpty() || !sources.add(url)) continue
            out.add(Ev.Activity("🔗 ${title.ifEmpty { url }} — $url"))
        }
        return out
    }

    fun finish(): List<Ev> = closeThinking()

    private fun closeThinking(): List<Ev> {
        if (!thinkOpen) return emptyList()
        thinkOpen = false
        return listOf(Ev.ThinkEnd)
    }
}
