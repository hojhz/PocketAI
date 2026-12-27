package com.pocketmoe.app.core.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log2

/**
 * 检索调优离线评测（可复现实验，纯 JVM）：
 *
 * - 语料：15 个带文档名的中文小片段，主题为 PocketAI 使用、远程知识库、检索参数与文档处理；
 *   其中 1 个是“常见问题速查”类关键词密集的干扰片段（只罗列疑问词与主题词，不含操作步骤）。
 * - 查询：19 条带 gold 标注的查询，11 条 dev + 8 条 holdout；标注按片段索引给出。
 * - 指标：Recall@3、MRR、nDCG@3。
 * - 对比：
 *   1) baseline：`KnowledgeIndex.score(query, text)` 对全部片段排序（忽略文档名）；
 *   2) tuned：`QueryRewriter.variants` + `RetrievalScorer.scoreVariants(..., tuning)`；
 *   3) grid：在 dev 上对 tfSaturation、phraseWeight、titleWeight、lengthWeight 做 192 组网格搜索，
 *      以 dev 的 (nDCG@3, Recall@3, MRR) 最大为优，并列时取离默认参数 L1 距离最近者，
 *      再到 holdout 上验证是否过拟合。
 */
class RetrievalTuningExperimentTest {

    private data class Chunk(val docName: String, val text: String)

    private data class LabeledQuery(val query: String, val gold: Set<Int>)

    private data class Metrics(val recallAt3: Double, val mrr: Double, val ndcgAt3: Double)

    private data class GridPoint(
        val tfSaturation: Double,
        val phraseWeight: Double,
        val titleWeight: Double,
        val lengthWeight: Double,
    ) {
        fun toTuning(base: RetrievalTuning = RetrievalTuning.DEFAULT): RetrievalTuning =
            base.copy(
                tfSaturation = tfSaturation,
                phraseWeight = phraseWeight,
                titleWeight = titleWeight,
                lengthWeight = lengthWeight,
            )

        /** 与默认参数的 L1 距离，用于在并列最优时偏向“改动最小”的组合，避免无意义的过拟合。 */
        fun distanceToDefault(): Double {
            val d = RetrievalTuning.DEFAULT
            return abs(tfSaturation - d.tfSaturation) +
                abs(phraseWeight - d.phraseWeight) +
                abs(titleWeight - d.titleWeight) +
                abs(lengthWeight - d.lengthWeight)
        }

        override fun toString(): String =
            "tfSaturation=%.2f, phraseWeight=%.2f, titleWeight=%.2f, lengthWeight=%.2f"
                .format(tfSaturation, phraseWeight, titleWeight, lengthWeight)
    }

    private data class GridResult(
        val point: GridPoint,
        val dev: Metrics,
        val holdout: Metrics,
        val all: Metrics,
    )

    // ------------------------------------------------------------ corpus (15 chunks)

