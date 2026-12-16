package com.examples.ollamagui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiMappingTest {

    @Test
    fun requestBody_rolesSystemImagesConfigAndWeb() {
        val h = listOf(
            ChatMessage("system", content = "# S"),
            ChatMessage("user", content = "hi", images = listOf(ImageData("image/png", "AAA"))),
            ChatMessage("assistant", content = ""),
            ChatMessage("assistant", content = "hello")
        )
        val p = GenParams(
            provider = "gemini", model = "g", temperature = "0.5",
            numPredict = "100", think = true, web = true
        )
        val o = JSONObject(GeminiMapping.requestBody(p, h, "next", emptyList()))
        val c = o.getJSONArray("contents")
        assertEquals(
            listOf("user", "model", "user"),
            (0 until c.length()).map { c.getJSONObject(it).getString("role") }
        )
        val img = c.getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData")
        assertEquals("AAA", img.getString("data"))
        assertEquals("image/png", img.getString("mimeType"))
        assertEquals(
            "# S",
            o.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        )
        val gc = o.getJSONObject("generationConfig")
        assertEquals(0.5, gc.getDouble("temperature"), 0.0)
        assertEquals(100, gc.getInt("maxOutputTokens"))
        assertTrue(gc.getJSONObject("thinkingConfig").getBoolean("includeThoughts"))
        assertTrue(o.getJSONArray("tools").getJSONObject(0).has("google_search"))
    }

    @Test
    fun requestBody_historyOffKeepsSummaryOnly() {
        val h = listOf(ChatMessage("system", content = "# S"), ChatMessage("user", content = "old"))
        val o = JSONObject(
            GeminiMapping.requestBody(GenParams(history = false), h, "new", emptyList())
        )
        assertEquals(1, o.getJSONArray("contents").length())
        assertTrue(o.has("systemInstruction"))
        assertFalse(o.has("tools"))
    }

    @Test
    fun parseChunk_thoughtTextQueriesSourcesOnce() {
        val st = GeminiState()
        val chunk = """{"candidates":[{"content":{"parts":[{"text":"hm","thought":true},{"text":"Hi"}]},
          "groundingMetadata":{"webSearchQueries":["q1"],
          "groundingChunks":[{"web":{"uri":"https://a.b","title":"A"}}]}}]}"""
        val ev1 = GeminiMapping.parseChunk(chunk, st)
        val ev2 = GeminiMapping.parseChunk(chunk, st)
        assertTrue(ev1.contains(Ev.Think("hm")))
        assertTrue(ev1.contains(Ev.Content("Hi")))
        assertTrue(ev1.indexOf(Ev.ThinkStart) < ev1.indexOf(Ev.Think("hm")))
        assertTrue(ev1.indexOf(Ev.ThinkEnd) < ev1.indexOf(Ev.Content("Hi")))
        assertTrue(ev1.contains(Ev.Activity("🔎 searching: q1")))
        assertTrue(ev1.contains(Ev.Activity("🔗 A — https://a.b")))
        assertFalse(ev2.any { it is Ev.Activity })
    }

    @Test
    fun parseChunk_blockedPromptAndErrorAreErrors() {
        assertTrue(
            GeminiMapping.parseChunk("""{"promptFeedback":{"blockReason":"SAFETY"}}""", GeminiState())
                .single() is Ev.Err
        )
        assertTrue(
            GeminiMapping.parseChunk("""{"error":{"code":429,"message":"quota"}}""", GeminiState())
                .single() == Ev.Err("quota")
        )
    }

    @Test
    fun parseChunk_maxTokensFlaggedOtherReasonsAreErrors() {
        val st = GeminiState()
        val ev = GeminiMapping.parseChunk(
            """{"candidates":[{"content":{"parts":[{"text":"x"}]},"finishReason":"MAX_TOKENS"}]}""", st
        )
        assertEquals(listOf<Ev>(Ev.Content("x")), ev)
        assertTrue(st.maxTokens)
        assertTrue(
            GeminiMapping.parseChunk("""{"candidates":[{"finishReason":"OTHER"}]}""", GeminiState())
                .single() is Ev.Err
        )
        assertTrue(
            GeminiMapping.parseChunk("""{"candidates":[{"finishReason":"STOP"}]}""", GeminiState()).isEmpty()
        )
    }

    @Test
    fun requestBody_nanTemperatureIgnored() {
        val o = JSONObject(
            GeminiMapping.requestBody(GenParams(temperature = "NaN", topP = "Infinity"), emptyList(), "x", emptyList())
        )
        assertFalse(o.has("generationConfig"))
    }

    @Test
    fun completeBody_ignoresNumPredict() {
        val o = JSONObject(GeminiMapping.completeBody(GenParams(numPredict = "50"), "rules", "chat"))
        assertFalse(o.optJSONObject("generationConfig")?.has("maxOutputTokens") ?: false)
    }

    @Test
    fun parseModels_onlyGenerateContentStripped() {
        val (names, next) = GeminiMapping.parseModels(
            """{"models":[{"name":"models/gemini-3.8-flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/embed","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"t"}"""
        )
        assertEquals(listOf("gemini-3.8-flash"), names)
        assertEquals("t", next)
    }

    @Test
    fun replyText_skipsThoughts() {
        val json = """{"candidates":[{"content":{"parts":[{"text":"x","thought":true},{"text":"TITLE: A B C"}]}}]}"""
        assertEquals("TITLE: A B C", GeminiMapping.replyText(json))
    }

    @Test
    fun errorText_usesErrorMessage() {
        assertEquals(
            "HTTP 400: API key not valid",
            GeminiMapping.errorText(400, """{"error":{"message":"API key not valid"}}""")
        )
    }
}
