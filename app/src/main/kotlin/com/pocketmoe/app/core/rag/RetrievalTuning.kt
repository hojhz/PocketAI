package com.pocketmoe.app.core.rag

import com.pocketmoe.app.core.util.MiniJson
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 本地知识库检索调优参数（纯 Kotlin，可在 JVM 单测与本地存储中复用）。
 *
 * 所有数值字段都有安全取值范围，见 [sanitized]；[fromMap] / [decode] 对缺键、类型不符或
 * 非法数值逐字段回退到 [DEFAULT]，并把越界数值收敛到合法区间。
 *
 * @property topK 最终返回给调用方的知识块数量（1..12）
 * @property candidateMultiplier 候选池 = topK × 该倍数（1..16）
 * @property minScore 本地最终分数下限（0..1）
 * @property bigramWeight 双字中文 token 权重（0.1..5）
 * @property unigramWeight 非双字中文 token（拉丁词/数字/单汉字）权重（0.1..5）
 * @property tfSaturation 词频饱和常数 k：tf/(tf+k)（0.1..5）
 * @property phraseWeight 清洗后查询原文出现在正文的奖励权重（0..1）
 * @property titleWeight 文档名覆盖奖励权重（0..1）
 * @property lengthWeight 长度惩罚强度（0..0.5）
 * @property lengthRefChars 不超过此长度不惩罚（100..2000）
 * @property enableQueryRewrite 是否用 [QueryRewriter.variants] 扩召回
 * @property enableDiversity 是否启用 MMR 多样性重排
 * @property diversityLambda MMR 相关性权重 λ（0.5..1.0，1 等价分数降序）
 * @property rrfK RRF 常数 k（1..200）
 * @property localWeight 本地源权重（0.05..5）
 * @property remoteWeight 远程源基础权重（0.05..5）
 * @property cacheTtlMs 检索缓存 TTL 毫秒（0..300000，0 表示不缓存）
 */