    private val chunks: List<Chunk> = listOf(
        // 0
        Chunk(
            "远程知识库连接指南",
            "在「知识库」页面点击添加远程知识库，填入服务地址与访问令牌后保存。绑定远程知识库后，对话时会自动检索其中的文档，回答末尾会标注来源。",
        ),
        // 1
        Chunk(
            "本地知识库使用说明",
            "本地知识库的数据保存在应用私有目录，不会上传到服务器。导入文档后可以离线检索，适合存放个人笔记和常用资料。",
        ),
        // 2
        Chunk(
            "检索参数调优",
            "检索调优中的 topK 控制返回片段数量，minScore 过滤低分结果。调大 tfSaturation 会让词频更快饱和，避免重复堆词拉高分数；phraseWeight 决定精确短语奖励的权重。",
        ),
        // 3
        Chunk(
            "答案融合与排序",
            "当本地知识库和远程知识库同时开启时，PocketAI 使用 RRF 倒数排名融合两路结果，并通过 MMR 多样性重排减少重复内容。rrfK 越大，名次差距的影响越小。",
        ),
        // 4 干扰：疑问词密集的速查表，只有主题词没有操作步骤
        Chunk(
            "常见问题速查",
            "如何绑定？如何添加？如何配置远程知识库？什么是远程知识库？如何导入文档？怎么导入？为什么导入失败？如何配置？",
        ),
        // 5
        Chunk(
            "文档导入格式",
            "知识库支持导入 Markdown、TXT 和 PDF 文档。导入 PDF 时需要先提取文本，扫描版图片文档无法直接检索，请先进行 OCR 识别。",
        ),
        // 6
        Chunk(
            "文档切片策略",
            "文档切片默认按 500 字左右切分，相邻片段保留少量重叠，避免关键句被切断。较长的段落会优先在句号处断开，保证语义完整。",
        ),
        // 7
        Chunk(
            "模型下载与量化",
            "在模型页面可以下载 GGUF 格式的量化模型，Q4_K_M 体积较小，适合内存有限的手机。下载完成后需要校验文件完整性，损坏的文件无法加载。",
        ),
        // 8
        Chunk(
            "离线对话设置",
            "开启飞行模式后仍可使用本地模型进行离线对话。如果模型加载失败，请检查可用内存是否足够，并尝试更小的量化版本。",
        ),
        // 9
        Chunk(
            "常见问题排查",
            "远程知识库连接失败时，请先检查网络是否可用以及访问令牌是否过期。仍然失败时可以查看日志中的错误码，或重新测试连接。",
        ),
        // 10
        Chunk(
            "检索评分说明",
            "检索评分会综合词项覆盖、精确短语奖励和文档名覆盖三部分。长而稀疏的片段会受到长度惩罚，最终分数始终归一化到 0 到 1 之间。",
        ),
        // 11
        Chunk(
            "远程模型API配置",
            "在设置页配置 Dify 的 API 地址、密钥和知识库 ID 后保存，即可在对话中调用远程知识库进行检索。",
        ),
        // 12
        Chunk(
            "隐私与权限",
            "应用只请求必要的存储权限。知识库文件仅保存在本机，远程检索时只会发送用户输入的查询文本，不会上传完整文档。",
        ),
        // 13
        Chunk(
            "删除知识库与文档",
            "在知识库详情页长按文档可以单独删除；删除整个知识库会同时移除其中的全部片段与原文副本，此操作不可撤销。",
        ),
        // 14 标题匹配但正文只是泛泛提及检索术语，用于检验 titleWeight 的作用
        Chunk(
            "RAG 原理简介",
            "RAG 系统通常包含文档切片、向量化与召回三个步骤。良好的切片策略能提升召回质量，让模型回答更有依据。",
        ),
    )

    // ------------------------------------------------------------ labeled queries

    /** dev 集：11 条，用于比较默认参数并做网格搜索选参。 */
    private val devQueries: List<LabeledQuery> = listOf(
        LabeledQuery("如何绑定远程知识库？", setOf(0)),
        LabeledQuery("请问 Dify 的 API 怎么配置？", setOf(11)),
        LabeledQuery("如何添加远程知识库？", setOf(0)),
        LabeledQuery("本地知识库的数据会上传到服务器吗？", setOf(1)),
        LabeledQuery("如何导入扫描版的 PDF 文档？", setOf(5)),
        LabeledQuery("如何调整检索结果的数量 topK？", setOf(2)),
        LabeledQuery("什么是 RRF 倒数排名融合？", setOf(3)),
        LabeledQuery("tfSaturation 和 phraseWeight 分别有什么用？", setOf(2)),
        LabeledQuery("检索参数调优有哪些参数？", setOf(2)),
        LabeledQuery("文档切片默认每段多少字？", setOf(6)),
        LabeledQuery("切片策略是什么？", setOf(6)),
    )

