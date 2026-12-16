package com.examples.ollamagui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OllamaClientTest {

    private val params = GenParams(model = "m")

    private fun messagesOf(body: String) = JSONObject(body).getJSONArray("messages")

    @Test
    fun history_resendsImagesOfEarlierTurns() {
        val history = listOf(
            ChatMessage("user", content = "what is this?", images = listOf(ImageData("image/png", "AAA"))),
            ChatMessage("assistant", content = "a cat")
        )
        val msgs = messagesOf(OllamaClient().buildBody(params, history, "and now?", emptyList()))

        assertEquals(3, msgs.length())
        val first = msgs.getJSONObject(0)
        assertEquals("what is this?", first.getString("content"))
        assertEquals("AAA", first.getJSONArray("images").getString(0))
        assertFalse(msgs.getJSONObject(1).has("images"))
    }

    @Test
    fun history_neverSendsErrorText() {
        val history = listOf(
            ChatMessage("user", content = "q1"),
            ChatMessage("assistant", content = "partial", error = "[Error] HTTP 500: boom"),
            ChatMessage("user", content = "q2"),
            ChatMessage("assistant", content = "", error = "[Error] HTTP 401: unauthorized")
        )
        val body = OllamaClient().buildBody(params, history, "q3", emptyList())
        val msgs = messagesOf(body)

        assertFalse(body.contains("[Error]"))
        // the empty failed reply is dropped: q1, partial, q2, q3
        assertEquals(4, msgs.length())
        assertEquals("partial", msgs.getJSONObject(1).getString("content"))
        assertEquals("q3", msgs.getJSONObject(3).getString("content"))
    }

    @Test
    fun systemSummary_sentFirstEvenWithHistoryOff() {
        val h = listOf(
            ChatMessage("system", content = "# S\nfacts"),
            ChatMessage("user", content = "old")
        )
        val msgs = messagesOf(
            OllamaClient().buildBody(params.copy(history = false), h, "new", emptyList())
        )
        assertEquals(2, msgs.length())
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertEquals("new", msgs.getJSONObject(1).getString("content"))
    }

    @Test
    fun systemSummary_generateEndpointUsesSystemField() {
        val h = listOf(ChatMessage("system", content = "# S\nfacts"))
        val o = JSONObject(
            OllamaClient().buildBody(params.copy(endpoint = "/api/generate"), h, "q", emptyList())
        )
        assertEquals("# S\nfacts", o.getString("system"))
    }

    @Test
    fun completeBody_systemThenUserAndUserOptions() {
        val p = params.copy(numCtx = "32768", keepAlive = "5m", think = true)
        val o = JSONObject(OllamaClient().completeBody(p, "rules", "transcript"))
        val msgs = o.getJSONArray("messages")
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertEquals("rules", msgs.getJSONObject(0).getString("content"))
        assertEquals("transcript", msgs.getJSONObject(1).getString("content"))
        assertEquals(32768, o.getJSONObject("options").getInt("num_ctx"))
        assertEquals("5m", o.getString("keep_alive"))
        assertFalse(o.getBoolean("stream"))
        assertFalse(o.getBoolean("think"))
        assertFalse(o.has("tools"))
    }

    @Test
    fun historyOff_sendsOnlyCurrentTurn() {
        val history = listOf(ChatMessage("user", content = "old", images = listOf(ImageData("image/png", "AAA"))))
        val body = OllamaClient().buildBody(params.copy(history = false), history, "new", emptyList())
        val msgs = messagesOf(body)
        assertEquals(1, msgs.length())
        assertFalse(body.contains("AAA"))
    }
}
