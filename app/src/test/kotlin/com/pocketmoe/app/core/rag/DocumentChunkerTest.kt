package com.pocketmoe.app.core.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentChunkerTest {
    @Test
    fun shortTextBecomesSingleChunk() {
        val text = "这是第一段。\n\n这是第二段。"
        val chunks = DocumentChunker.chunk(text)

        assertEquals(1, chunks.size)
        assertEquals(0, chunks[0].index)
        assertEquals(0, chunks[0].startChar)
        assertTrue(chunks[0].text.contains("这是第一段。"))
        assertTrue(chunks[0].text.contains("这是第二段。"))
        assertEquals(chunks[0].text, chunks[0].text.trim())
    }

    @Test
    fun blankTextReturnsEmptyList() {
        assertTrue(DocumentChunker.chunk("").isEmpty())
        assertTrue(DocumentChunker.chunk("   \n\t\n\r\n  ").isEmpty())
    }

    @Test
    fun longTextSplitsWithinLimitKeepsOrderAndCoversContent() {
        val maxChars = 300
        val overlap = 60
        val paragraph = "这是一段用于测试切块的长文本，包含多个句子。"
        val text = (1..20).joinToString("\n\n") { "$paragraph 第${it}段结束。" }
        val chunks = DocumentChunker.chunk(text, maxChars = maxChars, overlap = overlap)

        // 不变量：每块长度 <= maxChars + overlap + 1（重叠前缀 + 分隔换行）。
        assertTrue(chunks.size > 1)
        chunks.forEachIndexed { expectedIndex, chunk ->
            assertEquals(expectedIndex, chunk.index)
            assertTrue(chunk.text.isNotEmpty())
            assertEquals(chunk.text, chunk.text.trim())
            assertTrue(
                "块长度 ${chunk.text.length} 超过上限 ${maxChars + overlap + 1}",
                chunk.text.length <= maxChars + overlap + 1,
            )
            assertTrue(chunk.startChar in 0 until text.length)
        }
        for (i in 1 until chunks.size) {
            assertTrue(chunks[i].startChar > chunks[i - 1].startChar)
        }
        // 主要段落内容都被覆盖。
        for (i in 1..20) {
            val marker = "第${i}段结束。"
            assertTrue("缺少第 $i 段内容", chunks.any { it.text.contains(marker) })
        }
        assertTrue(chunks.first().text.startsWith(paragraph))
        assertTrue(chunks.last().text.endsWith("第20段结束。"))
    }

    @Test
    fun paragraphsAreSplitBeforeMerging() {
        val p1 = "甲".repeat(250)
        val p2 = "乙".repeat(250)
        val text = "$p1\n\n$p2"
        val chunks = DocumentChunker.chunk(text, maxChars = 400, overlap = 0)

        assertEquals(2, chunks.size)
        assertEquals(p1, chunks[0].text)
        assertEquals(p2, chunks[1].text)
        assertEquals(0, chunks[0].startChar)
        assertEquals(252, chunks[1].startChar)
    }

    @Test
    fun adjacentChunksShareOverlap() {
        val text = "知识点".repeat(200)
        val maxChars = 200
        val overlap = 40
        val chunks = DocumentChunker.chunk(text, maxChars = maxChars, overlap = overlap)

        assertTrue(chunks.size >= 2)
        val tail = chunks[0].text.takeLast(overlap)
        assertEquals(overlap, tail.length)
        assertTrue(chunks[1].text.startsWith(tail))
        assertTrue(chunks.all { it.text.length <= maxChars + overlap + 1 })
    }

    @Test
    fun veryLongParagraphIsHardCut() {
        val text = "字".repeat(1000)
        val chunks = DocumentChunker.chunk(text, maxChars = 300, overlap = 0)

        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.text.length <= 300 })
        assertTrue(chunks.all { chunk -> chunk.text.all { it == '字' } })
        assertEquals(1000, chunks.sumOf { it.text.length })
        assertEquals(listOf(0, 300, 600, 900), chunks.map { it.startChar })
        assertEquals(4, chunks.size)
    }

    @Test
    fun rejectsInvalidParameters() {
        assertThrows(IllegalArgumentException::class.java) {
            DocumentChunker.chunk("abc", maxChars = 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DocumentChunker.chunk("abc", maxChars = 300, overlap = 151)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DocumentChunker.chunk("abc", maxChars = 300, overlap = -1)
        }
    }
}
