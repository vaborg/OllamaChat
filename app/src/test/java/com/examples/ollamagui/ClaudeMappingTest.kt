package com.examples.ollamagui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeMappingTest {

    @Test
    fun maxTokens_defaultsWhenEmptyOrBad() {
        assertEquals(ClaudeMapping.DEFAULT_MAX_TOKENS, ClaudeMapping.maxTokens(""))
        assertEquals(ClaudeMapping.DEFAULT_MAX_TOKENS, ClaudeMapping.maxTokens("abc"))
        assertEquals(ClaudeMapping.DEFAULT_MAX_TOKENS, ClaudeMapping.maxTokens("-5"))
        assertEquals(500L, ClaudeMapping.maxTokens(" 500 "))
    }

    @Test
    fun supportsFallback_list() {
        assertTrue(ClaudeMapping.supportsFallback("claude-opus-5-5"))
        assertTrue(ClaudeMapping.supportsFallback("claude-fable-5-2"))
        assertTrue(ClaudeMapping.supportsFallback("claude-sonnet-5-5"))
        assertFalse(ClaudeMapping.supportsFallback("claude-haiku-5-5"))
        assertFalse(ClaudeMapping.supportsFallback("claude-sonnet-4-6"))
    }

    @Test
    fun adaptiveThinking_notOnOldModels() {
        assertTrue(ClaudeMapping.adaptiveThinking("claude-opus-5-5"))
        assertTrue(ClaudeMapping.adaptiveThinking("claude-sonnet-4-6"))
        assertFalse(ClaudeMapping.adaptiveThinking("claude-haiku-4-5"))
        assertFalse(ClaudeMapping.adaptiveThinking("claude-3-7-sonnet-latest"))
    }

    @Test
    fun turns_skipEmptyAssistantAndSystem_mergeSameRole() {
        val img = ImageData("image/png", "AAA")
        val h = listOf(
            ChatMessage("assistant", content = "lead"),
            ChatMessage("system", content = "# S"),
            ChatMessage("user", content = "a", images = listOf(img)),
            ChatMessage("user", content = "b"),
            ChatMessage("assistant", content = ""),
            ChatMessage("assistant", content = "c")
        )
        val t = ClaudeMapping.turns(h, "d", emptyList(), includeHistory = true)
        assertEquals(listOf("user", "assistant", "user"), t.map { it.role })
        assertEquals("a\n\nb", t[0].text)
        assertEquals(listOf(img), t[0].images)
        assertEquals("c", t[1].text)
        assertEquals("d", t[2].text)
        assertEquals("# S", ClaudeMapping.systemText(h))

        val off = ClaudeMapping.turns(h, "d", listOf(img), includeHistory = false)
        assertEquals(1, off.size)
        assertEquals(listOf(img), off[0].images)
    }

    @Test
    fun refusalText_namesCategory() {
        assertTrue(ClaudeMapping.refusalText("cyber").contains("cyber"))
        assertTrue(ClaudeMapping.refusalText(null).startsWith("Claude declined"))
    }

    @Test
    fun streamState_searchActivityAndThinkingOrder() {
        val st = ClaudeStreamState()
        val ev = ArrayList<Ev>()
        ev += st.onBlockStart(0, "thinking", null)
        ev += st.onThinkingDelta("")
        ev += st.onThinkingDelta("hm")
        ev += st.onBlockStop(0)
        ev += st.onBlockStart(1, "server_tool_use", "web_search")
        ev += st.onInputJson(1, "{\"query\":")
        ev += st.onInputJson(1, "\"kotlin\"}")
        ev += st.onBlockStop(1)
        ev += st.onSearchResults(listOf("A" to "https://a.b", "A" to "https://a.b"))
        ev += st.onBlockStart(3, "text", null)
        ev += st.onTextDelta("Hi")
        ev += st.finish()
        assertEquals(
            listOf(
                Ev.ThinkStart, Ev.Think("hm"), Ev.ThinkEnd,
                Ev.Activity("🔎 searching: kotlin"),
                Ev.Activity("🔗 A — https://a.b"),
                Ev.Content("Hi")
            ),
            ev
        )
    }
}
