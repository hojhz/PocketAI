package com.pocketmoe.app.core.rag

/**
 * 文档切块结果。
 *
 * @property index 块序号，从 0 开始递增。
 * @property text 块文本，已去掉首尾空白，非空。
 * @property startChar 该块主体内容（不含与前一块重叠的前缀）在原文中的起始字符偏移。
 */
data class TextChunk(
    val index: Int,
    val text: String,
    val startChar: Int,
)

/**
 * 纯 Kotlin 文档切块器：优先按空行分段，小段合并为接近 maxChars 的块，
 * 块间保留约 overlap 字符的重叠；超长段落按句号/问号/感叹号/分号/逗号/空格切分，
 * 仍超长时硬切。不依赖 Android API，可直接用于 JVM 单测。
 *
 * 不变量（[chunk] 返回值）：
 * - 每个块的 `text.length <= maxChars + overlap + 1`（重叠前缀 + 分隔换行），
 *   无重叠且非续块时不超过 `maxChars`；
 * - `index` 从 0 连续递增；`startChar` 严格递增且落在 `0..text.length-1`；
 * - 所有块 `text` 非空且已 trim；空/纯空白输入返回空列表。
 */
object DocumentChunker {
    /** 句级切分标点（切在标点之后）。 */
    private val SENTENCE_END = charArrayOf('。', '！', '？', '!', '?', '；', ';', '.', '…')

    /** 次级切分符：逗号、顿号、冒号与空白。 */
    private val CLAUSE_END = charArrayOf('，', ',', '、', '：', ':', ' ', '\t', '\n')

    /**
     * 把文本切成带重叠的块。
     *
     * @param maxChars 目标块大小，必须 >= 200。
     * @param overlap 相邻块的重叠字符数，必须在 `0..maxChars / 2`。
     * @throws IllegalArgumentException 参数不合法。
     */
    fun chunk(text: String, maxChars: Int = 700, overlap: Int = 80): List<TextChunk> {
        require(maxChars >= 200) { "maxChars 必须 >= 200" }
        require(overlap in 0..(maxChars / 2)) { "overlap 必须在 0..${maxChars / 2} 范围内" }
        if (text.isBlank()) return emptyList()

        val units = splitUnits(text, maxChars)
        val result = ArrayList<TextChunk>()
        val current = StringBuilder()
        var currentStart = -1
        var hasOverlap = false

        fun flush() {
            val chunkText = current.toString().trim()
            if (chunkText.isNotEmpty() && currentStart >= 0) {
                result.add(
                    TextChunk(
                        index = result.size,
                        text = chunkText,
                        startChar = currentStart.coerceIn(0, text.length - 1),
                    ),
                )
            }
            current.setLength(0)
            currentStart = -1
            hasOverlap = false
        }

        for (unit in units) {
            val limit = if (hasOverlap) maxChars + overlap + 1 else maxChars
            if (current.isNotEmpty() && current.length + 1 + unit.text.length > limit) {
                val previous = current.toString().trim()
                flush()
                if (overlap > 0 && previous.isNotEmpty()) {
                    val tail = previous.takeLast(overlap).trimStart('\n', '\r', ' ', '\t')
                    if (tail.isNotEmpty()) {
                        current.append(tail)
                        hasOverlap = true
                    }
                }
            }
            if (current.isNotEmpty()) current.append('\n')
            if (currentStart < 0) currentStart = unit.start
            current.append(unit.text)
        }
        flush()
        return result
    }

    /** 切块时的最小单元：一段正常段落，或超长段落切分后的片段。 */
    private data class Unit(val start: Int, val text: String)

    /** 按空行拆段，再把超长段落拆成不超过 maxChars 的句子/子句/硬切片段。 */
    private fun splitUnits(text: String, maxChars: Int): List<Unit> {
        val units = ArrayList<Unit>()
        val paragraphs = ArrayList<Unit>()
        var pos = 0

        while (pos < text.length) {
            // 跳过空行
            while (pos < text.length) {
                val end = lineEnd(text, pos)
                if (text.substring(pos, end).isBlank()) {
                    if (end >= text.length) {
                        pos = text.length
                        break
                    }
                    pos = end + 1
                } else {
                    break
                }
            }
            if (pos >= text.length) break

            // 连续非空行组成一个段落，行间换行保留在段落文本内
            val paraStart = pos
            var paraEnd = pos
            while (pos < text.length) {
                val end = lineEnd(text, pos)
                if (text.substring(pos, end).isBlank()) break
                paraEnd = end
                pos = if (end < text.length) end + 1 else end
            }
            val raw = text.substring(paraStart, paraEnd)
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                val leading = raw.indexOfFirst { !it.isWhitespace() }
                paragraphs.add(Unit(paraStart + leading, trimmed))
            }
        }

        for (paragraph in paragraphs) {
            if (paragraph.text.length <= maxChars) {
                units.add(paragraph)
            } else {
                units.addAll(splitLongParagraph(paragraph, maxChars))
            }
        }
        return units
    }

    /** 返回从 start 开始这一行的结束下标（'\n' 的下标或 text.length）。 */
    private fun lineEnd(text: String, start: Int): Int {
        val newline = text.indexOf('\n', start)
        return if (newline < 0) text.length else newline
    }

    /**
     * 切分超长段落：优先在句级标点处断开，其次逗号/冒号/空白，最后硬切。
     * 切分只发生在窗口后半段，避免产生大量过碎的片段。
     */
    private fun splitLongParagraph(unit: Unit, maxChars: Int): List<Unit> {
        val out = ArrayList<Unit>()
        val text = unit.text
        val n = text.length
        var offset = 0

        while (offset < n) {
            while (offset < n && text[offset].isWhitespace()) offset++
            if (offset >= n) break

            if (n - offset <= maxChars) {
                val piece = text.substring(offset)
                val trimmed = piece.trim()
                if (trimmed.isNotEmpty()) {
                    val leading = piece.indexOfFirst { !it.isWhitespace() }
                    out.add(Unit(unit.start + offset + leading, trimmed))
                }
                break
            }

            val windowStart = offset + maxChars / 2
            val windowEnd = offset + maxChars

            var cut = -1
            for (i in windowEnd - 1 downTo windowStart) {
                if (text[i] in SENTENCE_END) {
                    cut = i + 1
                    break
                }
            }
            if (cut < 0) {
                for (i in windowEnd - 1 downTo windowStart) {
                    if (text[i] in CLAUSE_END || text[i].isWhitespace()) {
                        cut = i + 1
                        break
                    }
                }
            }
            if (cut <= offset) cut = windowEnd

            val piece = text.substring(offset, cut)
            val trimmed = piece.trim()
            if (trimmed.isNotEmpty()) {
                val leading = piece.indexOfFirst { !it.isWhitespace() }
                out.add(Unit(unit.start + offset + leading, trimmed))
            }
            offset = cut
        }
        return out
    }
}
