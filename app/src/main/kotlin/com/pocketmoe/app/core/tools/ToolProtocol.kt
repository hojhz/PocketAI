package com.pocketmoe.app.core.tools

import com.pocketmoe.app.core.util.MiniJson
import java.math.BigDecimal

/** 一次工具调用：工具名 + 字符串参数（参数值统一转成字符串）。 */
data class ToolCall(val name: String, val arguments: Map<String, String>)

/** 模型输出解析结果。 */
sealed interface ToolParse {
    /** 普通文本回答，不包含工具调用。 */
    data object NotACall : ToolParse

    /** 看起来是工具调用 JSON，但格式不合法。 */
    data object Invalid : ToolParse

    /** 解析成功的工具调用。 */
    data class Call(val call: ToolCall) : ToolParse
}

/**
 * 受控 JSON 工具调用协议（纯 Kotlin）。
 *
 * 模型通过输出 `{"tool":"<name>","arguments":{...}}` 调用工具；
 * 整段输出可以是一个裸 JSON 对象，也可以整体被 ```json ... ``` / ``` ... ``` 代码围栏包裹。
 */
object ToolProtocol {
    private data class ToolDoc(val name: String, val description: String, val example: String)

    private val TOOL_DOCS: List<ToolDoc> = listOf(
        ToolDoc(
            ToolRegistry.CALCULATOR,
            "计算数学表达式（支持 + - * /、一元正负号、括号、百分号后缀如 50%=0.5、小数与大数）",
            """{"tool":"calculator","arguments":{"expression":"(23*7+1)/2"}}""",
        ),
        ToolDoc(
            ToolRegistry.DATETIME,
            "获取本机当前日期、时间、星期与时区（无需参数）",
            """{"tool":"datetime","arguments":{}}""",
        ),
        ToolDoc(
            ToolRegistry.WEB_SEARCH,
            "联网搜索最新信息（参数 query 为搜索关键词；仅在用户开启联网搜索时可用）",
            """{"tool":"web_search","arguments":{"query":"..."}}""",
        ),
        ToolDoc(
            ToolRegistry.KNOWLEDGE_SEARCH,
            "在当前会话启用的知识库（本地文档与已绑定的远程知识库）中检索相关片段（参数 query 为检索关键词或问题）",
            """{"tool":"knowledge_search","arguments":{"query":"..."}}""",
        ),
    )

    /**
     * 解析模型输出是否为工具调用。
     *
     * 规则：
     * - 整段 trim 后就是一个 JSON 对象，或整体被 ```json ... ``` / ``` ... ``` 包裹（围栏内只有一个 JSON 对象）；
     * - 必须包含非空字符串字段 "tool"；
     * - 可选 "arguments"（JSON 对象，缺失或为 null 视为空 map）；其值转成字符串：
     *   字符串原样、整数用十进制文本、Double 用简洁文本（5.0 → "5"）、Boolean → "true"/"false"；
     *   嵌套对象 / 数组 / null 等其他类型视为 [ToolParse.Invalid]；
     * - 顶层 JSON 对象没有 "tool" 但含 arguments/args/parameters 等工具样式 → Invalid，否则 NotACall；
     * - 解析失败但看起来是工具调用 JSON（以 `{` 开头且包含 "tool"）→ Invalid，其余非 JSON 文本 → NotACall；
     * - 工具名会去掉首尾空白后返回，额外顶层字段忽略。
     */
    fun parseToolCall(output: String): ToolParse {
        val trimmed = output.trim()
        if (trimmed.isEmpty()) return ToolParse.NotACall
        val candidate: String = when {
            trimmed.startsWith("```") -> stripFence(trimmed)?.trim() ?: return ToolParse.NotACall
            trimmed.startsWith("{") -> trimmed
            else -> return ToolParse.NotACall
        }
        if (!candidate.startsWith("{")) return ToolParse.NotACall
        val parsed: Any? = try {
            MiniJson.parse(candidate)
        } catch (e: IllegalArgumentException) {
            return if (candidate.contains("tool")) ToolParse.Invalid else ToolParse.NotACall
        }
        val obj = parsed as? Map<*, *> ?: return ToolParse.NotACall
        if (!obj.containsKey("tool")) {
            val toolLike = obj.containsKey("arguments") ||
                obj.containsKey("args") ||
                obj.containsKey("parameters")
            return if (toolLike) ToolParse.Invalid else ToolParse.NotACall
        }
        val toolRaw = obj["tool"]
        if (toolRaw !is String || toolRaw.isBlank()) return ToolParse.Invalid
        val argsRaw = obj["arguments"]
        val arguments: Map<String, String> = when {
            argsRaw == null -> emptyMap()
            argsRaw is Map<*, *> -> convertArguments(argsRaw) ?: return ToolParse.Invalid
            else -> return ToolParse.Invalid
        }
        return ToolParse.Call(ToolCall(toolRaw.trim(), arguments))
    }

