package com.pocketmoe.app.core.tts

/**
 * Converts a chat Markdown reply into concise prose for ZipVoice.
 * The original message stays untouched on screen; only the spoken copy changes.
 */
object SpeechText {
    private const val CODE_TOKEN = "\uE000"
    private const val TRUNCATION_NOTICE = "其余内容请查看屏幕。"

    private val fencedCode = Regex(
        """(?ms)^\s{0,3}(`{3,}|~{3,})[^\n]*\n.*?^\s{0,3}\1\s*$|""" +
            """^\s{0,3}(`{3,}|~{3,})[^\n]*\n.*$""",
    )
    private val markdownLink = Regex("""!?\[([^\]]*)]\([^)]*\)""")
    private val referenceLink = Regex("""!?\[([^\]]+)]\[[^\]]*]""")
    private val linkDefinition = Regex("""(?m)^\s*\[[^\]]+]:\s*\S+\s*$""")
    private val inlineCode = Regex("""`+([^`\n]+)`+""")
    private val boldOrStrike = Regex("""(\*\*|__|~~)(.+?)\1""")
    private val italicStar = Regex("""(?<![*\w])\*([^*\n]+)\*(?![*\w])""")
    private val italicUnderscore = Regex("""(?<![A-Za-z0-9_])_([^_\n]+)_(?![A-Za-z0-9_])""")
    private val heading = Regex("""(?m)^\s{0,3}#{1,6}\s+""")
    private val blockquote = Regex("""(?m)^\s{0,3}>+\s?""")
    private val unorderedList = Regex("""(?m)^\s{0,3}[-+*]\s+""")
    private val orderedList = Regex("""(?m)^\s{0,3}(\d+)[.)]\s+""")
    private val horizontalRule = Regex("""(?m)^\s{0,3}(?:[-*_]\s*){3,}$""")
    private val tableDivider = Regex(
        """(?m)^\s*\|?\s*:?-{3,}:?\s*(?:\|\s*:?-{3,}:?\s*)+\|?\s*$""",
    )
    private val htmlTag = Regex("""</?[A-Za-z][^>]*>""")

    fun prepare(raw: String, maxChars: Int = 700): String {
        require(maxChars > 0) { "maxChars 必须大于 0" }
        if (raw.isBlank()) return ""

        var text = raw.replace("\r\n", "\n").replace('\r', '\n').replace('\u00A0', ' ')
        text = fencedCode.replace(text, CODE_TOKEN)
        val withoutCode = text.replace(CODE_TOKEN, "")
        if (withoutCode.none { it.isLetterOrDigit() }) return ""

        text = linkDefinition.replace(text, "")
        text = markdownLink.replace(text) { match -> match.groupValues[1] }
        text = referenceLink.replace(text) { match -> match.groupValues[1] }
        text = inlineCode.replace(text) { match -> match.groupValues[1] }
        text = boldOrStrike.replace(text) { match -> match.groupValues[2] }
        text = italicStar.replace(text) { match -> match.groupValues[1] }
        text = italicUnderscore.replace(text) { match -> match.groupValues[1] }
        text = htmlTag.replace(text, "")
        text = heading.replace(text, "")
        text = blockquote.replace(text, "")
        text = unorderedList.replace(text, "")
        text = orderedList.replace(text) { match -> "${match.groupValues[1]}、" }
        text = horizontalRule.replace(text, "")
        text = tableDivider.replace(text, "")
        text = text.replace('|', '，')

        text = text.replace(CODE_TOKEN, "代码部分已省略。")
        text = text.replace(Regex("""\\([\\`*{}\[\]()#+\-.!_>])"""), "$1")
        text = text.replace(Regex("""[*`~]+"""), "")
        text = text.replace(Regex("""[ \t]*\n[ \t]*"""), "，")
        text = text.replace(Regex("""\s+"""), " ")

        text = text
            .replace(Regex("""[，,、]\s*([。！？.!?；;])"""), "$1")
            .replace(Regex("""([。！？.!?；;])[，,、]+"""), "$1")
            .replace(Regex("""\s*([，。！？；：、,.!?;:])\s*"""), "$1")
            .replace(Regex("""([，、；：])\1+"""), "$1")
            .replace(Regex("""([。！？])\1+"""), "$1")
            .trim()
            .trimStart('，', '、', '；', '：', ',', ';', ':')
            .trimEnd('，', '、', '；', '：', ',', ';', ':')

        if (text.isEmpty()) return ""
        return truncate(text, maxChars)
    }

    private fun truncate(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= TRUNCATION_NOTICE.length + 16) return text.take(maxChars).trimEnd()

        val headBudget = maxChars - TRUNCATION_NOTICE.length
        val candidate = text.substring(0, headBudget).trimEnd()
        val minimumUseful = (candidate.length * 0.5).toInt().coerceAtLeast(1)
        val sentenceEnd = candidate.indexOfLast { it in STRONG_BREAKS }
        val phraseEnd = candidate.indexOfLast { it in WEAK_BREAKS }
        val cutIndex = when {
            sentenceEnd >= minimumUseful -> sentenceEnd
            phraseEnd >= minimumUseful -> phraseEnd
            else -> candidate.length - 1
        }

        var head = candidate.substring(0, cutIndex + 1).trimEnd()
        if (head.lastOrNull() in WEAK_BREAKS) head = head.dropLast(1)
        if (head.isNotEmpty() && head.last() !in STRONG_BREAKS) head += "。"
        return head + TRUNCATION_NOTICE
    }

    private val STRONG_BREAKS = setOf('。', '！', '？', '.', '!', '?', '；', ';', '…')
    private val WEAK_BREAKS = setOf('，', ',', '、', '：', ':')
}
