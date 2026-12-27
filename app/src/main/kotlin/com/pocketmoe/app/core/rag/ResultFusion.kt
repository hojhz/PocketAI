package com.pocketmoe.app.core.rag

/**
 * 一个参与融合的检索来源：本地知识库或某个远程绑定。
 *
 * @property id 来源标识（仅用于调用方诊断/区分；融合只依赖顺序与 [weight]）
 * @property weight 来源权重；<= 0 或非有限值会被 [ResultFusion.fuse] 忽略
 * @property hits 该来源按自身相关性降序排列的命中（顺序即名次）
 */
data class RankedSource(val id: String, val weight: Double, val hits: List<RetrievalHit>)

/**
 * 多路检索结果融合与多样性重排（纯 Kotlin）。
 *
 * - [fuse]：单源直接 `diversify(hits, topK)` 并保留原始分数；多源用加权 RRF
 *   `weight / (rrfK + rank)`（rank = index + 1）累加，不依赖各来源的原始分数量纲；
 *   内容重复的命中并入同一簇累加 RRF，代表命中取簇内原始单条分数最高者，最终分数是
 *   归一化到 1.0 的簇 RRF，再经 [diversify] 取 topK。
 * - [diversify]：开启多样性且 hits.size > topK 时用贪心 MMR
 *   `λ × score/maxScore − (1 − λ) × maxSimToSelected`，相似度为 token Jaccard；
 *   分数与对象保持不变，λ = 1 时等价于按 score 稳定降序。
 */
object ResultFusion {
    private const val DEDUPE_PREFIX_CHARS = 160
    private const val DUPLICATE_JACCARD = 0.9
    private const val MAX_SIMILARITY_TOKENS = 256

    /**
     * 融合多个来源并做多样性重排，返回最多 [topK] 条结果。
     * 空来源、topK <= 0、所有来源权重 <= 0 或无非空命中时返回空列表。
     */
    fun fuse(
        sources: List<RankedSource>,
        topK: Int,
        tuning: RetrievalTuning = RetrievalTuning.DEFAULT,
    ): List<RetrievalHit> {
        if (topK <= 0 || sources.isEmpty()) return emptyList()
        val t = tuning.sanitized()
        val valid = sources.filter { source ->
            source.weight.isFinite() && source.weight > 0.0 && source.hits.isNotEmpty()
        }
        if (valid.isEmpty()) return emptyList()
        if (valid.size == 1) return diversify(valid[0].hits, topK, t)

        val clusters = ArrayList<Cluster>()
        for (source in valid) {
            for ((index, hit) in source.hits.withIndex()) {
                val contribution = source.weight / (t.rrfK + index + 1.0)
                val normalizedText = QueryRewriter.normalize(hit.text)
                val key = dedupeKey(normalizedText)
                val tokens = similarityTokens(normalizedText)
                var target: Cluster? = null
                for (cluster in clusters) {
                    if (cluster.key == key || jaccard(cluster.tokens, tokens) >= DUPLICATE_JACCARD) {
                        target = cluster
                        break
                    }
                }
                if (target != null) {
                    target.add(hit, contribution)
                } else {
                    clusters.add(Cluster(key, tokens).also { it.add(hit, contribution) })
                }
            }
        }
        if (clusters.isEmpty()) return emptyList()
        val maxRrf = clusters.maxOf { it.rrf }
        if (maxRrf <= 0.0 || !maxRrf.isFinite()) return emptyList()

        val fused = clusters.mapNotNull { cluster ->
            val representative = cluster.representative ?: return@mapNotNull null
            representative.copy(score = (cluster.rrf / maxRrf).coerceIn(0.0, 1.0))
        }.sortedByDescending { it.score }
        if (fused.isEmpty()) return emptyList()
        return diversify(fused, topK, t)
    }

