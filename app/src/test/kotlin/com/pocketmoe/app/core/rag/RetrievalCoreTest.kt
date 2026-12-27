package com.pocketmoe.app.core.rag

import com.pocketmoe.app.core.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RetrievalTuning / QueryRewriter / RetrievalScorer / ResultFusion 的纯 JVM 单测。 */
class RetrievalCoreTest {

    // ------------------------------------------------------------ helpers

    private fun hit(
        id: String,
        text: String,
        score: Double,
        doc: String = id,
        chunkIndex: Int = 0,
        baseId: String = "base",
        baseName: String = "知识库",
    ): RetrievalHit = RetrievalHit(
        baseId = baseId,
        baseName = baseName,
        documentId = id,
        documentName = "文档-$doc",
        chunkIndex = chunkIndex,
        text = text,
        score = score,
    )

    // ------------------------------------------------------------ RetrievalTuning

    @Test
    fun defaultTuningMatchesContract() {
        val d = RetrievalTuning.DEFAULT
        assertEquals(6, d.topK)
        assertEquals(8, d.candidateMultiplier)
        assertEquals(0.05, d.minScore, 0.0)
        assertEquals(1.0, d.bigramWeight, 0.0)
        assertEquals(2.0, d.unigramWeight, 0.0)
        assertEquals(1.2, d.tfSaturation, 0.0)
        assertEquals(0.25, d.phraseWeight, 0.0)
        assertEquals(0.15, d.titleWeight, 0.0)
        assertEquals(0.10, d.lengthWeight, 0.0)
        assertEquals(420, d.lengthRefChars)
        assertTrue(d.enableQueryRewrite)
        assertTrue(d.enableDiversity)
        assertEquals(0.90, d.diversityLambda, 0.0)
        assertEquals(60, d.rrfK)
        assertEquals(1.0, d.localWeight, 0.0)
        assertEquals(1.0, d.remoteWeight, 0.0)
        assertEquals(45000L, d.cacheTtlMs)
        assertEquals(d, d.sanitized())
        assertEquals(
            listOf(
                "topK", "candidateMultiplier", "minScore", "bigramWeight", "unigramWeight", "tfSaturation",
                "phraseWeight", "titleWeight", "lengthWeight", "lengthRefChars", "enableQueryRewrite",
                "enableDiversity", "diversityLambda", "rrfK", "localWeight", "remoteWeight", "cacheTtlMs",
            ),
            d.toMap().keys.toList(),
        )
        assertEquals(17, d.toMap().size)
    }

    @Test
    fun sanitizedClampsEveryNumericRange() {
        val low = RetrievalTuning(
            topK = 0,
            candidateMultiplier = 0,
            minScore = -1.0,
            bigramWeight = 0.0,
            unigramWeight = 0.01,
            tfSaturation = 0.0,
            phraseWeight = -1.0,
            titleWeight = -1.0,
            lengthWeight = -1.0,
            lengthRefChars = 10,
            enableQueryRewrite = false,
            enableDiversity = false,
            diversityLambda = 0.1,
            rrfK = 0,
            localWeight = 0.001,
            remoteWeight = 0.001,
            cacheTtlMs = -5L,
        ).sanitized()
        assertEquals(1, low.topK)
        assertEquals(1, low.candidateMultiplier)
        assertEquals(0.0, low.minScore, 0.0)
        assertEquals(0.1, low.bigramWeight, 0.0)
        assertEquals(0.1, low.unigramWeight, 0.0)
        assertEquals(0.1, low.tfSaturation, 0.0)
        assertEquals(0.0, low.phraseWeight, 0.0)
        assertEquals(0.0, low.titleWeight, 0.0)
        assertEquals(0.0, low.lengthWeight, 0.0)
        assertEquals(100, low.lengthRefChars)
        assertFalse(low.enableQueryRewrite)
        assertFalse(low.enableDiversity)
        assertEquals(0.5, low.diversityLambda, 0.0)
        assertEquals(1, low.rrfK)
        assertEquals(0.05, low.localWeight, 0.0)
        assertEquals(0.05, low.remoteWeight, 0.0)
        assertEquals(0L, low.cacheTtlMs)

        val high = RetrievalTuning(
            topK = 99,
            candidateMultiplier = 99,
            minScore = 2.0,
            bigramWeight = 99.0,
            unigramWeight = 99.0,
            tfSaturation = 99.0,
            phraseWeight = 2.0,
            titleWeight = 2.0,
            lengthWeight = 2.0,
            lengthRefChars = 9000,
            diversityLambda = 2.0,
            rrfK = 999,
            localWeight = 99.0,
            remoteWeight = 99.0,
            cacheTtlMs = 9_999_999L,
        ).sanitized()
        assertEquals(12, high.topK)
        assertEquals(16, high.candidateMultiplier)
        assertEquals(1.0, high.minScore, 0.0)
        assertEquals(5.0, high.bigramWeight, 0.0)
        assertEquals(5.0, high.unigramWeight, 0.0)
        assertEquals(5.0, high.tfSaturation, 0.0)
        assertEquals(1.0, high.phraseWeight, 0.0)
        assertEquals(1.0, high.titleWeight, 0.0)
        assertEquals(0.5, high.lengthWeight, 0.0)
        assertEquals(2000, high.lengthRefChars)
        assertEquals(1.0, high.diversityLambda, 0.0)
        assertEquals(200, high.rrfK)
        assertEquals(5.0, high.localWeight, 0.0)
        assertEquals(5.0, high.remoteWeight, 0.0)
        assertEquals(300000L, high.cacheTtlMs)
        assertTrue(high.enableQueryRewrite)
        assertTrue(high.enableDiversity)
    }

    @Test
    fun sanitizedFallsBackToDefaultsForNonFiniteValues() {
        val d = RetrievalTuning.DEFAULT
        val s = RetrievalTuning(
            minScore = Double.NaN,
            bigramWeight = Double.NEGATIVE_INFINITY,
            unigramWeight = Double.POSITIVE_INFINITY,
            tfSaturation = Double.NaN,
            phraseWeight = Double.NaN,
            titleWeight = Double.POSITIVE_INFINITY,
            lengthWeight = Double.NaN,
            diversityLambda = Double.NaN,
            localWeight = Double.NaN,
            remoteWeight = Double.POSITIVE_INFINITY,
        ).sanitized()
        assertEquals(d.minScore, s.minScore, 0.0)
        assertEquals(d.bigramWeight, s.bigramWeight, 0.0)
        assertEquals(d.unigramWeight, s.unigramWeight, 0.0)
        assertEquals(d.tfSaturation, s.tfSaturation, 0.0)
        assertEquals(d.phraseWeight, s.phraseWeight, 0.0)
        assertEquals(d.titleWeight, s.titleWeight, 0.0)
        assertEquals(d.lengthWeight, s.lengthWeight, 0.0)
        assertEquals(d.diversityLambda, s.diversityLambda, 0.0)
        assertEquals(d.localWeight, s.localWeight, 0.0)
        assertEquals(d.remoteWeight, s.remoteWeight, 0.0)
        assertEquals(d, s)
    }

