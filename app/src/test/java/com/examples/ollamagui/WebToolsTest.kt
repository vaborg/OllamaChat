package com.examples.ollamagui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebToolsTest {

    @Test
    fun toolsJson_hasBothTools() {
        val tools = WebTools.toolsJson()
        assertEquals(2, tools.length())
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals(listOf("web_search", "web_fetch"), names)
        val searchReq = tools.getJSONObject(0).getJSONObject("function")
            .getJSONObject("parameters").getJSONArray("required")
        val fetchReq = tools.getJSONObject(1).getJSONObject("function")
            .getJSONObject("parameters").getJSONArray("required")
        assertEquals("query", searchReq.getString(0))
        assertEquals("url", fetchReq.getString(0))
    }

    @Test
    fun parseToolCalls_objectArgs() {
        val msg = JSONObject(
            """{"tool_calls":[{"function":{"name":"web_search","arguments":{"query":"kotlin"}}}]}"""
        )
        val calls = WebTools.parseToolCalls(msg)
        assertEquals(1, calls.size)
        assertEquals("web_search", calls[0].name)
        assertEquals("kotlin", calls[0].args.getString("query"))
    }

    @Test
    fun parseToolCalls_stringArgs() {
        val msg = JSONObject(
            """{"tool_calls":[{"function":{"name":"web_search","arguments":"{\"query\":\"kotlin\"}"}}]}"""
        )
        val calls = WebTools.parseToolCalls(msg)
        assertEquals(1, calls.size)
        assertEquals("kotlin", calls[0].args.getString("query"))
    }

    @Test
    fun parseToolCalls_none() {
        assertTrue(WebTools.parseToolCalls(JSONObject("""{"content":"hi"}""")).isEmpty())
        assertTrue(WebTools.parseToolCalls(null).isEmpty())
    }

    @Test
    fun formatSearch_joinsResults() {
        val body = JSONObject().put(
            "results", JSONArray()
                .put(JSONObject().put("title", "First").put("url", "https://a.b").put("content", "one"))
                .put(JSONObject().put("title", "Second").put("url", "https://c.d").put("content", "two"))
        ).toString()
        val out = WebTools.formatSearch(body)
        assertTrue(out.contains("First"))
        assertTrue(out.contains("https://a.b"))
        assertTrue(out.contains("Second"))
        assertTrue(out.contains("https://c.d"))
    }

    @Test
    fun formatFetch_titleAndContent() {
        val body = JSONObject().put("title", "Page").put("content", "body text").toString()
        val out = WebTools.formatFetch(body)
        assertTrue(out.startsWith("Page"))
        assertTrue(out.contains("body text"))
    }

    @Test
    fun truncate_capsLength() {
        assertEquals(8000, WebTools.truncate("x".repeat(9000)).length)
        assertEquals("short", WebTools.truncate("short"))
    }

    @Test
    fun activityLine_searchAndFetch() {
        assertEquals(
            "🔎 searching: kotlin",
            WebTools.activityLine(ToolCall("web_search", JSONObject().put("query", "kotlin")))
        )
        assertEquals(
            "🌐 reading: https://a.b",
            WebTools.activityLine(ToolCall("web_fetch", JSONObject().put("url", "https://a.b")))
        )
    }

    @Test
    fun findUrls_stripsTrailingPunct() {
        val text = "see https://a.b/c). and [x](https://d.e)"
        val urls = WebTools.findUrls(text).map { text.substring(it) }
        assertEquals(listOf("https://a.b/c", "https://d.e"), urls)
    }

    @Test
    fun findUrls_stripsMarkdownEmphasisAndCode() {
        val text = "bold **https://x.com** and code `https://y.org/p` end"
        val urls = WebTools.findUrls(text).map { text.substring(it) }
        assertEquals(listOf("https://x.com", "https://y.org/p"), urls)
    }

    @Test
    fun normalizeToolCalls_stringArgsBecomeObject() {
        val raw = JSONArray(
            """[{"function":{"name":"web_search","arguments":"{\"query\":\"kotlin\"}"}}]"""
        )
        val out = WebTools.normalizeToolCalls(raw)
        val args = out.getJSONObject(0).getJSONObject("function").getJSONObject("arguments")
        assertEquals("kotlin", args.getString("query"))
        assertEquals("web_search", out.getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test
    fun findUrls_keepsQueryAndPath() {
        val text = "go to https://ex.com/a/b?q=1&x=y, then stop."
        val urls = WebTools.findUrls(text).map { text.substring(it) }
        assertEquals(listOf("https://ex.com/a/b?q=1&x=y"), urls)
    }
}
