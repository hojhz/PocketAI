package com.pocketmoe.app.core.text

/** One rendered piece of a message: either prose or a fenced code block. */
data class TextSegment(
    val isCode: Boolean,
    val language: String = "",
    val text: String = "",
)

/**
 * Splits Markdown fenced code blocks (``` / ```lang ... ```) out of prose so
 * the chat UI can render a per-block copy button. Pure logic, JVM-testable.
 */
object CodeFences {
    fun split(raw: String): List<TextSegment> {
        if (raw.isEmpty()) return emptyList()
        val segments = mutableListOf<TextSegment>()
        val prose = StringBuilder()
        val code = StringBuilder()
        var inCode = false
        var language = ""

        fun flushProse() {
            if (prose.isNotEmpty()) {
                val text = prose.toString().trimEnd('\n')
                if (text.isNotBlank()) {
                    segments.add(TextSegment(isCode = false, text = text))
                }
                prose.setLength(0)
            }
        }

        fun flushCode() {
            segments.add(
                TextSegment(
                    isCode = true,
                    language = language,
                    text = code.toString().trimEnd('\n'),
                ),
            )
            code.setLength(0)
            language = ""
        }

        val lines = raw.split('\n')
        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trim()
            val isFence = trimmed.startsWith("```") && trimmed.drop(3).trim().let { rest ->
                rest.isEmpty() || rest.none { it == '`' || it == ' ' || it == '\t' }
            }
            if (!inCode && isFence) {
                flushProse()
                inCode = true
                language = trimmed.drop(3).trim()
                continue
            }
            if (inCode && trimmed.startsWith("```") && trimmed.drop(3).isBlank()) {
                flushCode()
                inCode = false
                continue
            }
            if (inCode) {
                code.append(line)
                if (index != lines.lastIndex) code.append('\n')
            } else {
                prose.append(line)
                if (index != lines.lastIndex) prose.append('\n')
            }
        }
        if (inCode) flushCode()
        flushProse()
        return segments
    }
}
