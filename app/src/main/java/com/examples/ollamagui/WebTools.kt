package com.examples.ollamagui

import org.json.JSONArray
import org.json.JSONObject

/** One tool call requested by the model. */
data class ToolCall(val name: String, val args: JSONObject)

/** Pure helpers for the web-search tools (no Android or network code, so they
 *  can be unit-tested on the JVM). The network side lives in OllamaClient. */
object WebTools {

    const val MAX_ROUNDS = 5
    const val MAX_CHARS = 8000
    const val MAX_RESULTS = 5

    const val SEARCH_URL = "https://ollama.com/api/web_search"
    const val FETCH_URL = "https://ollama.com/api/web_fetch"

    /** Tool definitions sent in the /api/chat "tools" field. */
    fun toolsJson(): JSONArray = JSONArray()
        .put(
            tool(
                "web_search",
                "Search the internet for current or unknown information. " +
                        "Returns titles, URLs and text snippets.",
                "query", "The search query"
            )
        )
        .put(
            tool(
                "web_fetch",
                "Fetch a web page by URL and return its text content.",
                "url", "The full URL of the page to read"
            )
        )

    private fun tool(name: String, description: String, param: String, paramDesc: String) =
        JSONObject()
            .put("type", "function")
            .put(
                "function", JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put(
                        "parameters", JSONObject()
                            .put("type", "object")
                            .put(
                                "properties", JSONObject().put(
                                    param,
                                    JSONObject().put("type", "string").put("description", paramDesc)
                                )
                            )
                            .put("required", JSONArray().put(param))
                    )
            )

    /** Read message.tool_calls[].function.{name, arguments}. `arguments` may be
     *  a JSON object or a JSON-encoded string, depending on the server. */
    fun parseToolCalls(message: JSONObject?): List<ToolCall> {
        val arr = message?.optJSONArray("tool_calls") ?: return emptyList()
        val out = ArrayList<ToolCall>(arr.length())
        for (i in 0 until arr.length()) {
            val fn = arr.optJSONObject(i)?.optJSONObject("function") ?: continue
            val name = fn.optString("name", "")
            if (name.isEmpty()) continue
            val args = fn.optJSONObject("arguments")
                ?: fn.optString("arguments", "").let { s ->
                    try {
                        JSONObject(s)
                    } catch (e: Exception) {
                        JSONObject()
                    }
                }
            out.add(ToolCall(name, args))
        }
        return out
    }

    /** {"results":[{title,url,content}]} -> readable text for the model. */
    fun formatSearch(body: String): String {
        val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
        if (results.length() == 0) return "No results."
        val parts = ArrayList<String>()
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            parts.add(
                r.optString("title", "") + "\n" +
                        r.optString("url", "") + "\n" +
                        r.optString("content", "")
            )
        }
        return truncate(parts.joinToString("\n\n"))
    }

    /** {"title","content",...} -> "title\n\ncontent". */
    fun formatFetch(body: String): String {
        val o = JSONObject(body)
        return truncate(o.optString("title", "") + "\n\n" + o.optString("content", ""))
    }

    fun truncate(s: String): String = if (s.length <= MAX_CHARS) s else s.substring(0, MAX_CHARS)

    fun activityLine(call: ToolCall): String = when (call.name) {
        "web_search" -> "🔎 searching: " + call.args.optString("query", "")
        "web_fetch" -> "🌐 reading: " + call.args.optString("url", "")
        else -> "🔧 " + call.name
    }

    /** Copy of the raw tool_calls array with string `arguments` replaced by the
     *  parsed object (native Ollama expects an object when they are sent back).
     *  Other fields (e.g. ids) are kept as they were. */
    fun normalizeToolCalls(raw: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val item = raw.opt(i)
            val fn = (item as? JSONObject)?.optJSONObject("function")
            if (fn != null && fn.optJSONObject("arguments") == null) {
                val parsed = try {
                    JSONObject(fn.optString("arguments", ""))
                } catch (e: Exception) {
                    JSONObject()
                }
                fn.put("arguments", parsed)
            }
            out.put(item)
        }
        return out
    }

    // No backtick in URLs (markdown code spans); "*" and "_" at the end are
    // markdown emphasis, not part of the address.
    private val URL_RE = Regex("""https?://[^\s<>"`\[\]{}]+""")
    private const val TRAILING = ")].,;:!?'\"*_"

    /** Character ranges of http(s) URLs in [text]. Trailing punctuation is not
     *  part of the URL; a closing ")" is kept only if it balances a "(" inside
     *  the URL (e.g. Wikipedia links). */
    fun findUrls(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        for (m in URL_RE.findAll(text)) {
            var end = m.range.last   // inclusive
            while (end > m.range.first && text[end] in TRAILING) {
                if (text[end] == ')') {
                    val s = text.substring(m.range.first, end + 1)
                    if (s.count { it == '(' } >= s.count { it == ')' }) break
                }
                end--
            }
            out.add(m.range.first..end)
        }
        return out
    }
}