    /**
     * 生成给模型的受控协议说明（中文）。只列出 [enabledTools] 中已注册工具的名称、说明与参数示例。
     */
    fun instructions(enabledTools: List<String>): String {
        val docs = enabledTools.distinct().mapNotNull { name -> TOOL_DOCS.firstOrNull { it.name == name } }
        if (docs.isEmpty()) {
            return "当前没有可用工具。请不要输出工具调用 JSON，直接用中文回答用户的问题。"
        }
        val sb = StringBuilder()
        sb.append("你可以按需调用以下本地工具（只能调用这里列出的工具）：\n")
        for (doc in docs) {
            sb.append("- ").append(doc.name).append("：").append(doc.description)
                .append(" 示例：").append(doc.example).append('\n')
        }
        sb.append('\n')
        sb.append("调用规则：\n")
        sb.append("1. 需要调用工具时，只输出一行 JSON，不要输出任何其他文字、解释或代码块；格式为 {\"tool\":\"工具名\",\"arguments\":{...}}。\n")
        sb.append("2. 不需要工具时，直接用中文回答用户的问题，不要输出工具调用 JSON。\n")
        sb.append("3. 一次只能调用一个工具，不要一次输出多个工具调用。\n")
        sb.append("4. 工具调用轮数有限，得到工具结果后请直接给出最终回答，不要反复调用。\n")
        sb.append("5. arguments 的值只能是字符串、数字或布尔值，不要传嵌套对象、数组或 null。")
        return sb.toString()
    }

    /**
     * 提取整段代码围栏的内容；仅当整段文本是 ```...``` 时返回围栏内部文本，否则返回 null。
     * 围栏首行允许为空或 `json`（大小写不敏感）；单行 ```json {...}``` 也支持。
     */
    private fun stripFence(text: String): String? {
        if (!text.startsWith("```") || !text.endsWith("```") || text.length < 6) return null
        val inner = text.substring(3, text.length - 3)
        val newline = inner.indexOf('\n')
        if (newline >= 0) {
            val firstLine = inner.substring(0, newline).trim()
            if (firstLine.isEmpty() || firstLine.equals("json", ignoreCase = true)) {
                return inner.substring(newline + 1)
            }
            return null
        }
        val single = inner.trim()
        if (single.startsWith("{") || single.startsWith("[")) return single
        if (single.startsWith("json ", ignoreCase = true)) return single.substring("json".length)
        return null
    }

    private fun convertArguments(raw: Map<*, *>): Map<String, String>? {
        val converted = LinkedHashMap<String, String>()
        for ((key, value) in raw) {
            val keyText = key as? String ?: return null
            val valueText = when (value) {
                is String -> value
                is Boolean -> if (value) "true" else "false"
                is Long, is Int, is Short, is Byte -> value.toString()
                is Double -> doubleText(value)
                is Float -> value.toString()
                else -> return null
            }
            converted[keyText] = valueText
        }
        return converted
    }

    /** Double 的简洁十进制文本：5.0 → "5"，2.5 → "2.5"，1e20 → "100000000000000000000"，避免科学计数法。 */
    private fun doubleText(value: Double): String {
        if (!value.isFinite()) return value.toString()
        return BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
    }
}