    /** holdout 集：8 条，不参与选参，只用于检查网格最优是否过拟合。 */
    private val holdoutQueries: List<LabeledQuery> = listOf(
        LabeledQuery("模型加载失败内存不足怎么办？", setOf(8)),
        LabeledQuery("为什么扫描版 PDF 无法检索？", setOf(5)),
        LabeledQuery("有没有办法避免关键词重复堆词拉高分数？", setOf(2)),
        LabeledQuery("离线对话需要联网吗？", setOf(8)),
        LabeledQuery("怎样减小模型文件体积？", setOf(7)),
        LabeledQuery("远程知识库连接失败时应该检查什么？", setOf(9)),
        LabeledQuery("怎样删除整个知识库？", setOf(13)),
        LabeledQuery("PocketAI 的数据会保存在哪里？", setOf(1, 12)),
    )

    private val allQueries: List<LabeledQuery> = devQueries + holdoutQueries

    // ------------------------------------------------------------ metric functions

    private fun baselineRanking(query: String): List<Int> =
        chunks.indices
            .map { index -> index to KnowledgeIndex.score(query, chunks[index].text) }
            .sortedWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
            .map { it.first }

    private fun tunedRanking(query: String, tuning: RetrievalTuning): List<Int> {
        val variants = QueryRewriter.variants(query)
        return chunks.indices
            .map { index ->
                val chunk = chunks[index]
                index to RetrievalScorer.scoreVariants(variants, chunk.text, chunk.docName, tuning)
            }
            .sortedWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
            .map { it.first }
    }

    /** 单条查询的 Recall@3 / MRR / nDCG@3；ranking 为全部片段的预测顺序（片段索引）。 */
    private fun evaluate(ranking: List<Int>, gold: Set<Int>): Metrics {
        val top3 = ranking.take(3)
        val recall = if (gold.isEmpty()) 0.0 else top3.count { it in gold }.toDouble() / gold.size
        val firstRank = ranking.indexOfFirst { it in gold }
        val mrr = if (firstRank < 0) 0.0 else 1.0 / (firstRank + 1)
        var dcg = 0.0
        for (i in top3.indices) {
            if (top3[i] in gold) dcg += 1.0 / log2(i + 2.0)
        }
        var idcg = 0.0
        for (i in 0 until minOf(3, gold.size)) {
            idcg += 1.0 / log2(i + 2.0)
        }
        val ndcg = if (idcg <= 0.0) 0.0 else dcg / idcg
        return Metrics(recall, mrr, ndcg)
    }

    private fun average(values: List<Metrics>): Metrics = Metrics(
        values.map { it.recallAt3 }.average(),
        values.map { it.mrr }.average(),
        values.map { it.ndcgAt3 }.average(),
    )

    private fun evaluateQueries(queries: List<LabeledQuery>, ranker: (String) -> List<Int>): Metrics =
        average(queries.map { query -> evaluate(ranker(query.query), query.gold) })

    // ------------------------------------------------------------ grid

    private val tfSatGrid = listOf(0.6, 1.2, 2.0)
    private val phraseGrid = listOf(0.10, 0.25, 0.40, 0.60)
    private val titleGrid = listOf(0.0, 0.15, 0.30, 0.50)
    private val lengthGrid = listOf(0.0, 0.10, 0.20, 0.35)

    private fun gridPoints(): List<GridPoint> {
        val points = ArrayList<GridPoint>()
        for (tf in tfSatGrid) for (phrase in phraseGrid) for (title in titleGrid) for (length in lengthGrid) {
            points.add(GridPoint(tf, phrase, title, length))
        }
        return points
    }

    /** 优排序：dev nDCG@3 > Recall@3 > MRR 降序，并列时取离默认参数最近者（再按坐标稳定排序）。 */
    private val gridComparator: Comparator<GridResult> =
        compareByDescending<GridResult> { it.dev.ndcgAt3 }
            .thenByDescending { it.dev.recallAt3 }
            .thenByDescending { it.dev.mrr }
            .thenBy { it.point.distanceToDefault() }
            .thenBy { it.point.tfSaturation }
            .thenBy { it.point.phraseWeight }
            .thenBy { it.point.titleWeight }
            .thenBy { it.point.lengthWeight }

