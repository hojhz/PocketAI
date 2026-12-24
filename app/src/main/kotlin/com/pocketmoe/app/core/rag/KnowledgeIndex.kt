package com.pocketmoe.app.core.rag

import java.util.Locale

/**
 * 纯 Kotlin 轻量检索工具：中文字符 bigram 分词、FTS4 MATCH 查询构造与相关性打分。
 * 不依赖 Android API，索引首版不引入 embedding 模型。
 */
object KnowledgeIndex {
    private const val MAX_TOKENS = 64

    /**
     * 分词：
     * - 中文连续片段切成字符 bigram；长度为 1 的连续片段（单个汉字）保留为一个 token；
     * - 拉丁字母/数字连续片段转小写，长度 >= 2 或单个数字才保留；
     * - 结果去重并保持出现顺序，最多 64 个 token。
     */
    fun tokens(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val result = LinkedHashSet<String>()
        val word = StringBuilder()
        var previousHan = -1
        var hanRunLength = 0

        fun flushHan() {
            if (hanRunLength == 1 && previousHan >= 0) {
                addToken(result, String(Character.toChars(previousHan)))
            }
            previousHan = -1
            hanRunLength = 0
        }

        fun flushWord() {
            if (word.isNotEmpty()) {
                val token = word.toString().lowercase(Locale.ROOT)
                if (token.length >= 2 || (token.length == 1 && token[0].isDigit())) {
                    addToken(result, token)
                }
                word.setLength(0)
            }
        }

        var index = 0
        while (index < text.length && result.size < MAX_TOKENS) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            when {
                isHan(codePoint) -> {
                    flushWord()
                    if (previousHan >= 0) {
                        addToken(
                            result,
                            String(Character.toChars(previousHan)) + String(Character.toChars(codePoint)),
                        )
                    }
                    previousHan = codePoint
                    hanRunLength += 1
                }
                isWordChar(codePoint) -> {
                    flushHan()
                    word.appendCodePoint(codePoint)
                }
                else -> {
                    flushHan()
                    flushWord()
                }
            }
        }
        flushHan()
        flushWord()
        return result.toList()
    }

    /**
     * 构造 FTS4 MATCH 查询串：tokens 去重后每个 token 用双引号包裹，以 " OR " 拼接；
     * 没有 token 时返回空串。
     */
    fun ftsQuery(query: String): String {
        val distinct = tokens(query).distinct()
        if (distinct.isEmpty()) return ""
        return distinct.joinToString(" OR ") { "\"" + it.replace("\"", "\"\"") + "\"" }
    }

    /**
     * 轻量相关性打分：query token 在 chunkText 的 tokens 中的出现次数加权求和后归一化到 0..1。
     * bigram token 权重 1，整词 token（拉丁/数字词或单个汉字）权重 2；
     * 单个 token 的命中强度为 `count / (count + 1)`（出现次数越多越高但不超过 1），
     * 再按 query token 总权重归一化，使全部 token 至少命中一次时得分为 1。
     *
     * 单个汉字/单个数字查询在 bigram 词典中通常不存在，会退化为在原文中统计出现次数，
     * 以保证单字符检索可用。
     */
    fun score(query: String, chunkText: String): Double {
        val queryTokens = tokens(query)
        if (queryTokens.isEmpty() || chunkText.isEmpty()) return 0.0
        val lowerChunk = chunkText.lowercase(Locale.ROOT)
        var matched = 0.0
        var total = 0.0
        for (token in queryTokens) {
            val weight = weightOf(token)
            total += weight
            val hits = countOccurrences(lowerChunk, token.lowercase(Locale.ROOT))
            if (hits > 0) {
                matched += weight * (hits.toDouble() / (hits + 1))
            }
        }
        if (total <= 0.0 || matched <= 0.0) return 0.0
        return (2.0 * matched / total).coerceIn(0.0, 1.0)
    }

    /** 纯内存 Top-K 检索：按分数降序返回分数 > 0 的 (原始 index, 分数)，并列时按 index 升序。 */
    fun rank(query: String, chunks: List<String>, topK: Int): List<Pair<Int, Double>> {
        if (topK <= 0 || chunks.isEmpty() || tokens(query).isEmpty()) return emptyList()
        val scored = ArrayList<Pair<Int, Double>>()
        for (index in chunks.indices) {
            val value = score(query, chunks[index])
            if (value > 0.0) scored.add(index to value)
        }
        return scored
            .sortedWith(
                compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first },
            )
            .take(topK)
    }

    private fun addToken(result: LinkedHashSet<String>, token: String) {
        if (result.size >= MAX_TOKENS || token.isEmpty()) return
        result.add(token)
    }

    private fun isHan(codePoint: Int): Boolean =
        Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN

    private fun isWordChar(codePoint: Int): Boolean =
        !isHan(codePoint) && Character.isLetterOrDigit(codePoint)

    /** 两个汉字组成的 token 视为 bigram（权重 1），其余（整词/单字）权重 2。 */
    private fun weightOf(token: String): Double {
        if (token.length == 2) {
            val first = token[0].code
            val second = token[1].code
            if (isHan(first) && isHan(second)) return 1.0
        }
        return 2.0
    }

    private fun countOccurrences(text: String, token: String): Int {
        if (token.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(token)
        while (index >= 0) {
            count += 1
            index = text.indexOf(token, index + token.length)
        }
        return count
    }
}
