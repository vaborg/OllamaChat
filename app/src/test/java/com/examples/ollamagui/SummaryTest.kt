package com.examples.ollamagui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class SummaryTest {

    @Test
    fun parse_titleLineAndBody() {
        val p = Summary.parse("TITLE: Web Search Fixes\n\n## Results\n- done")
        assertEquals("Web Search Fixes", p.title)
        assertEquals("## Results\n- done", p.body)
    }

    @Test
    fun parse_boldOrHeadingTitle() {
        assertEquals("Fix Login Bug", Summary.parse("**TITLE:** Fix Login Bug\nbody").title)
        assertEquals("Fix Login Bug", Summary.parse("# Title: Fix Login Bug\nbody").title)
    }

    @Test
    fun parse_titleLineDeepInBodyIsNotTheTitle() {
        val reply = "## Key results\n- a\n- b\n- Title: page header shows name"
        val p = Summary.parse(reply)
        assertEquals(Summary.FALLBACK_TITLE, p.title)
        assertEquals(reply, p.body)
    }

    @Test
    fun parse_plainHeadingBoldLabelAndRussianLabel() {
        val h = Summary.parse("# Fix Login Bug\n\n## Key results\n- x")
        assertEquals("Fix Login Bug", h.title)
        assertEquals("## Key results\n- x", h.body)
        assertEquals("Fix Login Bug", Summary.parse("**Title**: Fix Login Bug\nbody").title)
        assertEquals("Поиск в сети", Summary.parse("Заголовок: Поиск в сети\nтекст").title)
    }

    @Test
    fun parse_noTitleLine_usesFallbackAndWholeText() {
        val p = Summary.parse("just text")
        assertEquals(Summary.FALLBACK_TITLE, p.title)
        assertEquals("just text", p.body)
    }

    @Test
    fun cleanTitle_keepsThreeWordsStripsPunctuation() {
        assertEquals("Android app fixes", Summary.cleanTitle("\"Android app fixes, and more!\""))
        assertEquals(Summary.FALLBACK_TITLE, Summary.cleanTitle("  !!! "))
    }

    @Test
    fun slug_latinAndCyrillic() {
        assertEquals("web-search-fixes", Summary.slug("Web Search Fixes"))
        assertEquals("поиск-в-сети", Summary.slug("Поиск в сети"))
        assertEquals("summary", Summary.slug("!!!"))
    }

    @Test
    fun fileName_format() {
        assertEquals(
            "2026-12-16_153005_web-search-fixes.md",
            Summary.fileName("Web Search Fixes", LocalDateTime.of(2026, 12, 16, 15, 30, 5))
        )
    }

    @Test
    fun newest_picksGreatestMdName() {
        assertEquals(
            "2026-12-16_090000_b.md",
            Summary.newest(listOf("2026-12-01_120000_a.md", "README.txt", "2026-12-16_090000_b.md"))
        )
        assertEquals(
            "2026-12-16_090000_b.md",
            Summary.newest(listOf("README.md", "notes.md", "2026-12-16_090000_b.md"))
        )
        assertNull(Summary.newest(listOf("notes.txt", "README.md")))
        assertNull(Summary.newest(emptyList()))
    }

    @Test
    fun transcript_skipsThinkingErrorsKeepsSummaryAndImageNote() {
        val t = Summary.transcript(
            listOf(
                ChatMessage("system", content = "# Old\nfacts"),
                ChatMessage("user", content = "look", images = listOf(ImageData("image/png", "AAA"))),
                ChatMessage("assistant", content = "a cat", thinking = "hmm", error = "[Error] x")
            )
        )
        assertTrue(t.contains("facts"))
        assertTrue(t.contains("look"))
        assertTrue(t.contains("[1 image(s)]"))
        assertTrue(t.contains("a cat"))
        assertFalse(t.contains("hmm"))
        assertFalse(t.contains("[Error]"))
        assertFalse(t.contains("AAA"))
    }

    @Test
    fun fileContent_hasHeadingMetaAndBody() {
        val c = Summary.fileContent(
            "Web Search Fixes", "gpt-oss:120b",
            LocalDateTime.of(2026, 12, 16, 15, 30, 5), "body"
        )
        assertTrue(c.startsWith("# Web Search Fixes\n"))
        assertTrue(c.contains("gpt-oss:120b"))
        assertTrue(c.endsWith("body\n"))
    }

    @Test
    fun titleOf_firstHeading() {
        assertEquals("Web Search Fixes", Summary.titleOf("# Web Search Fixes\n\n_meta_"))
        assertEquals("Summary", Summary.titleOf("no heading"))
    }
}