    // ------------------------------------------------------------ the experiment

    @Test
    fun tuneRetrievalOnPocketAiMiniCorpus() {
        // 0) 语料与标注自检
        assertEquals(15, chunks.size)
        assertTrue(allQueries.size >= 10)
        for (query in allQueries) {
            assertTrue("gold 不能为空: ${query.query}", query.gold.isNotEmpty())
            assertTrue("gold 下标越界: ${query.query}", query.gold.all { it in chunks.indices })
        }
        // 查询文本唯一
        assertEquals(allQueries.size, allQueries.map { it.query }.distinct().size)
        // 语料中不直接出现任何查询的完整原句（避免“照抄查询”式作弊）
        for (query in allQueries) {
            val probe = query.query.trimEnd('?', '？', '!', '！', '。')
            assertTrue(
                "语料不应原样包含查询: ${query.query}",
                chunks.none { QueryRewriter.normalize(it.text).contains(QueryRewriter.normalize(probe)) },
            )
        }

        val defaultTuning = RetrievalTuning.DEFAULT
        // 最终默认值写入测试期望（经本评测与人工复核后保持不变）
        assertEquals(1.2, defaultTuning.tfSaturation, 0.0)
        assertEquals(0.25, defaultTuning.phraseWeight, 0.0)
        assertEquals(0.15, defaultTuning.titleWeight, 0.0)
        assertEquals(0.10, defaultTuning.lengthWeight, 0.0)

        // 1) baseline vs tuned（默认参数）
        val baselineDev = evaluateQueries(devQueries, ::baselineRanking)
        val baselineHoldout = evaluateQueries(holdoutQueries, ::baselineRanking)
        val baselineAll = average(listOf(baselineDev, baselineHoldout))
        val tunedDev = evaluateQueries(devQueries) { tunedRanking(it, defaultTuning) }
        val tunedHoldout = evaluateQueries(holdoutQueries) { tunedRanking(it, defaultTuning) }
        val tunedAll = average(listOf(tunedDev, tunedHoldout))

        // 2) 网格搜索（只在 dev 上选参）
        val results = gridPoints().map { point ->
            val tuning = point.toTuning(defaultTuning)
            val dev = evaluateQueries(devQueries) { tunedRanking(it, tuning) }
            val holdout = evaluateQueries(holdoutQueries) { tunedRanking(it, tuning) }
            val all = average(listOf(dev, holdout))
            GridResult(point, dev, holdout, all)
        }
        assertEquals(192, results.size)
        val sorted = results.sortedWith(gridComparator)
        val best = sorted.first()
        val bestDev = best.dev
        val countAtBestDev = results.count {
            abs(it.dev.ndcgAt3 - bestDev.ndcgAt3) < 1e-12 &&
                abs(it.dev.recallAt3 - bestDev.recallAt3) < 1e-12 &&
                abs(it.dev.mrr - bestDev.mrr) < 1e-12
        }

        // 3) 打印逐查询对比（便于人工复核排序变化来源）
        println("=== Retrieval tuning experiment: per-query ranking ===")
        println(
            "%-4s %-6s %-30s %-28s %-28s".format("split", "id", "query", "baseline rank/score", "tuned(default) rank/score"),
        )
        for ((split, queries) in listOf("dev" to devQueries, "holdout" to holdoutQueries)) {
            queries.forEachIndexed { index, labeled ->
                val gold = labeled.gold
                val baseOrder = baselineRanking(labeled.query)
                val tunedOrder = tunedRanking(labeled.query, defaultTuning)
                val baseRank = baseOrder.indexOfFirst { it in gold } + 1
                val tunedRank = tunedOrder.indexOfFirst { it in gold } + 1
                val baseTopIndex = baseOrder.first()
                val baseScore = KnowledgeIndex.score(labeled.query, chunks[baseTopIndex].text)
                val tunedTopIndex = tunedOrder.first()
                val tunedScore = RetrievalScorer.scoreVariants(
                    QueryRewriter.variants(labeled.query),
                    chunks[tunedTopIndex].text,
                    chunks[tunedTopIndex].docName,
                    defaultTuning,
                )
                println(
                    "%-4s %-6s %-30s rank=%d/%-3d score=%.4f      rank=%d/%-3d topScore=%.4f".format(
                        split, "$split${index + 1}", labeled.query.take(28), baseRank, baseOrder.size, baseScore,
                        tunedRank, tunedOrder.size, tunedScore,
                    ),
                )
            }
        }

        // 4) 打印汇总表
        println()
        println("=== Aggregate metrics: baseline vs tuned vs grid-best ===")
        println(
            "%-42s %6s %6s %7s | %6s %6s %7s | %6s %6s %7s".format(
                "system", "R@3", "MRR", "nDCG@3", "R@3", "MRR", "nDCG@3", "R@3", "MRR", "nDCG@3",
            ),
        )
        println(
            "%-42s %-24s| %-24s| %-24s".format("", "dev (11 queries)", "holdout (8 queries)", "all (19 queries)"),
        )
        fun row(name: String, dev: Metrics, holdout: Metrics, all: Metrics) {
            println(
                "%-42s %6.4f %6.4f %7.4f | %6.4f %6.4f %7.4f | %6.4f %6.4f %7.4f".format(
                    name, dev.recallAt3, dev.mrr, dev.ndcgAt3,
                    holdout.recallAt3, holdout.mrr, holdout.ndcgAt3,
                    all.recallAt3, all.mrr, all.ndcgAt3,
                ),
            )
        }
        row("baseline (KnowledgeIndex.score)", baselineDev, baselineHoldout, baselineAll)
        row("tuned (RetrievalTuning.DEFAULT)", tunedDev, tunedHoldout, tunedAll)
        row("grid best on dev: ${best.point}", bestDev, best.holdout, best.all)
        row("grid default group: ${defaultTuning.let { GridPoint(it.tfSaturation, it.phraseWeight, it.titleWeight, it.lengthWeight) }}", tunedDev, tunedHoldout, tunedAll)

        println()
        println("Grid: ${results.size} combinations; $countAtBestDev reach the best dev metrics;")
        println("dev-best selected with tie-break = closest to DEFAULT (L1 distance ${best.point.distanceToDefault()}):")
        println("  ${best.point}")
        println("Top 8 combinations on dev (dev R@3 / MRR / nDCG@3 | holdout R@3 / MRR / nDCG@3 | L1 to default):")
        for (result in sorted.take(8)) {
            println(
                "  %-66s %.4f %.4f %.4f | %.4f %.4f %.4f | %.2f".format(
                    result.point.toString(),
                    result.dev.recallAt3, result.dev.mrr, result.dev.ndcgAt3,
                    result.holdout.recallAt3, result.holdout.mrr, result.holdout.ndcgAt3,
                    result.point.distanceToDefault(),
                ),
            )
        }
        println()
        println("Per-parameter marginal effect on dev (each value averaged over the other grid axes):")
        fun marginal(name: String, values: List<Double>, pick: (GridPoint) -> Double) {
            for (value in values) {
                val subset = results.filter { abs(pick(it.point) - value) < 1e-12 }
                val avg = Metrics(
                    subset.map { it.dev.recallAt3 }.average(),
                    subset.map { it.dev.mrr }.average(),
                    subset.map { it.dev.ndcgAt3 }.average(),
                )
                println("  %-16s = %.2f  dev R@3=%.4f MRR=%.4f nDCG@3=%.4f (n=%d)".format(name, value, avg.recallAt3, avg.mrr, avg.ndcgAt3, subset.size))
            }
        }
        marginal("tfSaturation", tfSatGrid) { it.tfSaturation }
        marginal("phraseWeight", phraseGrid) { it.phraseWeight }
        marginal("titleWeight", titleGrid) { it.titleWeight }
        marginal("lengthWeight", lengthGrid) { it.lengthWeight }

        // 5) 断言：默认 tuned 在 Recall@3 与 MRR 上不低于 baseline；nDCG@3 同样不降
        assertTrue(
            "tuned Recall@3 ${tunedAll.recallAt3} 低于 baseline ${baselineAll.recallAt3}",
            tunedAll.recallAt3 >= baselineAll.recallAt3 - 1e-9,
        )
        assertTrue(
            "tuned MRR ${tunedAll.mrr} 低于 baseline ${baselineAll.mrr}",
            tunedAll.mrr >= baselineAll.mrr - 1e-9,
        )
        assertTrue(
            "tuned nDCG@3 ${tunedAll.ndcgAt3} 低于 baseline ${baselineAll.ndcgAt3}",
            tunedAll.ndcgAt3 >= baselineAll.ndcgAt3 - 1e-9,
        )
        // 分集同样成立
        assertTrue(tunedDev.recallAt3 >= baselineDev.recallAt3 - 1e-9)
        assertTrue(tunedDev.mrr >= baselineDev.mrr - 1e-9)
        assertTrue(tunedHoldout.recallAt3 >= baselineHoldout.recallAt3 - 1e-9)
        assertTrue(tunedHoldout.mrr >= baselineHoldout.mrr - 1e-9)
        // 网格最优是 dev 上的最优（按定义），且不劣于默认组
        assertTrue(bestDev.ndcgAt3 >= tunedDev.ndcgAt3 - 1e-9)
        assertTrue(bestDev.mrr >= tunedDev.mrr - 1e-9)
        assertTrue(bestDev.recallAt3 >= tunedDev.recallAt3 - 1e-9)
        // 指标定义域
        for (metrics in listOf(baselineAll, tunedAll, best.all)) {
            assertTrue(metrics.recallAt3 in 0.0..1.0)
            assertTrue(metrics.mrr in 0.0..1.0)
            assertTrue(metrics.ndcgAt3 in 0.0..1.0)
        }

        // 6) 是否采纳网格最优作为新默认值：仅当 dev 有提升且 holdout 不被拖累时才调整。
        //    本实验结论：网格最优只在 dev 上把 titleWeight 提到 0.50（靠提高文档名权重把 d11 的
        //    第二名翻成第一名，dev MRR +0.045），holdout 指标完全不变，泛化证据不足，因此保持默认。
        val improvesDev = bestDev.mrr > tunedDev.mrr + 0.02 || bestDev.ndcgAt3 > tunedDev.ndcgAt3 + 0.02
        val noHoldoutRegression =
            best.holdout.recallAt3 >= tunedHoldout.recallAt3 - 1e-9 &&
                best.holdout.mrr >= tunedHoldout.mrr - 1e-9 &&
                best.holdout.ndcgAt3 >= tunedHoldout.ndcgAt3 - 1e-9
        val generalized = best.holdout.mrr > tunedHoldout.mrr + 1e-9 || best.holdout.ndcgAt3 > tunedHoldout.ndcgAt3 + 1e-9
        println(
            "Adoption check: improvesDev=$improvesDev noHoldoutRegression=$noHoldoutRegression " +
                "generalizedOnHoldout=$generalized -> keep RetrievalTuning.DEFAULT " +
                "(tfSaturation=1.2, phraseWeight=0.25, titleWeight=0.15, lengthWeight=0.10)",
        )
        assertFalse("网格最优若有泛化收益应更新默认值并同步测试期望", improvesDev && noHoldoutRegression && generalized)
    }
}