data class RetrievalTuning(
    val topK: Int = 6,
    val candidateMultiplier: Int = 8,
    val minScore: Double = 0.05,
    val bigramWeight: Double = 1.0,
    val unigramWeight: Double = 2.0,
    val tfSaturation: Double = 1.2,
    val phraseWeight: Double = 0.25,
    val titleWeight: Double = 0.15,
    val lengthWeight: Double = 0.10,
    val lengthRefChars: Int = 420,
    val enableQueryRewrite: Boolean = true,
    val enableDiversity: Boolean = true,
    val diversityLambda: Double = 0.90,
    val rrfK: Int = 60,
    val localWeight: Double = 1.0,
    val remoteWeight: Double = 1.0,
    val cacheTtlMs: Long = 45000L,
) {
    /** 返回把各字段收敛到合法区间后的副本；NaN / 无穷大回退到默认值。 */
    fun sanitized(): RetrievalTuning {
        val d = RetrievalTuning()
        return copy(
            topK = topK.coerceIn(TOP_K_MIN, TOP_K_MAX),
            candidateMultiplier = candidateMultiplier.coerceIn(CANDIDATE_MULTIPLIER_MIN, CANDIDATE_MULTIPLIER_MAX),
            minScore = finiteOr(minScore, d.minScore).coerceIn(0.0, 1.0),
            bigramWeight = finiteOr(bigramWeight, d.bigramWeight).coerceIn(0.1, 5.0),
            unigramWeight = finiteOr(unigramWeight, d.unigramWeight).coerceIn(0.1, 5.0),
            tfSaturation = finiteOr(tfSaturation, d.tfSaturation).coerceIn(0.1, 5.0),
            phraseWeight = finiteOr(phraseWeight, d.phraseWeight).coerceIn(0.0, 1.0),
            titleWeight = finiteOr(titleWeight, d.titleWeight).coerceIn(0.0, 1.0),
            lengthWeight = finiteOr(lengthWeight, d.lengthWeight).coerceIn(0.0, 0.5),
            lengthRefChars = lengthRefChars.coerceIn(LENGTH_REF_MIN, LENGTH_REF_MAX),
            diversityLambda = finiteOr(diversityLambda, d.diversityLambda).coerceIn(0.5, 1.0),
            rrfK = rrfK.coerceIn(RRF_K_MIN, RRF_K_MAX),
            localWeight = finiteOr(localWeight, d.localWeight).coerceIn(0.05, 5.0),
            remoteWeight = finiteOr(remoteWeight, d.remoteWeight).coerceIn(0.05, 5.0),
            cacheTtlMs = cacheTtlMs.coerceIn(0L, CACHE_TTL_MAX_MS),
        )
    }

    /** 序列化为有序 Map（数值已 sanitize），键名与字段名一致，可直接交给 MiniJson.stringify。 */
    fun toMap(): Map<String, Any?> {
        val s = sanitized()
        return linkedMapOf(
            KEY_TOP_K to s.topK,
            KEY_CANDIDATE_MULTIPLIER to s.candidateMultiplier,
            KEY_MIN_SCORE to s.minScore,
            KEY_BIGRAM_WEIGHT to s.bigramWeight,
            KEY_UNIGRAM_WEIGHT to s.unigramWeight,
            KEY_TF_SATURATION to s.tfSaturation,
            KEY_PHRASE_WEIGHT to s.phraseWeight,
            KEY_TITLE_WEIGHT to s.titleWeight,
            KEY_LENGTH_WEIGHT to s.lengthWeight,
            KEY_LENGTH_REF_CHARS to s.lengthRefChars,
            KEY_ENABLE_QUERY_REWRITE to s.enableQueryRewrite,
            KEY_ENABLE_DIVERSITY to s.enableDiversity,
            KEY_DIVERSITY_LAMBDA to s.diversityLambda,
            KEY_RRF_K to s.rrfK,
            KEY_LOCAL_WEIGHT to s.localWeight,
            KEY_REMOTE_WEIGHT to s.remoteWeight,
            KEY_CACHE_TTL_MS to s.cacheTtlMs,
        )
    }

    /** JSON 文本（等价于 MiniJson.stringify(toMap())）。 */
    fun encode(): String = MiniJson.stringify(toMap())

    companion object {
        private const val TOP_K_MIN = 1
        private const val TOP_K_MAX = 12
        private const val CANDIDATE_MULTIPLIER_MIN = 1
        private const val CANDIDATE_MULTIPLIER_MAX = 16
        private const val LENGTH_REF_MIN = 100
        private const val LENGTH_REF_MAX = 2000
        private const val RRF_K_MIN = 1
        private const val RRF_K_MAX = 200
        private const val CACHE_TTL_MAX_MS = 300000L

        const val KEY_TOP_K = "topK"
        const val KEY_CANDIDATE_MULTIPLIER = "candidateMultiplier"
        const val KEY_MIN_SCORE = "minScore"
        const val KEY_BIGRAM_WEIGHT = "bigramWeight"
        const val KEY_UNIGRAM_WEIGHT = "unigramWeight"
        const val KEY_TF_SATURATION = "tfSaturation"
        const val KEY_PHRASE_WEIGHT = "phraseWeight"
        const val KEY_TITLE_WEIGHT = "titleWeight"
        const val KEY_LENGTH_WEIGHT = "lengthWeight"
        const val KEY_LENGTH_REF_CHARS = "lengthRefChars"
        const val KEY_ENABLE_QUERY_REWRITE = "enableQueryRewrite"
        const val KEY_ENABLE_DIVERSITY = "enableDiversity"
        const val KEY_DIVERSITY_LAMBDA = "diversityLambda"
        const val KEY_RRF_K = "rrfK"
        const val KEY_LOCAL_WEIGHT = "localWeight"
        const val KEY_REMOTE_WEIGHT = "remoteWeight"
        const val KEY_CACHE_TTL_MS = "cacheTtlMs"

        /** 默认调优参数（经 RetrievalTuningExperimentTest 离线评测验证）。 */
        val DEFAULT: RetrievalTuning = RetrievalTuning()

        /**
         * 从 Map 解析：容忍缺键、Long/Int/Double/Float/Boolean/String 形式的数字与布尔值；
         * 类型不符或非有限数值逐字段回退到 [DEFAULT]，最终结果经过 [sanitized]。
         */
        fun fromMap(map: Map<String, Any?>): RetrievalTuning {
            val d = DEFAULT
            return RetrievalTuning(
                topK = intOf(map[KEY_TOP_K], d.topK),
                candidateMultiplier = intOf(map[KEY_CANDIDATE_MULTIPLIER], d.candidateMultiplier),
                minScore = doubleOf(map[KEY_MIN_SCORE], d.minScore),
                bigramWeight = doubleOf(map[KEY_BIGRAM_WEIGHT], d.bigramWeight),
                unigramWeight = doubleOf(map[KEY_UNIGRAM_WEIGHT], d.unigramWeight),
                tfSaturation = doubleOf(map[KEY_TF_SATURATION], d.tfSaturation),
                phraseWeight = doubleOf(map[KEY_PHRASE_WEIGHT], d.phraseWeight),
                titleWeight = doubleOf(map[KEY_TITLE_WEIGHT], d.titleWeight),
                lengthWeight = doubleOf(map[KEY_LENGTH_WEIGHT], d.lengthWeight),
                lengthRefChars = intOf(map[KEY_LENGTH_REF_CHARS], d.lengthRefChars),
                enableQueryRewrite = booleanOf(map[KEY_ENABLE_QUERY_REWRITE], d.enableQueryRewrite),
                enableDiversity = booleanOf(map[KEY_ENABLE_DIVERSITY], d.enableDiversity),
                diversityLambda = doubleOf(map[KEY_DIVERSITY_LAMBDA], d.diversityLambda),
                rrfK = intOf(map[KEY_RRF_K], d.rrfK),
                localWeight = doubleOf(map[KEY_LOCAL_WEIGHT], d.localWeight),
                remoteWeight = doubleOf(map[KEY_REMOTE_WEIGHT], d.remoteWeight),
                cacheTtlMs = longOf(map[KEY_CACHE_TTL_MS], d.cacheTtlMs),
            ).sanitized()
        }

        /** 从 JSON 文本解析；null / 空串 / 非法 JSON / 非对象 一律返回 [DEFAULT]。 */
        fun decode(json: String?): RetrievalTuning {
            if (json.isNullOrBlank()) return DEFAULT
            return try {
                val parsed = MiniJson.parse(json)
                if (parsed is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    fromMap(parsed as Map<String, Any?>)
                } else {
                    DEFAULT
                }
            } catch (_: Throwable) {
                DEFAULT
            }
        }

        private fun finiteOr(value: Double, fallback: Double): Double =
            if (value.isFinite()) value else fallback

        private fun doubleOf(raw: Any?, fallback: Double): Double = when (raw) {
            null -> fallback
            is Boolean -> fallback
            is Number -> finiteOr(raw.toDouble(), fallback)
            is String -> {
                val parsed = raw.trim().toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) parsed else fallback
            }
            else -> fallback
        }

        private fun intOf(raw: Any?, fallback: Int): Int = when (raw) {
            null -> fallback
            is Boolean -> fallback
            is Byte -> raw.toInt()
            is Short -> raw.toInt()
            is Int -> raw
            is Long -> when {
                raw > Int.MAX_VALUE -> Int.MAX_VALUE
                raw < Int.MIN_VALUE -> Int.MIN_VALUE
                else -> raw.toInt()
            }
            is Float -> if (raw.isFinite()) raw.roundToInt() else fallback
            is Double -> if (raw.isFinite()) raw.roundToInt() else fallback
            is String -> {
                val text = raw.trim()
                val asInt = text.toIntOrNull()
                if (asInt != null) {
                    asInt
                } else {
                    val asDouble = text.toDoubleOrNull()
                    if (asDouble != null && asDouble.isFinite()) asDouble.roundToInt() else fallback
                }
            }
            else -> fallback
        }

        private fun longOf(raw: Any?, fallback: Long): Long = when (raw) {
            null -> fallback
            is Boolean -> fallback
            is Byte -> raw.toLong()
            is Short -> raw.toLong()
            is Int -> raw.toLong()
            is Long -> raw
            is Float -> if (raw.isFinite()) raw.toDouble().toLong() else fallback
            is Double -> if (raw.isFinite()) raw.toLong() else fallback
            is String -> {
                val text = raw.trim()
                val asLong = text.toLongOrNull()
                if (asLong != null) {
                    asLong
                } else {
                    val asDouble = text.toDoubleOrNull()
                    if (asDouble != null && asDouble.isFinite()) asDouble.toLong() else fallback
                }
            }
            else -> fallback
        }

        private fun booleanOf(raw: Any?, fallback: Boolean): Boolean = when (raw) {
            null -> fallback
            is Boolean -> raw
            is String -> when (raw.trim().lowercase(Locale.ROOT)) {
                "true", "1" -> true
                "false", "0" -> false
                else -> fallback
            }
            is Number -> {
                val value = raw.toDouble()
                when {
                    value == 1.0 -> true
                    value == 0.0 -> false
                    else -> fallback
                }
            }
            else -> fallback
        }
    }
}
