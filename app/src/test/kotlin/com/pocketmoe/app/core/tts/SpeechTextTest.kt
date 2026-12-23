package com.pocketmoe.app.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {
    @Test
    fun stripsCommonMarkdownAndKeepsReadableContent() {
        val markdown = """
            ## 今日天气
            这是 **重点**，还有 `code` 和 [官网](https://example.com)。

            - 第一项
            - 第二项
        """.trimIndent()

        val spoken = SpeechText.prepare(markdown)

        assertEquals("今日天气，这是重点，还有code和官网。第一项，第二项", spoken.replace(" ", ""))
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains("`"))
        assertFalse(spoken.contains("https://"))
    }

    @Test
    fun replacesCodeBlocksWithNaturalNotice() {
        val markdown = """
            做法如下：
            ```kotlin
            fun main() = println("hello")
            ```
            然后重新运行。
        """.trimIndent()

        val spoken = SpeechText.prepare(markdown)

        assertTrue(spoken.contains("代码部分已省略"))
        assertTrue(spoken.contains("然后重新运行"))
        assertFalse(spoken.contains("println"))
        assertFalse(spoken.contains("```"))
    }

    @Test
    fun keepsChineseEnglishNumbersAndPunctuation() {
        val raw = "PocketMoE 使用 Qwen3.5-4B，在 12 GB 手机上离线运行。速度约 1.5×！"
        assertEquals(raw, SpeechText.prepare(raw))
    }

    @Test
    fun handlesOrderedListsAndTables() {
        val markdown = """
            1. 打开设置
            2. 选择模型

            | 名称 | 状态 |
            | --- | --- |
            | 语音 | 就绪 |
        """.trimIndent()

        val spoken = SpeechText.prepare(markdown)

        assertTrue(spoken.contains("1、打开设置"))
        assertTrue(spoken.contains("2、选择模型"))
        assertFalse(spoken.contains("---"))
        assertFalse(spoken.contains("|"))
    }

    @Test
    fun truncatesAtSentenceBoundaryWithinLimit() {
        val raw = (1..40).joinToString("") { "第${it}句话内容比较长。" }
        val limit = 80

        val spoken = SpeechText.prepare(raw, maxChars = limit)

        assertTrue(spoken.length <= limit)
        assertTrue(spoken.endsWith("其余内容请查看屏幕。"))
        assertTrue(spoken.substringBefore("其余内容").endsWith("。"))
    }

    @Test
    fun tinyLimitStillReturnsBoundedText() {
        val spoken = SpeechText.prepare("你好，这是一个用于测试的小限制。", maxChars = 12)
        assertTrue(spoken.length <= 12)
        assertTrue(spoken.isNotEmpty())
    }

    @Test
    fun pureCodeAndWhitespaceProduceEmptySpeech() {
        assertEquals("", SpeechText.prepare("```python\nprint('hello')\n```"))
        assertEquals("", SpeechText.prepare("   \n\t  "))
        assertEquals("", SpeechText.prepare("~~~\nfun main() {}\n~~~"))
    }
}
