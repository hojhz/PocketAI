package com.pocketmoe.app.core.rag

import java.text.Normalizer
import java.util.Locale

/**
 * 查询清洗与保守的边界改写（纯 Kotlin，无 Android 依赖）。
 *
 * - [normalize]：NFKC 兼容归一（全角转半角等）+ 小写 + 空白折叠 + trim；
 * - [rewrite]：只在边界循环去掉礼貌/疑问前后缀，保留内部所有内容词（如“的”“怎么”）；
 *   结果为空或长度不足 2 时回退到 [normalize]；
 * - [variants]：原查询（normalize 后）在前，改写后（若不同）在后，去重且最多 2 个。
 */
object QueryRewriter {
    private const val MIN_REWRITE_LENGTH = 2
    private val WHITESPACE = Regex("\\s+")

    /**
     * 前缀表（按长度降序匹配，长前缀优先）。`介绍一下?` 一类条目按实际说法展开为
     * “介绍一 / 介绍下 / 介绍一下”，不剥离裸“介绍/解释/说明”，避免误伤“说明书”等内容词。
     */
    private val PREFIXES: List<String> = buildList {
        addAll(
            listOf(
                "请问",
                "请帮我",
                "帮我",
                "我想知道",
                "想了解",
                "告诉我",
                "什么是",
                "什么叫",
                "为何",
                "为什么",
                "如何",
                "怎么",
                "怎样",
                "是否",
                "能否",
                "可以",
                "有没有",
            ),
        )
        for (verb in listOf("介绍", "解释", "说明")) {
            add(verb + "一")
            add(verb + "下")
            add(verb + "一下")
        }
    }.sortedByDescending { it.length }

    /** 结尾疑问短语与语气词/标点（按长度降序，长后缀优先）。 */
    private val SUFFIXES: List<String> = listOf(
        "是什么意思",
        "什么意思",
        "是啥意思",
        "吗",
        "呢",
        "啊",
        "呀",
        "吧",
        "？",
        "?",
        "。",
        "！",
        "!",
    ).sortedByDescending { it.length }

    /** NFKC 归一 + 小写（Locale.ROOT）+ 连续空白折叠为单个空格 + trim。 */
    fun normalize(text: String): String {
        if (text.isEmpty()) return ""
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return folded.replace(WHITESPACE, " ").trim()
    }

    /**
     * 保守改写：循环剥离句首礼貌/疑问前缀与句尾疑问短语/语气词/标点，并 trim 边界空白。
     * 不改动任何内部词；结果为空或长度 < 2 时回退到 `normalize(query)`。
     */
    fun rewrite(query: String): String {
        val normalized = normalize(query)
        if (normalized.isEmpty()) return normalized
        var current = normalized
        var changed = true
        while (changed && current.isNotEmpty()) {
            changed = false
            for (prefix in PREFIXES) {
                if (current.startsWith(prefix)) {
                    current = current.substring(prefix.length).trim()
                    changed = true
                    break
                }
            }
            if (changed) continue
            for (suffix in SUFFIXES) {
                if (current.endsWith(suffix)) {
                    current = current.substring(0, current.length - suffix.length).trim()
                    changed = true
                    break
                }
            }
        }
        if (current.length < MIN_REWRITE_LENGTH) return normalized
        return current
    }

    /**
     * 查询变体：normalize 后的原查询永远在第一位；改写结果非空且不同则追加在第二位。
     * 空查询返回空列表；结果去重且最多 2 个。
     */
    fun variants(query: String): List<String> {
        val normalized = normalize(query)
        if (normalized.isEmpty()) return emptyList()
        val rewritten = rewrite(query)
        return if (rewritten.isNotEmpty() && rewritten != normalized) {
            listOf(normalized, rewritten)
        } else {
            listOf(normalized)
        }
    }
}
