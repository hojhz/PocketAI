package com.pocketmoe.app.core.rag

/**
 * 检索打分器（纯 Kotlin、确定性）：在 baseline [KnowledgeIndex.score] 的思想上加入
 * 词频饱和、精确短语奖励、文档名覆盖与长块惩罚。
 *
 * 对单个查询变体 `v`（经 [QueryRewriter.normalize]，不在此处改写）：
 * 1. token = `KnowledgeIndex.tokens(v)`；双汉字 bigram 用 `bigramWeight`，其余（拉丁词/数字/单汉字）
 *    用 `unigramWeight`；
 * 2. 每个 token 在归一后的正文中做不重叠计数 tf，饱和值 `tf / (tf + tfSaturation)`，
 *    coverage = Σ(w × sat) / Σw；
 * 3. phrase：v 去掉空白后长度 ≥ 2 且正文（去空白）包含它时为 1，否则 0；
 * 4. titleCoverage：同一 coverage 公式作用于归一后的文档名（文档名为空时为 0）；
 * 5. raw = (coverage + phraseWeight × phrase + titleWeight × titleCoverage)
 *          / (1 + phraseWeight + titleWeight)；
 * 6. lenFactor = 1 − lengthWeight × (1 − min(1, lengthRefChars / max(1, chunkText.length)))；
 * 7. 返回 (raw × lenFactor).coerceIn(0, 1)；无 token 或三部分均无命中时为 0。
 */
object RetrievalScorer {
    /** 对单个查询（仅 normalize，不做改写）打分；改写感知请用 [scoreVariants]。 */
    fun score(
        query: String,
        chunkText: String,
        docName: String = "",
        tuning: RetrievalTuning = RetrievalTuning.DEFAULT,
    ): Double = scoreNormalized(QueryRewriter.normalize(query), chunkText, docName, tuning.sanitized())

    /** 对多个查询变体（通常来自 [QueryRewriter.variants]）分别打分并取最大值；空列表返回 0。 */
    fun scoreVariants(
        variants: List<String>,
        chunkText: String,
        docName: String = "",
        tuning: RetrievalTuning = RetrievalTuning.DEFAULT,
    ): Double {
        if (variants.isEmpty()) return 0.0
        val t = tuning.sanitized()
        var best = 0.0
        for (variant in variants) {
            val value = scoreNormalized(QueryRewriter.normalize(variant), chunkText, docName, t)
            if (value > best) best = value
        }
        return best
    }

    /** 默认参数下 [score] 的便捷入口。 */
    fun relevance(query: String, chunkText: String, docName: String = ""): Double =
        score(query, chunkText, docName, RetrievalTuning.DEFAULT)

    private fun scoreNormalized(
        queryNorm: String,
        chunkText: String,
        docName: String,
        tuning: RetrievalTuning,
    ): Double {
        if (queryNorm.isEmpty() || chunkText.isEmpty()) return 0.0
        val tokens = KnowledgeIndex.tokens(queryNorm)
        if (tokens.isEmpty()) return 0.0
        val chunkNorm = QueryRewriter.normalize(chunkText)
        if (chunkNorm.isEmpty()) return 0.0

        val coverage = coverageOf(tokens, chunkNorm, tuning)
        val phrase = collapseWhitespace(queryNorm)
        val phraseHit = if (phrase.length >= 2 && collapseWhitespace(chunkNorm).contains(phrase)) 1.0 else 0.0
        val docNorm = if (docName.isEmpty()) "" else QueryRewriter.normalize(docName)
        val titleCoverage = if (docNorm.isEmpty()) 0.0 else coverageOf(tokens, docNorm, tuning)

        val raw = (coverage + tuning.phraseWeight * phraseHit + tuning.titleWeight * titleCoverage) /
            (1.0 + tuning.phraseWeight + tuning.titleWeight)
        if (raw <= 0.0) return 0.0

        val ref = tuning.lengthRefChars.toDouble()
        val length = maxOf(1, chunkText.length).toDouble()
        val lengthFactor = 1.0 - tuning.lengthWeight * (1.0 - minOf(1.0, ref / length))
        return (raw * lengthFactor).coerceIn(0.0, 1.0)
    }

    /** Σ(w × sat) / Σw ∈ [0, 1]；无 token 时为 0。 */
    private fun coverageOf(tokens: List<String>, haystack: String, tuning: RetrievalTuning): Double {
        var weightSum = 0.0
        var matched = 0.0
        for (token in tokens) {
            val weight = tokenWeight(token, tuning)
            weightSum += weight
            val tf = countOccurrences(haystack, token)
            if (tf > 0) matched += weight * saturate(tf, tuning.tfSaturation)
        }
        if (weightSum <= 0.0) return 0.0
        return (matched / weightSum).coerceIn(0.0, 1.0)
    }

    /** 两个汉字组成的 token 视为 bigram，其余（拉丁词/数字/单汉字）按整词权重。 */
    private fun tokenWeight(token: String, tuning: RetrievalTuning): Double {
        if (token.isEmpty()) return tuning.unigramWeight
        if (token.codePointCount(0, token.length) == 2) {
            val first = token.codePointAt(0)
            val second = token.codePointAt(Character.charCount(first))
            if (isHan(first) && isHan(second)) return tuning.bigramWeight
        }
        return tuning.unigramWeight
    }

    private fun isHan(codePoint: Int): Boolean =
        Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN

    private fun saturate(tf: Int, k: Double): Double {
        if (tf <= 0) return 0.0
        val count = tf.toDouble()
        return count / (count + k)
    }

    /** 不重叠出现次数：每次命中后从 index + token.length 继续查找。 */
    private fun countOccurrences(text: String, token: String): Int {
        if (token.isEmpty() || text.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(token)
        while (index >= 0) {
            count += 1
            index = text.indexOf(token, index + token.length)
        }
        return count
    }

    private fun collapseWhitespace(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            if (!ch.isWhitespace()) out.append(ch)
        }
        return out.toString()
    }
}
