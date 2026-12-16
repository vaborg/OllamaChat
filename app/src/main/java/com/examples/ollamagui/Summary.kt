package com.examples.ollamagui

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure helpers for GitHub summaries (no Android or network code, so they can
 *  be unit-tested on the JVM). See docs/superpowers/specs/2026-12-16-github-summary-design.md. */
object Summary {

    const val DIR = "summaries"
    const val FALLBACK_TITLE = "Chat summary update"

    data class Parsed(val title: String, val body: String)

    private val FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss")
    private val META_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** The chat window as plain text for the summarizing model: earlier
     *  summary, user and assistant text. Thinking, web activity, errors and
     *  image data are left out (images become a note). */
    fun transcript(messages: List<ChatMessage>): String {
        val blocks = ArrayList<String>()
        for (m in messages) {
            val sb = StringBuilder(m.content.trim())
            if (m.images.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append("[${m.images.size} image(s)]")
            }
            if (sb.isEmpty()) continue
            val label = when (m.role) {
                "system" -> "Earlier summary:"
                "user" -> "User:"
                else -> "Assistant:"
            }
            blocks.add("$label\n$sb")
        }
        return blocks.joinToString("\n\n")
    }

    /** System message for the summarizing call. Kept apart from the
     *  transcript so an over-long chat cannot push the format rules out of
     *  the context window. */
    val INSTRUCTIONS: String = """
        |Summarize the conversation the user sends for a project log, so the work can continue later.
        |Write in the same language as the conversation.
        |
        |Answer in exactly this format:
        |Line 1: TITLE: <exactly three words describing the main result>
        |Then a Markdown summary with these sections (skip a section if it has nothing):
        |## Key results
        |## Decisions
        |## Important facts
        |## Open questions
        |## Next steps
        |
        |Keep concrete details (names, numbers, commands, links). Do not invent anything.
        |If the conversation contains an earlier summary, merge what is still true into the new one.
    """.trimMargin()

    /** User message: the transcript, then a reminder of the format (it sits
     *  last, so it survives even if the start of a long chat is truncated). */
    fun prompt(transcript: String): String =
        "Conversation:\n\n" + transcript +
                "\n\n---\nNow write the summary. Line 1 must be: TITLE: <exactly three words>"

    // "title:", "**Title**:", "Заголовок:" … after leading "#"/"*" are stripped
    private val TITLE_LABEL = Regex("""^(title|заголовок|название)\s*\**\s*:""", RegexOption.IGNORE_CASE)
    private const val TITLE_SEARCH_LINES = 3

    /** Split the model's reply into title and Markdown body. The title is a
     *  "TITLE: …" style line among the first few non-blank lines, else a
     *  leading "# Heading"; otherwise the whole reply is the body and the
     *  title is FALLBACK_TITLE. Lines further down are never taken as the
     *  title, so the body is not cut short. */
    fun parse(reply: String): Parsed {
        val lines = reply.trim().lines()
        val head = lines.withIndex().filter { it.value.isNotBlank() }.take(TITLE_SEARCH_LINES)
        fun rest(i: Int) = lines.drop(i + 1).joinToString("\n").trim()
        for ((i, line) in head) {
            val stripped = line.trim().trimStart('#', '*', ' ')
            val m = TITLE_LABEL.find(stripped) ?: continue
            return Parsed(cleanTitle(stripped.substring(m.range.last + 1)), rest(i))
        }
        val first = head.firstOrNull()
        if (first != null && first.value.trim().startsWith("# ")) {
            return Parsed(cleanTitle(first.value.trim().removePrefix("# ")), rest(first.index))
        }
        return Parsed(FALLBACK_TITLE, reply.trim())
    }

    /** At most three words of letters/digits; FALLBACK_TITLE if none. */
    fun cleanTitle(raw: String): String {
        val words = raw.replace(Regex("""[^\p{L}\p{N}\s-]"""), " ")
            .split(Regex("""\s+"""))
            .filter { w -> w.any { it.isLetterOrDigit() } }
            .take(3)
        return words.joinToString(" ").ifEmpty { FALLBACK_TITLE }
    }

    /** Lower-case, any script kept; other characters become "-". */
    fun slug(title: String): String =
        title.lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}]+"""), "-")
            .trim('-')
            .ifEmpty { "summary" }

    fun fileName(title: String, now: LocalDateTime): String =
        "${FILE_TIME.format(now)}_${slug(title)}.md"

    fun fileContent(title: String, model: String, now: LocalDateTime, body: String): String =
        "# $title\n\n_${META_TIME.format(now)} · model ${model}_\n\n${body.trim()}\n"

    private val SUMMARY_NAME = Regex("""^\d{4}-\d{2}-\d{2}_\d{6}_.*\.md$""")

    /** Newest summary = greatest timestamped name; other files (README.md,
     *  notes) are ignored, or they would sort after the dates. */
    fun newest(names: List<String>): String? =
        names.filter { SUMMARY_NAME.matches(it) }.maxOrNull()

    fun titleOf(markdown: String): String =
        markdown.lines().firstOrNull { it.startsWith("# ") }?.removePrefix("# ")?.trim()
            ?.ifEmpty { null } ?: "Summary"
}