    /**
     * 贪心 MMR 多样性选择：每轮选 `λ × score/maxScore − (1 − λ) × maxSimToSelected` 最大者
     * （并列取原顺序靠前者），返回的命中对象与分数保持不变。
     * 关闭多样性或 hits.size <= topK 时直接 take(topK)。
     */
    fun diversify(
        hits: List<RetrievalHit>,
        topK: Int,
        tuning: RetrievalTuning = RetrievalTuning.DEFAULT,
    ): List<RetrievalHit> {
        if (topK <= 0 || hits.isEmpty()) return emptyList()
        val t = tuning.sanitized()
        if (!t.enableDiversity || hits.size <= topK) return hits.take(topK)

        val lambda = t.diversityLambda
        val tokenSets = Array(hits.size) { similarityTokens(QueryRewriter.normalize(hits[it].text)) }
        val maxScore = hits.maxOf { it.score }
        val scale = if (maxScore > 0.0 && maxScore.isFinite()) maxScore else 1.0
        val chosen = BooleanArray(hits.size)
        val maxSim = DoubleArray(hits.size)
        val selected = ArrayList<Int>(minOf(topK, hits.size))

        repeat(minOf(topK, hits.size)) {
            var best = -1
            var bestValue = Double.NEGATIVE_INFINITY
            for (i in hits.indices) {
                if (chosen[i]) continue
                val normalizedScore = hits[i].score / scale
                val value = lambda * normalizedScore - (1.0 - lambda) * maxSim[i]
                if (best < 0 || value > bestValue) {
                    best = i
                    bestValue = value
                }
            }
            if (best < 0) return@repeat
            chosen[best] = true
            selected.add(best)
            for (j in hits.indices) {
                if (chosen[j]) continue
                val similarity = jaccard(tokenSets[best], tokenSets[j])
                if (similarity > maxSim[j]) maxSim[j] = similarity
            }
        }
        return selected.map { hits[it] }
    }

    private class Cluster(val key: String, val tokens: Set<String>) {
        var rrf: Double = 0.0
        var representative: RetrievalHit? = null
        var bestScore: Double = Double.NEGATIVE_INFINITY

        fun add(hit: RetrievalHit, contribution: Double) {
            rrf += contribution
            val current = representative
            if (current == null || hit.score > bestScore) {
                representative = hit
                bestScore = hit.score
            }
        }
    }

    /** 去重键：normalize 后去掉空白与标点，取前 160 个字符；全为标点时退回原文前 160 字符。 */
    private fun dedupeKey(normalizedText: String): String {
        val stripped = stripWhitespaceAndPunctuation(normalizedText)
        if (stripped.isNotEmpty()) return stripped.take(DEDUPE_PREFIX_CHARS)
        return "raw:" + normalizedText.take(DEDUPE_PREFIX_CHARS)
    }

    private fun stripWhitespaceAndPunctuation(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            i += Character.charCount(codePoint)
            if (Character.isWhitespace(codePoint)) continue
            when (Character.getType(codePoint)) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
                -> continue
            }
            out.appendCodePoint(codePoint)
        }
        return out.toString()
    }

    /** 相似度用 token 集合：对归一文本取 KnowledgeIndex.tokens，最多前 256 个。 */
    private fun similarityTokens(normalizedText: String): Set<String> {
        if (normalizedText.isEmpty()) return emptySet()
        val tokens = KnowledgeIndex.tokens(normalizedText)
        return if (tokens.size <= MAX_SIMILARITY_TOKENS) {
            tokens.toSet()
        } else {
            tokens.subList(0, MAX_SIMILARITY_TOKENS).toSet()
        }
    }

    /** Jaccard 相似度；任一侧为空（或两者皆空）时视为 0，不因“都没有 token”而误判重复。 */
    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val small = if (a.size <= b.size) a else b
        val large = if (a.size <= b.size) b else a
        var intersection = 0
        for (token in small) {
            if (token in large) intersection += 1
        }
        if (intersection == 0) return 0.0
        val union = small.size + large.size - intersection
        return intersection.toDouble() / union.toDouble()
    }
}
