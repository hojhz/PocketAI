package com.pocketmoe.app.core.tools

/** 工具注册表：工具名常量、展示名、参数摘要与协议说明入口（纯 Kotlin）。 */
object ToolRegistry {
    const val CALCULATOR = "calculator"
    const val DATETIME = "datetime"
    const val WEB_SEARCH = "web_search"
    const val KNOWLEDGE_SEARCH = "knowledge_search"

    val ALL: List<String> = listOf(CALCULATOR, DATETIME, WEB_SEARCH, KNOWLEDGE_SEARCH)

    /** UI 参数摘要最大长度（含省略号）。 */
    const val MAX_ARGUMENT_SUMMARY = 80

    /** 工具展示名；未知工具返回原名（空名返回 "工具"）。 */
    fun displayName(tool: String): String = when (tool) {
        CALCULATOR -> "计算器"
        DATETIME -> "日期时间"
        WEB_SEARCH -> "联网搜索"
        KNOWLEDGE_SEARCH -> "知识库检索"
        else -> tool.ifBlank { "工具" }
    }

    /** 是否为已注册工具名。 */
    fun isKnown(tool: String): Boolean = tool in ALL

    /**
     * 给 UI 卡片用的一行参数摘要：`key=value` 以 ", " 连接，换行/制表符替换为空格；
     * 空参数返回 "无参数"；超过 [MAX_ARGUMENT_SUMMARY] 字符时截断并以 "…" 结尾。
     */
    @Suppress("UNUSED_PARAMETER")
    fun argumentSummary(tool: String, arguments: Map<String, String>): String {
        if (arguments.isEmpty()) return "无参数"
        val joined = arguments.entries.joinToString(", ") { (key, value) ->
            "$key=${oneLine(value)}"
        }
        if (joined.length <= MAX_ARGUMENT_SUMMARY) return joined
        return joined.take(MAX_ARGUMENT_SUMMARY - 1) + "…"
    }

    /** 受控工具协议说明，委托 [ToolProtocol.instructions]。 */
    fun instructions(enabledTools: List<String>): String = ToolProtocol.instructions(enabledTools)

    private fun oneLine(text: String): String = buildString(text.length) {
        for (c in text) {
            append(if (c == '\n' || c == '\r' || c == '\t') ' ' else c)
        }
    }
}
