package com.pocketmoe.app.core.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeIndexTest {
    @Test
    fun tokenizesChineseAsCharacterBigrams() {
        assertEquals(listOf("知识", "识库"), KnowledgeIndex.tokens("知识库"))
        assertEquals(listOf("本地", "地知", "知识", "识库"), KnowledgeIndex.tokens("本地知识库"))
        assertEquals(listOf("库"), KnowledgeIndex.tokens("库"))
        // 非连续汉字片段各自成段，不会跨标点组成 bigram。
        assertEquals(listOf("知识", "库"), KnowledgeIndex.tokens("知识，库"))
    }

    @Test
    fun lowercasesLatinWordsAndFiltersShortLetters() {
        assertEquals(listOf("pocketai"), KnowledgeIndex.tokens("PocketAI"))
        assertEquals(listOf("pocketai", "2026", "5"), KnowledgeIndex.tokens("PocketAI, 2026 a 5"))
        assertEquals(emptyList<String>(), KnowledgeIndex.tokens("a b c"))
        assertEquals(listOf("qwen3", "5"), KnowledgeIndex.tokens("Qwen3.5"))
    }

    @Test
    fun deduplicatesAndCapsTokensAt64() {
        assertEquals(listOf("知识"), KnowledgeIndex.tokens("知识 知识"))
        val chars = (0x4E00 until 0x4E00 + 200).map { it.toChar() }.joinToString("")
        val capped = KnowledgeIndex.tokens(chars)
        assertEquals(64, capped.size)
        assertEquals(capped.size, capped.toSet().size)
    }

    @Test
    fun buildsQuotedOrFtsQuery() {
        assertEquals(
            "\"知识\" OR \"识库\"",
            KnowledgeIndex.ftsQuery("知识库"),
        )
        assertEquals(
            "\"pocketai\" OR \"知识\" OR \"识库\"",
            KnowledgeIndex.ftsQuery("PocketAI 知识库"),
        )
        assertEquals("\"知识\"", KnowledgeIndex.ftsQuery("知识 知识"))
        assertEquals("", KnowledgeIndex.ftsQuery(""))
        assertEquals("", KnowledgeIndex.ftsQuery("，。！"))
    }

    @Test
    fun scoresRelevantChunksHigherAndStaysInRange() {
        val query = "知识库"
        val exact = KnowledgeIndex.score(query, "这是一个本地知识库，支持检索。")
        val partial = KnowledgeIndex.score(query, "这里只提到了知识。")
        val partialRepeated = KnowledgeIndex.score(query, "这里只提到了知识，知识很重要。")
        val unrelated = KnowledgeIndex.score(query, "今天天气不错。")

        assertTrue("完全命中应高于部分命中: $exact vs $partial", exact > partial)
        assertTrue("部分命中应高于无关文本: $partial vs $unrelated", partial > unrelated)
        assertTrue("多次出现的 token 应更高: $partialRepeated vs $partial", partialRepeated > partial)
        assertTrue("完全命中应高于重复的部分命中: $exact vs $partialRepeated", exact > partialRepeated)
        assertEquals(0.0, unrelated, 0.0)
        assertTrue(exact > 0.0 && exact <= 1.0)
        assertTrue(partial >= 0.0 && partial <= 1.0)
        assertEquals(1.0, KnowledgeIndex.score("知识库", "知识库"), 1e-9)
    }

    @Test
    fun scoresSingleCharacterAndLatinQueries() {
        assertTrue(KnowledgeIndex.score("库", "本地知识库") > 0.0)
        assertEquals(0.0, KnowledgeIndex.score("库", "今天天气不错"), 0.0)
        assertTrue(KnowledgeIndex.score("PocketAI", "PocketAI 是一个本地应用") > 0.0)
        assertEquals(0.0, KnowledgeIndex.score("", "任意文本"), 0.0)
        assertEquals(0.0, KnowledgeIndex.score("知识", ""), 0.0)
    }

    @Test
    fun rankReturnsTopKPositiveCandidatesSortedByScore() {
        val chunks = listOf(
            "今天天气不错，适合散步。",
            "这里只提到了知识，没有别的。",
            "这是一个本地知识库，支持全文检索与引用。",
        )
        val ranked = KnowledgeIndex.rank("知识库", chunks, 5)
        assertEquals(listOf(2, 1), ranked.map { it.first })
        assertTrue(ranked[0].second > ranked[1].second)
        assertTrue(ranked.all { it.second > 0.0 })

        val topOne = KnowledgeIndex.rank("知识库", chunks, 1)
        assertEquals(listOf(2), topOne.map { it.first })

        val single = KnowledgeIndex.rank("库", listOf("今天天气不错", "本地知识库"), 3)
        assertEquals(listOf(1), single.map { it.first })
    }

    @Test
    fun rankHandlesEmptyQueryAndZeroTopK() {
        val chunks = listOf("知识库")
        assertTrue(KnowledgeIndex.rank("", chunks, 3).isEmpty())
        assertTrue(KnowledgeIndex.rank("。", chunks, 3).isEmpty())
        assertTrue(KnowledgeIndex.rank("知识库", chunks, 0).isEmpty())
        assertTrue(KnowledgeIndex.rank("知识库", emptyList(), 3).isEmpty())
    }
}
