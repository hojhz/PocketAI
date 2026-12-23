package com.pocketmoe.app.core.text

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan

/** Deliberately tiny Markdown subset for v0.1 chat: **bold**, `code`, headings. */
object MarkdownLite {
    fun stripMarkdown(input: String): String =
        input.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("(?m)^#{1,6} "), "")

    fun render(raw: String): CharSequence {
        val out = SpannableStringBuilder()
        var lineStart = 0
        while (lineStart <= raw.length) {
            val newline = raw.indexOf('\n', lineStart)
            val lineEnd = if (newline < 0) raw.length else newline
            val line = raw.substring(lineStart, lineEnd)
            val heading = line.startsWith("## ") || line.startsWith("### ")
            val text = if (heading) line.substringAfter(" ") else line
            val start = out.length
            appendInline(out, text)
            if (heading) out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (newline < 0) break
            out.append('\n')
            lineStart = newline + 1
        }
        return out
    }

    private fun appendInline(out: SpannableStringBuilder, text: String) {
        var i = 0
        while (i < text.length) {
            if (text.startsWith("**", i)) {
                val boldEnd = text.indexOf("**", i + 2)
                if (boldEnd > i) {
                    val spanStart = out.length
                    out.append(text, i, boldEnd + 2)
                    out.setSpan(
                        StyleSpan(Typeface.BOLD),
                        spanStart,
                        out.length,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    i = boldEnd + 2
                    continue
                }
            }
            out.append(text[i])
            i += 1
        }
    }
}