    @Test
    fun mapAndJsonRoundTrip() {
        val custom = RetrievalTuning(
            topK = 4,
            candidateMultiplier = 12,
            minScore = 0.12,
            bigramWeight = 1.5,
            unigramWeight = 2.5,
            tfSaturation = 0.8,
            phraseWeight = 0.4,
            titleWeight = 0.2,
            lengthWeight = 0.25,
            lengthRefChars = 300,
            enableQueryRewrite = false,
            enableDiversity = false,
            diversityLambda = 0.7,
            rrfK = 30,
            localWeight = 1.5,
            remoteWeight = 0.75,
            cacheTtlMs = 12000L,
        )
        val json = MiniJson.stringify(custom.toMap())
        assertEquals(custom, RetrievalTuning.decode(json))
        assertEquals(custom, RetrievalTuning.fromMap(custom.toMap()))
        assertEquals(json, custom.encode())
        val fromMapJson = MiniJson.stringify(RetrievalTuning.DEFAULT.toMap())
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode(fromMapJson))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.DEFAULT.encode().let(RetrievalTuning::decode))
        // JSON 中数值解析为 Long / Double，均可还原
        assertTrue(MiniJson.parse(json) is Map<*, *>)
        val parsed = MiniJson.parse(json) as Map<*, *>
        assertTrue(parsed["topK"] is Long)
        assertTrue(parsed["minScore"] is Double)
        assertTrue(parsed["enableDiversity"] is Boolean)
    }

    @Test
    fun decodeIsLenientAndNeverThrows() {
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode(null))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode(""))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("   "))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("{not json"))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("[1,2,3]"))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("42"))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("\"text\""))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("null"))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.decode("{\"topK\":}"))

        val partial = RetrievalTuning.decode("{\"topK\":3,\"enableDiversity\":false,\"rrfK\":\"75\"}")
        assertEquals(3, partial.topK)
        assertFalse(partial.enableDiversity)
        assertEquals(75, partial.rrfK)
        assertEquals(RetrievalTuning.DEFAULT.minScore, partial.minScore, 0.0)
        assertEquals(RetrievalTuning.DEFAULT.cacheTtlMs, partial.cacheTtlMs)

        val clamped = RetrievalTuning.decode(
            "{\"topK\":999,\"minScore\":-3,\"diversityLambda\":9,\"cacheTtlMs\":99999999}",
        )
        assertEquals(12, clamped.topK)
        assertEquals(0.0, clamped.minScore, 0.0)
        assertEquals(1.0, clamped.diversityLambda, 0.0)
        assertEquals(300000L, clamped.cacheTtlMs)

        // 未知键忽略；字符串布尔与数字形式布尔可解析
        val withExtras = RetrievalTuning.decode(
            "{\"topK\":\"5\",\"enableQueryRewrite\":\"false\",\"enableDiversity\":0,\"unknown\":{\"a\":1}}",
        )
        assertEquals(5, withExtras.topK)
        assertFalse(withExtras.enableQueryRewrite)
        assertFalse(withExtras.enableDiversity)
    }

    @Test
    fun fromMapToleratesTypesAndFallsBackPerField() {
        val map: Map<String, Any?> = mapOf(
            "topK" to 4L,
            "candidateMultiplier" to "12",
            "minScore" to "0.12",
            "bigramWeight" to 1,
            "unigramWeight" to 2L,
            "tfSaturation" to "0.8",
            "phraseWeight" to 0.4,
            "titleWeight" to "0.2",
            "lengthWeight" to 0.25f,
            "lengthRefChars" to 300.0,
            "enableQueryRewrite" to "false",
            "enableDiversity" to 0,
            "diversityLambda" to "0.70",
            "rrfK" to 30.0,
            "localWeight" to "1.5",
            "remoteWeight" to 0.75,
            "cacheTtlMs" to "12000",
        )
        val expected = RetrievalTuning(
            topK = 4,
            candidateMultiplier = 12,
            minScore = 0.12,
            bigramWeight = 1.0,
            unigramWeight = 2.0,
            tfSaturation = 0.8,
            phraseWeight = 0.4,
            titleWeight = 0.2,
            lengthWeight = 0.25,
            lengthRefChars = 300,
            enableQueryRewrite = false,
            enableDiversity = false,
            diversityLambda = 0.70,
            rrfK = 30,
            localWeight = 1.5,
            remoteWeight = 0.75,
            cacheTtlMs = 12000L,
        )
        assertEquals(expected, RetrievalTuning.fromMap(map))

        val bad: Map<String, Any?> = mapOf(
            "topK" to "abc",
            "candidateMultiplier" to true,
            "minScore" to "NaN",
            "bigramWeight" to null,
            "unigramWeight" to listOf(1),
            "tfSaturation" to "",
            "phraseWeight" to "0.5x",
            "titleWeight" to mapOf("a" to 1),
            "lengthWeight" to Double.NaN,
            "lengthRefChars" to "many",
            "enableQueryRewrite" to "maybe",
            "enableDiversity" to 7,
            "diversityLambda" to "-",
            "rrfK" to "thirty",
            "localWeight" to null,
            "remoteWeight" to "Infinity",
            "cacheTtlMs" to "soon",
        )
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.fromMap(bad))
        assertEquals(RetrievalTuning.DEFAULT, RetrievalTuning.fromMap(emptyMap()))

        // 缺键使用默认值；越界被夹到边界；未知键忽略
        val partial = RetrievalTuning.fromMap(mapOf("topK" to 50, "unknown" to "x"))
        assertEquals(12, partial.topK)
        assertEquals(RetrievalTuning.DEFAULT.rrfK, partial.rrfK)
        assertTrue(partial.enableDiversity)
        assertTrue(RetrievalTuning.fromMap(mapOf("enableDiversity" to "TRUE")).enableDiversity)
        assertTrue(RetrievalTuning.fromMap(mapOf("enableDiversity" to 1)).enableDiversity)
    }

    // ------------------------------------------------------------ QueryRewriter

    @Test
    fun normalizeFoldsWidthCaseAndWhitespace() {
        assertEquals("dify api", QueryRewriter.normalize("  Ｄｉｆｙ　ＡＰＩ  "))
        assertEquals("pocketai 知识库", QueryRewriter.normalize("PocketAI\t\n知识库"))
        assertEquals("a b c", QueryRewriter.normalize(" a   b\tc "))
        assertEquals("", QueryRewriter.normalize(""))
        assertEquals("", QueryRewriter.normalize("   \t\n "))
        assertEquals("rag 是什么", QueryRewriter.normalize("ＲＡＧ　是什么"))
        // NFKC 把全角标点折成半角
        assertEquals("如何绑定远程知识库?", QueryRewriter.normalize("如何绑定远程知识库？"))
    }

    @Test
    fun rewriteStripsBoundaryPolitenessAndQuestionWords() {
        assertEquals("绑定远程知识库", QueryRewriter.rewrite("如何绑定远程知识库？"))
        assertEquals("绑定远程知识库", QueryRewriter.rewrite("如何绑定远程知识库"))
        assertEquals("dify 的 api 怎么配置", QueryRewriter.rewrite("请问 Dify 的 API 怎么配置？"))
        assertEquals("远程知识库的检索参数", QueryRewriter.rewrite("介绍一下远程知识库的检索参数"))
        assertEquals("远程知识库的检索参数", QueryRewriter.rewrite("请帮我说明一下远程知识库的检索参数。"))
        assertEquals("离线检索", QueryRewriter.rewrite("解释一下离线检索"))
        assertEquals("离线检索", QueryRewriter.rewrite("解释下离线检索"))
        assertEquals("本地知识库的切片策略", QueryRewriter.rewrite("我想知道本地知识库的切片策略呢"))
        assertEquals("rrf 融合", QueryRewriter.rewrite("解释一下什么是 RRF 融合！"))
        assertEquals("远程知识库连接失败", QueryRewriter.rewrite("为什么远程知识库连接失败？"))
        assertEquals("本地知识库", QueryRewriter.rewrite("本地知识库是什么意思"))
        assertEquals("rag", QueryRewriter.rewrite("RAG 是啥意思？"))
        assertEquals("离线使用", QueryRewriter.rewrite("可以离线使用吗？"))
        assertEquals("支持扫描版 pdf", QueryRewriter.rewrite("有没有支持扫描版 PDF"))
        assertEquals("配置 dify 的 api 地址", QueryRewriter.rewrite("能否告诉我如何配置 dify 的 api 地址呢？"))
        assertEquals("pocketai的检索参数", QueryRewriter.rewrite("介绍一下PocketAI的检索参数吗?"))
        assertEquals("dify 的 api 怎么配置", QueryRewriter.rewrite("请帮我解释下 Dify 的 API 怎么配置？"))
        assertEquals("绑定远程知识库", QueryRewriter.rewrite("怎么绑定远程知识库"))
        // 是否 + 可以 连续剥离
        assertEquals("离线使用", QueryRewriter.rewrite("是否可以离线使用"))
    }

    @Test
    fun rewriteKeepsInteriorWordsAndFallsBackWhenTooShort() {
        // 内部“的”“怎么”等保留
        assertEquals("本地知识库的切片策略", QueryRewriter.rewrite("本地知识库的切片策略"))
        assertEquals("dify 的 api 怎么配置", QueryRewriter.rewrite("dify 的 api 怎么配置"))
        // 裸“说明/介绍”不是前缀，不误伤“说明书”
        assertEquals("说明书在哪里", QueryRewriter.rewrite("说明书在哪里"))
        assertEquals("介绍信的写法", QueryRewriter.rewrite("介绍信的写法"))
        // 回退：改写结果为空或不足 2 字
        assertEquals("如何?", QueryRewriter.rewrite("如何？"))
        assertEquals("为什么", QueryRewriter.rewrite("为什么"))
        assertEquals("吗", QueryRewriter.rewrite("吗"))
        assertEquals("a", QueryRewriter.rewrite("a"))
        assertEquals("", QueryRewriter.rewrite(""))
        assertEquals("怎么样", QueryRewriter.rewrite("怎么样"))
        assertEquals("如何用", QueryRewriter.rewrite("如何用"))
        // 不在前缀表里的词原样保留
        assertEquals("你好", QueryRewriter.rewrite("你好"))
        assertEquals("请教一下如何绑定远程知识库", QueryRewriter.rewrite("请教一下如何绑定远程知识库"))
        // 句首是“怎么”时只剥边界，不碰其余内容
        assertEquals("绑定远程知识库", QueryRewriter.rewrite("怎么绑定远程知识库"))
    }

    @Test
    fun variantsOrderDeduplicatesAndCaps() {
        assertEquals(
            listOf("如何绑定远程知识库?", "绑定远程知识库"),
            QueryRewriter.variants("如何绑定远程知识库？"),
        )
        assertEquals(listOf("本地知识库的切片策略"), QueryRewriter.variants("本地知识库的切片策略"))
        assertEquals(
            listOf("请问 dify 的 api 怎么配置?", "dify 的 api 怎么配置"),
            QueryRewriter.variants("请问 Dify 的 API 怎么配置？"),
        )
        // 改写回退后与 normalize 相同 → 去重为 1 个
        assertEquals(listOf("为什么?"), QueryRewriter.variants("为什么？"))
        assertEquals(emptyList<String>(), QueryRewriter.variants("   "))
        assertEquals(emptyList<String>(), QueryRewriter.variants(""))
        assertEquals(listOf("请教一下如何绑定远程知识库"), QueryRewriter.variants("请教一下如何绑定远程知识库"))

        for (query in listOf("如何绑定远程知识库？", "什么是 RRF？", "介绍一下本地知识库", "吗", "？？？", "  Dify  配置  ")) {
            val variants = QueryRewriter.variants(query)
            assertTrue(variants.size in 1..2)
            assertEquals(variants.size, variants.distinct().size)
            assertEquals(QueryRewriter.normalize(query), variants.first())
            assertTrue(variants.all { it.isNotEmpty() })
        }
    }

    // ------------------------------------------------------------ RetrievalScorer

    @Test
    fun scorerReturnsZeroWithoutTokensOrOverlap() {
        assertEquals(0.0, RetrievalScorer.score("", "远程知识库", "指南"), 0.0)
        assertEquals(0.0, RetrievalScorer.score("！？", "！？", "标题"), 0.0)
        // 单个拉丁字母不产生 token
        assertEquals(0.0, RetrievalScorer.score("a", "a", "a"), 0.0)
        assertEquals(0.0, RetrievalScorer.score("远程知识库", "", "远程知识库"), 0.0)
        assertEquals(0.0, RetrievalScorer.score("远程知识库", "今天天气不错", "指南"), 0.0)
        assertEquals(0.0, RetrievalScorer.scoreVariants(emptyList(), "远程知识库", "远程知识库"), 0.0)
        assertEquals(0.0, RetrievalScorer.scoreVariants(listOf("", "  "), "远程知识库", "远程知识库"), 0.0)
    }

    @Test
    fun scorerIsDeterministicAndBounded() {
        val queries = listOf("远程知识库绑定", "如何绑定远程知识库？", "Dify 的 API 怎么配置", "tfSaturation 词频饱和", "RRF 融合")
        val texts = listOf(
            "绑定远程知识库后，对话时会自动检索其中的文档。",
            "在设置页配置 Dify 的 API 地址与密钥。",
            "",
            "完全无关的一段话",
            "远程知识库绑定步骤 " + "无关填充文字 ".repeat(80),
        )
        val docs = listOf("", "远程知识库绑定指南", "模型下载与量化")
        var nonZero = 0
        for (q in queries) for (text in texts) for (doc in docs) {
            val a = RetrievalScorer.score(q, text, doc)
            val b = RetrievalScorer.score(q, text, doc)
            assertEquals(a, b, 0.0)
            assertTrue(a in 0.0..1.0)
            assertTrue(!a.isNaN())
            assertEquals(a, RetrievalScorer.relevance(q, text, doc), 0.0)
            if (a > 0.0) nonZero += 1
        }
        assertTrue(nonZero > 0)
    }

    @Test
    fun scoreMatchesDocumentedFormula() {
        val tuning = RetrievalTuning.DEFAULT
        val q = "远程知识库"
        val text = "远程知识库可以离线检索。远程知识库"
        // tokens: 远程, 程知, 知识, 识库；每个 tf = 2，权重全部相同 → coverage 等于饱和值
        val sat = 2.0 / (2.0 + tuning.tfSaturation)
        val raw = (sat + tuning.phraseWeight * 1.0) / (1.0 + tuning.phraseWeight + tuning.titleWeight)
        assertEquals(0.625, raw, 1e-12)
        assertEquals(raw, RetrievalScorer.score(q, text, ""), 1e-12)
        assertEquals(RetrievalScorer.score(q, text, "", tuning), RetrievalScorer.relevance(q, text, ""), 0.0)
    }

    @Test
    fun fullHitShortChunkScoresHighestAndApproachesOneWithRepetition() {
        val q = "远程知识库绑定"
        val sat1 = 1.0 / (1.0 + RetrievalTuning.DEFAULT.tfSaturation)
        val text = "远程知识库绑定步骤" // 长度 9 <= 420，无长度惩罚
        val full = RetrievalScorer.score(q, text, "远程知识库绑定")
        // 契约公式：tf=1 时 coverage = titleCoverage = sat1 = 1/(1+k)
        assertEquals((sat1 + 0.25 + 0.15 * sat1) / 1.4, full, 1e-12)
        assertTrue(full > 0.0 && full < 1.0)
        val partial = RetrievalScorer.score(q, "远程知识库", "")
        assertTrue(partial > 0.0 && partial < full)
        // 同一个完整短块词频更高时分数单调上升并逼近 1.0（严格小于 1）
        val repeated = "远程知识库绑定 ".repeat(40) // 320 字符，仍不超过 lengthRefChars
        assertTrue(repeated.length <= RetrievalTuning.DEFAULT.lengthRefChars)
        val high = RetrievalScorer.score(q, repeated, "远程知识库绑定")
        assertEquals((40.0 / (40.0 + 1.2) + 0.25 + 0.15 * sat1) / 1.4, high, 1e-12)
        assertTrue(high > 0.9 && high < 1.0)
        assertTrue(high > full)
        // 任何全命中单次出现的短块，得分都不超过上述“正文 + 短语 + 标题”全命中组合
        val maxSingleHit = RetrievalScorer.score(q, text, q)
        assertTrue(RetrievalScorer.score(q, text, "") <= maxSingleHit)
    }

    @Test
    fun fullerCoverageOutranksPartialCoverage() {
        // 关闭短语/标题奖励，仅观察 coverage 单调性
        val tuning = RetrievalTuning(phraseWeight = 0.0, titleWeight = 0.0)
        val q = "绑定远程知识库" // tokens: 绑定, 定远, 远程, 程知, 知识, 识库
        assertEquals(6, KnowledgeIndex.tokens(q).size)
        val full = RetrievalScorer.score(q, "绑定远程知识库", "", tuning)
        val five = RetrievalScorer.score(q, "绑定远程知识", "", tuning)
        val four = RetrievalScorer.score(q, "远程知识库", "", tuning)
        val one = RetrievalScorer.score(q, "远程", "", tuning)
        val sat = 1.0 / (1.0 + tuning.tfSaturation)
        assertEquals(sat, full, 1e-12)
        assertEquals(5 * sat / 6, five, 1e-12)
        assertEquals(4 * sat / 6, four, 1e-12)
        assertEquals(sat / 6, one, 1e-12)
        assertTrue(full > five && five > four && four > one && one > 0.0)

        // 默认参数下顺序同样单调（默认含短语奖励与分母归一）
        val dfull = RetrievalScorer.score(q, "绑定远程知识库", "")
        val dfive = RetrievalScorer.score(q, "绑定远程知识", "")
        val dfour = RetrievalScorer.score(q, "远程知识库", "")
        assertEquals((sat + 0.25) / 1.4, dfull, 1e-12)
        assertEquals(5 * sat / 6 / 1.4, dfive, 1e-12)
        assertEquals(4 * sat / 6 / 1.4, dfour, 1e-12)
        assertTrue(dfull > dfive && dfive > dfour)
    }

    @Test
    fun exactPhraseBeatsReorderedChunkWithSameCoverage() {
        val tuning = RetrievalTuning(phraseWeight = 0.25, titleWeight = 0.0, lengthWeight = 0.0)
        val q = "远程知识库 绑定" // tokens: 远程, 程知, 知识, 识库, 绑定
        val inOrder = "远程知识库绑定" // 查询去空白后原样出现
        val reordered = "绑定远程知识库" // 命中同样的查询 token，但短语不连续
        val withPhrase = RetrievalScorer.score(q, inOrder, "", tuning)
        val withoutPhrase = RetrievalScorer.score(q, reordered, "", tuning)
        // 两者 coverage 均为 sat = 1/(1+1.2)：有短语 = (sat+0.25)/1.25，无短语 = sat/1.25
        val sat = 1.0 / (1.0 + tuning.tfSaturation)
        assertEquals((sat + 0.25) / 1.25, withPhrase, 1e-12)
        assertEquals(sat / 1.25, withoutPhrase, 1e-12)
        assertTrue(withPhrase > withoutPhrase)
        // phraseWeight = 0 时只剩 coverage，两者相等
        val noPhrase = RetrievalTuning(phraseWeight = 0.0, titleWeight = 0.0, lengthWeight = 0.0)
        assertEquals(
            RetrievalScorer.score(q, inOrder, "", noPhrase),
            RetrievalScorer.score(q, reordered, "", noPhrase),
            1e-12,
        )
        // 1 字短语不享受短语奖励：tf=1 的 coverage 与不含奖励时手算一致
        val tiny = RetrievalTuning(phraseWeight = 0.25, titleWeight = 0.0)
        val tinySat = 1.0 / (1.0 + tiny.tfSaturation)
        assertEquals(tinySat / 1.25, RetrievalScorer.score("库", "知识库", "", tiny), 1e-12)
    }

    @Test
    fun titleCoverageRewardsMatchingDocName() {
        val q = "离线对话"
        val text = "开启飞行模式后仍可使用本地模型进行离线对话。"
        val withTitle = RetrievalScorer.score(q, text, "离线对话设置")
        val withoutTitle = RetrievalScorer.score(q, text, "")
        val unrelatedTitle = RetrievalScorer.score(q, text, "模型下载与量化")
        assertTrue(withTitle > withoutTitle)
        assertEquals(withoutTitle, unrelatedTitle, 1e-12)

        // 正文完全不含查询词、只有文档名覆盖时仍有非零奖励：
        // titleCoverage = sat = 1/(1+1.2)，score = 0.15 * sat / 1.4 ≈ 0.0487
        val titleOnly = RetrievalScorer.score("远程知识库", "完全无关的内容", "远程知识库")
        val sat = 1.0 / (1.0 + RetrievalTuning.DEFAULT.tfSaturation)
        assertEquals(0.15 * sat / 1.4, titleOnly, 1e-12)
        assertTrue(titleOnly > 0.0 && titleOnly < 0.2)

        // titleWeight = 0 时文档名不再影响分数
        val noTitleTuning = RetrievalTuning(titleWeight = 0.0)
        assertEquals(
            RetrievalScorer.score(q, text, "离线对话设置", noTitleTuning),
            RetrievalScorer.score(q, text, "模型下载与量化", noTitleTuning),
            1e-12,
        )
        // 标题匹配比仅正文匹配高（显式权重比较）
        val heavyTitle = RetrievalTuning(titleWeight = 0.5)
        assertTrue(
            RetrievalScorer.score(q, text, "离线对话设置", heavyTitle) >
                RetrievalScorer.score(q, text, "", heavyTitle),
        )
    }

    @Test
    fun longSparseChunkIsPenalizedByLengthFactor() {
        val q = "绑定远程知识库"
        val shortText = "绑定远程知识库"
        val padding = "这里是一段与查询完全无关的填充文字。".repeat(40)
        val longText = shortText + padding
        assertTrue(longText.length > RetrievalTuning.DEFAULT.lengthRefChars)

        val shortScore = RetrievalScorer.score(q, shortText, "")
        val longScore = RetrievalScorer.score(q, longText, "")
        val sat = 1.0 / (1.0 + RetrievalTuning.DEFAULT.tfSaturation)
        assertEquals((sat + 0.25) / 1.4, shortScore, 1e-12)
        assertTrue(shortScore > longScore)

        // 与手算的长度因子一致
        val ref = RetrievalTuning.DEFAULT.lengthRefChars.toDouble()
        val expectedFactor = 1.0 - RetrievalTuning.DEFAULT.lengthWeight * (1.0 - ref / longText.length)
        assertEquals(shortScore * expectedFactor, longScore, 1e-12)
        assertTrue(expectedFactor in 0.5..1.0)

        // lengthWeight = 0 时不惩罚
        val noPenalty = RetrievalTuning(lengthWeight = 0.0)
        val shortNoPenalty = RetrievalScorer.score(q, shortText, "", noPenalty)
        val longNoPenalty = RetrievalScorer.score(q, longText, "", noPenalty)
        assertEquals(shortNoPenalty, longNoPenalty, 1e-12)
        assertTrue(noPenalty.lengthRefChars == RetrievalTuning.DEFAULT.lengthRefChars)

        // 长度恰好等于 lengthRefChars 不惩罚
        val exact = shortText + "填".repeat(RetrievalTuning.DEFAULT.lengthRefChars - shortText.length)
        assertEquals(RetrievalTuning.DEFAULT.lengthRefChars, exact.length)
        assertEquals(shortScore, RetrievalScorer.score(q, exact, ""), 1e-12)

        // 惩罚强度越大，长块得分越低
        val strongPenalty = RetrievalTuning(lengthWeight = 0.5)
        assertTrue(RetrievalScorer.score(q, longText, "", strongPenalty) < longScore)
    }

    @Test
    fun repeatedTermsSaturateAndCannotInflateScore() {
        val q = "知识库"
        val s1 = RetrievalScorer.score(q, "知识库", "")
        val s2 = RetrievalScorer.score(q, "知识库 ".repeat(2), "")
        val s3 = RetrievalScorer.score(q, "知识库 ".repeat(3), "")
        val s20 = RetrievalScorer.score(q, "知识库 ".repeat(20), "")
        val s21 = RetrievalScorer.score(q, "知识库 ".repeat(21), "")
        val s60 = RetrievalScorer.score(q, "知识库 ".repeat(60), "")

        assertTrue(s1 > 0.0)
        assertTrue(s2 > s1 && s3 > s2 && s20 > s2 && s60 > s20)
        assertTrue(s60 < 1.0)
        // 每多出现一次的边际增益递减：1→2 大于 2→3，2→3 远大于 20→21
        assertTrue(s2 - s1 > s3 - s2)
        assertTrue(s3 - s2 > s21 - s20)
        assertTrue(s21 - s20 < (s2 - s1) * 0.05)
        assertTrue(s20 - s1 < 0.45) // 即使出现 20 次，提升也有上限

        // 重复堆单个词远不如完整命中
        val q2 = "绑定远程知识库"
        val exact = RetrievalScorer.score(q2, "绑定远程知识库", "")
        val stuffed = RetrievalScorer.score(q2, "绑定 ".repeat(80), "")
        assertTrue(exact > 0.5)
        assertTrue(stuffed < 0.15)
        assertTrue(exact > 4 * stuffed)
    }

    @Test
    fun scoreVariantsUsesBestVariantAndNormalizesEach() {
        val chunk = "绑定远程知识库时需要填写服务地址与访问令牌。"
        val variants = QueryRewriter.variants("如何绑定远程知识库？")
        assertEquals(listOf("如何绑定远程知识库?", "绑定远程知识库"), variants)

        val originalOnly = RetrievalScorer.score("如何绑定远程知识库？", chunk)
        val rewrittenOnly = RetrievalScorer.score("绑定远程知识库", chunk)
        val combined = RetrievalScorer.scoreVariants(variants, chunk)
        assertEquals(maxOf(originalOnly, rewrittenOnly), combined, 1e-12)
        assertEquals(rewrittenOnly, combined, 1e-12)
        assertTrue(combined > originalOnly)

        // 非规范写法变体同样被 normalize；重复变体不改变最大值
        assertEquals(
            combined,
            RetrievalScorer.scoreVariants(listOf("如何绑定远程知识库?", "绑定远程知识库", "绑定远程知识库 "), chunk),
            1e-12,
        )
        // 文档名同样生效
        assertEquals(
            RetrievalScorer.score("绑定远程知识库", chunk, "远程知识库连接指南"),
            RetrievalScorer.scoreVariants(listOf("绑定远程知识库"), chunk, "远程知识库连接指南"),
            1e-12,
        )
    }

    @Test
    fun tokenWeightsFollowTuningAndTextIsNormalized() {
        // 全角/大写查询命中半角小写正文
        assertTrue(RetrievalScorer.score("ＤＩＦＹ　ＡＰＩ", "在设置页配置 Dify 的 api 地址", "") > 0.0)

        val bigramHeavy = RetrievalTuning(bigramWeight = 5.0, unigramWeight = 0.1, phraseWeight = 0.0, titleWeight = 0.0)
        val unigramHeavy = RetrievalTuning(bigramWeight = 0.1, unigramWeight = 5.0, phraseWeight = 0.0, titleWeight = 0.0)

        // 查询 = 两个 bigram + 一个拉丁词
        val q = "知识库 pocketai"
        val onlyBigrams = "远程知识库"
        val onlyUnigram = "PocketAI"
        assertTrue(
            RetrievalScorer.score(q, onlyBigrams, "", bigramHeavy) >
                RetrievalScorer.score(q, onlyBigrams, "", unigramHeavy),
        )
        assertTrue(
            RetrievalScorer.score(q, onlyUnigram, "", unigramHeavy) >
                RetrievalScorer.score(q, onlyUnigram, "", bigramHeavy),
        )
        val sat = 1.0 / (1.0 + bigramHeavy.tfSaturation)
        // bigramHeavy：命中 知识,识库 (5+5)，未命中 pocketai (0.1) → coverage = 10*sat / 10.1
        assertEquals(10.0 * sat / 10.1, RetrievalScorer.score(q, onlyBigrams, "", bigramHeavy), 1e-12)
        // unigramHeavy：命中 pocketai (5)，未命中 知识,识库 (0.1+0.1) → coverage = 5*sat / 5.2
        assertEquals(5.0 * sat / 5.2, RetrievalScorer.score(q, onlyUnigram, "", unigramHeavy), 1e-12)

        // 单汉字 token 使用 unigramWeight，双汉字 token 使用 bigramWeight
        val mixed = "库 知识" // tokens: 库（单汉字）, 知识（双汉字）
        assertEquals(listOf("库", "知识"), KnowledgeIndex.tokens(mixed))
        assertTrue(
            RetrievalScorer.score(mixed, "库", "", unigramHeavy) >
                RetrievalScorer.score(mixed, "库", "", bigramHeavy),
        )
        assertTrue(
            RetrievalScorer.score(mixed, "知识", "", bigramHeavy) >
                RetrievalScorer.score(mixed, "知识", "", unigramHeavy),
        )
        assertEquals(sat * 5.0 / 5.1, RetrievalScorer.score(mixed, "库", "", unigramHeavy), 1e-12)
        assertEquals(sat * 5.0 / 5.1, RetrievalScorer.score(mixed, "知识", "", bigramHeavy), 1e-12)

        // 自定义 tfSaturation 生效
        val saturatedLow = RetrievalTuning(tfSaturation = 0.1, phraseWeight = 0.0, titleWeight = 0.0)
        val saturatedHigh = RetrievalTuning(tfSaturation = 5.0, phraseWeight = 0.0, titleWeight = 0.0)
        val doubled = "知识库 知识库"
        assertTrue(
            RetrievalScorer.score("知识库", doubled, "", saturatedLow) >
                RetrievalScorer.score("知识库", doubled, "", saturatedHigh),
        )
    }

    // ------------------------------------------------------------ ResultFusion.fuse

    @Test
    fun fuseReturnsEmptyForEmptyOrDisabledInputs() {
        val a = hit("a", "远程知识库绑定步骤", 0.9)
        assertTrue(ResultFusion.fuse(emptyList(), 5).isEmpty())
        assertTrue(ResultFusion.fuse(listOf(RankedSource("x", 1.0, emptyList())), 5).isEmpty())
        assertTrue(
            ResultFusion.fuse(
                listOf(RankedSource("x", 0.0, listOf(a)), RankedSource("y", -1.0, listOf(a))),
                5,
            ).isEmpty(),
        )
        assertTrue(ResultFusion.fuse(listOf(RankedSource("x", 1.0, listOf(a))), 0).isEmpty())
        assertTrue(ResultFusion.fuse(listOf(RankedSource("x", Double.NaN, listOf(a))), 5).isEmpty())
        assertTrue(ResultFusion.fuse(listOf(RankedSource("x", Double.POSITIVE_INFINITY, listOf(a))), 5).isEmpty())
        assertTrue(ResultFusion.diversify(listOf(a), 0).isEmpty())
        assertTrue(ResultFusion.diversify(listOf(a), -1).isEmpty())
        assertTrue(ResultFusion.diversify(emptyList(), 3).isEmpty())
    }

    @Test
    fun singleSourceKeepsOrderAndOriginalScores() {
        val hits = listOf(
            hit("a", "远程知识库绑定步骤", 0.91),
            hit("b", "本地知识库离线检索", 0.55),
            hit("c", "模型下载与量化", 0.2),
        )
        val fused = ResultFusion.fuse(listOf(RankedSource("local", 2.0, hits)), topK = 5)
        assertEquals(hits, fused) // 顺序、对象与原始分数都不变
        assertEquals(listOf(0.91, 0.55, 0.2), fused.map { it.score })

        // 其余来源为空或权重 <= 0 时仍按单源处理
        val withInactive = ResultFusion.fuse(
            listOf(
                RankedSource("local", 2.0, hits),
                RankedSource("remote-empty", 1.0, emptyList()),
                RankedSource("off", 0.0, listOf(hit("z", "别的文本", 1.0))),
                RankedSource("neg", -3.0, listOf(hit("w", "另外的文本", 1.0))),
            ),
            topK = 5,
        )
        assertEquals(hits, withInactive)

        // 单源也遵守 topK（关闭多样性以隔离截断行为）
        val truncated = ResultFusion.fuse(
            listOf(RankedSource("local", 1.0, hits)),
            topK = 2,
            tuning = RetrievalTuning(enableDiversity = false),
        )
        assertEquals(hits.take(2), truncated)
    }

    @Test
    fun multiSourceRrfUsesWeightedRanksAndNormalizesToOne() {
        val srcA = RankedSource(
            "local",
            1.0,
            listOf(hit("a1", "远程知识库绑定步骤", 10.0), hit("a2", "本地知识库离线检索", 8.0)),
        )
        val srcB = RankedSource(
            "remote",
            2.0,
            listOf(hit("b1", "文档切片默认按五百字切分", 0.9), hit("b2", "模型下载与量化版本", 0.1)),
        )
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val fused = ResultFusion.fuse(listOf(srcA, srcB), topK = 10, tuning = tuning)
        // RRF：b1=2/61, b2=2/62, a1=1/61, a2=1/62 → 归一化后排序 b1, b2, a1, a2
        assertEquals(listOf("b1", "b2", "a1", "a2"), fused.map { it.documentId })
        val maxRrf = 2.0 / 61.0
        assertEquals(1.0, fused[0].score, 1e-12)
        assertEquals((2.0 / 62.0) / maxRrf, fused[1].score, 1e-12)
        assertEquals((1.0 / 61.0) / maxRrf, fused[2].score, 1e-12)
        assertEquals((1.0 / 62.0) / maxRrf, fused[3].score, 1e-12)
        assertTrue(fused.all { it.score in 0.0..1.0 })

        // 代表 hit 除 score 外的字段保持不变
        val top = fused[0]
        assertEquals("b1", top.documentId)
        assertEquals("base", top.baseId)
        assertEquals("知识库", top.baseName)
        assertEquals("文档-b1", top.documentName)
        assertEquals(0, top.chunkIndex)
        assertEquals("文档切片默认按五百字切分", top.text)

        // 原始分数尺度（10.0 对 0.9）不参与 RRF：交换原始分数不影响名次
        val swapped = ResultFusion.fuse(
            listOf(
                srcA.copy(hits = listOf(hit("a1", "远程知识库绑定步骤", 0.001), hit("a2", "本地知识库离线检索", 0.002))),
                srcB.copy(hits = listOf(hit("b1", "文档切片默认按五百字切分", 1000.0), hit("b2", "模型下载与量化版本", 2000.0))),
            ),
            topK = 10,
            tuning = tuning,
        )
        assertEquals(fused.map { it.documentId }, swapped.map { it.documentId })

        // rrfK 越小，名次差距越大（第二名/第一名比值更小）
        val smallK = ResultFusion.fuse(
            listOf(srcA, srcB),
            topK = 10,
            tuning = RetrievalTuning(rrfK = 1, enableDiversity = false),
        )
        assertEquals(listOf("b1", "b2", "a1", "a2"), smallK.map { it.documentId })
        assertEquals(2.0 / 3.0, smallK[1].score, 1e-12)
        val ratioDefault = fused[1].score / fused[0].score
        val ratioSmall = smallK[1].score / smallK[0].score
        assertTrue(ratioSmall < ratioDefault)
    }

    @Test
    fun sourceWeightsScaleRrfAndNonPositiveAreIgnored() {
        val local = RankedSource("local", 1.0, listOf(hit("l", "远程知识库绑定步骤", 0.9)))
        val remote = RankedSource("remote", 0.5, listOf(hit("r", "文档切片默认按五百字切分", 0.95)))
        val disabled = RankedSource("off", 0.0, listOf(hit("x", "模型下载与量化版本", 1.0)))
        val negative = RankedSource("neg", -2.0, listOf(hit("y", "完全无关的文本", 1.0)))
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val fused = ResultFusion.fuse(listOf(local, remote, disabled, negative), topK = 10, tuning)
        assertEquals(listOf("l", "r"), fused.map { it.documentId })
        assertEquals(1.0, fused[0].score, 1e-12)
        assertEquals(0.5, fused[1].score, 1e-12) // (0.5/61) / (1.0/61)

        // 只有 1 个有效来源时走单源路径：保留原始分数而不是 RRF
        val single = ResultFusion.fuse(listOf(local, disabled, negative), topK = 10, tuning)
        assertEquals(listOf("l"), single.map { it.documentId })
        assertEquals(listOf(0.9), single.map { it.score })
    }

    @Test
    fun duplicateContentIsMergedWithAccumulatedRrfAndHighestScoringRepresentative() {
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val srcA = RankedSource(
            "local",
            1.0,
            listOf(
                hit("x-local", "远程知识库绑定步骤", 1.0),
                hit("y-local", "文档切片默认按五百字切分", 0.5),
            ),
        )
        val srcB = RankedSource(
            "remote",
            1.0,
            listOf(
                hit("y-remote", "文档切片默认按五百字切分！", 0.6),
                hit("x-remote", "远程知识库绑定步骤。", 0.9),
            ),
        )
        val fused = ResultFusion.fuse(listOf(srcA, srcB), topK = 10, tuning)
        assertEquals(2, fused.size)
        // X 簇：x-local(rank1) + x-remote(rank2)；Y 簇：y-local(rank2) + y-remote(rank1) → 两者 RRF 相同
        // （1/61 + 1/62 与 1/62 + 1/61），归一化后同为 1.0；稳定排序让先出现的 X 簇在前
        assertEquals(listOf("x-local", "y-remote"), fused.map { it.documentId })
        assertEquals(1.0, fused[0].score, 1e-12)
        assertEquals(1.0, fused[1].score, 1e-12)
        // 代表 hit：X 簇取单条原始分最高的 x-local(1.0 > 0.9)，Y 簇取 y-remote(0.6 > 0.5)
        assertEquals("远程知识库绑定步骤", fused[0].text)
        assertEquals("文档切片默认按五百字切分！", fused[1].text)
    }

    @Test
    fun singleClusterNormalizesToItsAccumulatedRrfWithBestRepresentative() {
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val srcA = RankedSource("local", 2.0, listOf(hit("p", "远程知识库绑定步骤", 0.3)))
        val srcB = RankedSource("remote", 1.0, listOf(hit("q", "远程知识库绑定步骤！", 0.8)))
        val fused = ResultFusion.fuse(listOf(srcA, srcB), topK = 10, tuning)
        assertEquals(1, fused.size)
        // 代表 hit 取簇内原始单条分数最高者（q: 0.8 > p: 0.3）；唯一簇的 RRF 归一化为 1.0
        assertEquals("q", fused[0].documentId)
        assertEquals(1.0, fused[0].score, 1e-12)
    }

    @Test
    fun dedupeMergesByNormalizedPrefix160() {
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val base = "PocketAI 远程知识库检索会把查询文本发送给远程服务并返回最相关的片段。".repeat(5)
        val variant = base + "补充说明：此段落追加了额外内容用于测试。"
        val a = RankedSource("a", 1.0, listOf(hit("a1", base, 0.4)))
        val b = RankedSource("b", 1.0, listOf(hit("b1", variant, 0.7)))
        val merged = ResultFusion.fuse(listOf(a, b), topK = 10, tuning)
        assertEquals(1, merged.size)
        assertEquals("b1", merged[0].documentId) // 代表：单条分数 0.7 > 0.4
        assertEquals(1.0, merged[0].score, 1e-12)
        assertEquals(variant, merged[0].text)
    }

    @Test
    fun dedupeMergesByHighTokenJaccardOnly() {
        val tuning = RetrievalTuning(rrfK = 60, enableDiversity = false)
        val j1 = "远程知识库绑定步骤说明" // 10 个 token
        val j2 = "远程知识库绑定步骤说明 FAQ" // 10 个汉字 bigram + faq = 11 个 token
        assertEquals(10, KnowledgeIndex.tokens(QueryRewriter.normalize(j1)).size)
        assertEquals(11, KnowledgeIndex.tokens(QueryRewriter.normalize(j2)).size)
        // 前 160 字符（去标点空白）不同，Jaccard = 10/11 ≈ 0.909 >= 0.9 → 合并
        val fa = RankedSource("a", 1.0, listOf(hit("j1", j1, 0.5)))
        val fb = RankedSource("b", 1.0, listOf(hit("j2", j2, 0.6)))
        val merged = ResultFusion.fuse(listOf(fa, fb), topK = 10, tuning)
        assertEquals(1, merged.size)
        assertEquals("j2", merged[0].documentId)

        // Jaccard 只有 10/15 ≈ 0.667 < 0.9 → 不合并
        val c1 = RankedSource("a", 1.0, listOf(hit("k1", "远程知识库绑定步骤说明", 0.5)))
        val c2 = RankedSource("b", 1.0, listOf(hit("k2", "远程知识库绑定步骤说明 FAQ 与常见问题", 0.6)))
        val separate = ResultFusion.fuse(listOf(c1, c2), topK = 10, tuning)
        assertEquals(2, separate.size)
    }

    // ------------------------------------------------------------ ResultFusion.diversify

    @Test
    fun diversifyKeepsOrderWhenDisabledOrWithinTopK() {
        val hits = listOf(
            hit("a1", "远程知识库绑定步骤", 0.9),
            hit("a2", "远程知识库绑定步骤", 0.8), // 与 a1 重复
            hit("b", "文档切片默认按五百字切分", 0.7),
        )
        val disabled = ResultFusion.diversify(hits, topK = 2, tuning = RetrievalTuning(enableDiversity = false))
        assertEquals(listOf("a1", "a2"), disabled.map { it.documentId })
        assertEquals(listOf(0.9, 0.8), disabled.map { it.score })
        // hits.size <= topK 时原样返回
        assertEquals(hits, ResultFusion.diversify(hits, topK = 3))
        assertEquals(hits, ResultFusion.diversify(hits, topK = 10))
        assertTrue(ResultFusion.diversify(emptyList(), topK = 5).isEmpty())
        assertTrue(ResultFusion.diversify(hits, topK = 0).isEmpty())
    }

    @Test
    fun mmrPenalizesDuplicatesAndKeepsScoresUnchanged() {
        val hits = listOf(
            hit("a1", "远程知识库绑定步骤", 1.0),
            hit("a2", "远程知识库绑定步骤", 0.95), // 与 a1 完全重复
            hit("b", "文档切片默认按五百字切分", 0.8),
            hit("c", "模型下载与量化版本", 0.7),
            hit("d", "隐私与权限说明", 0.6),
        )
        val tuning = RetrievalTuning(diversityLambda = 0.5)
        val diversified = ResultFusion.diversify(hits, topK = 2, tuning)
        // 第 1 轮选 a1；第 2 轮：a2 = 0.5*0.95 - 0.5*1.0 = -0.025，b = 0.5*0.8 - 0 = 0.4 → 选 b
        assertEquals(listOf("a1", "b"), diversified.map { it.documentId })
        assertTrue(diversified[0] === hits[0])
        assertTrue(diversified[1] === hits[2])
        assertEquals(1.0, diversified[0].score, 0.0)
        assertEquals(0.8, diversified[1].score, 0.0)

        // 关闭多样性时前 2 条都是重复内容
        val plain = ResultFusion.diversify(hits, topK = 2, tuning = RetrievalTuning(enableDiversity = false))
        assertEquals(listOf("a1", "a2"), plain.map { it.documentId })
        val diversifiedDuplicateShare = diversified.count { it.text == "远程知识库绑定步骤" } / diversified.size.toDouble()
        val plainDuplicateShare = plain.count { it.text == "远程知识库绑定步骤" } / plain.size.toDouble()
        assertEquals(0.5, diversifiedDuplicateShare, 0.0) // [a1, b]：2 条里 1 条来自重复簇
        assertEquals(1.0, plainDuplicateShare, 0.0) // [a1, a2]：全是重复内容
        assertTrue(diversifiedDuplicateShare < plainDuplicateShare)
    }

    @Test
    fun defaultLambdaPrefersDistinctChunkWhenScoresAreClose() {
        val hits = listOf(
            hit("a1", "远程知识库绑定步骤", 1.0),
            hit("a2", "远程知识库绑定步骤", 0.8),
            hit("b", "文档切片默认按五百字切分", 0.7),
        )
        // 默认 λ=0.90：a2 = 0.9*0.8 - 0.1*1.0 = 0.62；b = 0.9*0.7 = 0.63 → 选 b
        val diversified = ResultFusion.diversify(hits, topK = 2)
        assertEquals(listOf("a1", "b"), diversified.map { it.documentId })
    }

    @Test
    fun lambdaOneIsEquivalentToStableScoreDescending() {
        val hits = listOf(
            hit("low", "文档切片默认按五百字切分", 0.2),
            hit("high", "远程知识库绑定步骤", 0.9),
            hit("mid1", "模型下载与量化版本", 0.5),
            hit("mid2", "隐私与权限说明", 0.5),
            hit("dup", "远程知识库绑定步骤", 0.8), // 与 high 重复，但 λ=1 不惩罚
        )
        val tuning = RetrievalTuning(diversityLambda = 1.0)
        val diversified = ResultFusion.diversify(hits, topK = 4, tuning)
        assertEquals(listOf("high", "dup", "mid1", "mid2"), diversified.map { it.documentId })
        assertEquals(listOf(0.9, 0.8, 0.5, 0.5), diversified.map { it.score })
    }

    @Test
    fun diversifyIsDeterministicWithTies() {
        val hits = listOf(
            hit("x", "文档切片默认按五百字切分", 0.5),
            hit("y", "模型下载与量化版本", 0.5),
            hit("z", "隐私与权限说明", 0.5),
            hit("w", "离线对话需要联网", 0.5),
            hit("v", "应用权限与隐私保护", 0.5),
        )
        val tuning = RetrievalTuning(diversityLambda = 0.5)
        // 全部 0.5 分并列，且前几条 token 集合互不高度重叠 → MMR 并列时保持原顺序
        assertEquals(listOf("x", "y", "z"), ResultFusion.diversify(hits, 3, tuning).map { it.documentId })
        // 重复调用结果一致
        assertEquals(
            ResultFusion.diversify(hits, 3, tuning),
            ResultFusion.diversify(hits, 3, tuning),
        )
    }

    @Test
    fun fuseAppliesDiversityAfterNormalizationAndRespectsTopK() {
        val srcA = RankedSource(
            "a",
            1.0,
            listOf(hit("a1", "远程知识库绑定步骤", 0.9), hit("a2", "本地知识库离线检索", 0.8)),
        )
        val srcB = RankedSource(
            "b",
            1.0,
            listOf(hit("b1", "文档切片默认按五百字切分", 0.7), hit("b2", "模型下载与量化版本", 0.6)),
        )
        val tuning = RetrievalTuning(rrfK = 60, diversityLambda = 1.0) // λ=1 只看归一化 RRF
        val fused = ResultFusion.fuse(listOf(srcA, srcB), topK = 2, tuning)
        assertEquals(listOf("a1", "b1"), fused.map { it.documentId })
        assertEquals(listOf(1.0, 1.0), fused.map { it.score }) // 两个来源的 rank1 权重相同

        // topK 限制
        assertEquals(1, ResultFusion.fuse(listOf(srcA, srcB), topK = 1, tuning).size)
        assertEquals(4, ResultFusion.fuse(listOf(srcA, srcB), topK = 10, tuning).size)
    }
}
