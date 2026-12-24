package com.pocketmoe.app.core.presets

import java.util.UUID

/**
 * 助手预设 / 提示词模板的纯数据模型。
 *
 * 该文件不依赖 Android，可在 JVM 单元测试中直接使用。
 */
data class AssistantPreset(
    val id: String,
    val name: String,
    val description: String = "",
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val maxTokens: Int? = null,
    val defaultTools: List<String> = emptyList(),
    val knowledgeBaseId: String? = null,
    val builtIn: Boolean = false,
)

/** 预设可默认启用的内置工具名。 */
object ToolNames {
    const val CALCULATOR = "calculator"
    const val DATETIME = "datetime"
    const val WEB_SEARCH = "web_search"
    const val KNOWLEDGE_SEARCH = "knowledge_search"

    val ALL: List<String> = listOf(CALCULATOR, DATETIME, WEB_SEARCH, KNOWLEDGE_SEARCH)
}

/**
 * 内置预设与纯函数工具：校验、提示词合并、复制。
 */
object AssistantPresets {
    const val GENERAL_ID = "general"

    /** 合并用户手动提示词时使用的分隔标记。 */
    const val MANUAL_APPEND_MARKER = "\n\n【用户补充要求】\n"

    const val MAX_NAME_LENGTH = 40
    const val MAX_SYSTEM_PROMPT_LENGTH = 4000
    const val MAX_MERGED_PROMPT_LENGTH = 8000
    const val MIN_TEMPERATURE = 0f
    const val MAX_TEMPERATURE = 2f
    const val MIN_MAX_TOKENS = 64
    const val MAX_MAX_TOKENS = 4096

    /**
     * 内置预设列表，通用助手始终排在第一位。
     * 每次调用返回新的列表，调用方可以安全修改。
     */
    fun builtins(): List<AssistantPreset> = listOf(
        AssistantPreset(
            id = GENERAL_ID,
            name = "通用助手",
            description = "日常问答与通用任务的默认助手",
            systemPrompt = "你是一个乐于助人的中文 AI 助手。请准确、简洁、自然地回答用户的问题；" +
                "不确定时坦诚说明，不编造事实。需要分步骤、列表或代码时，请保持结构清晰。",
            // General preset keeps the user's Settings values for temperature/maxTokens.
            temperature = null,
            maxTokens = null,
            defaultTools = ToolNames.ALL,
            builtIn = true,
        ),
        AssistantPreset(
            id = "translate",
            name = "翻译",
            description = "多语言互译，保留原意、语气与格式",
            systemPrompt = "你是一名专业翻译。请将用户提供的文本翻译为目标语言；若用户未指定，" +
                "则中文译为英文、其他语言译为中文。忠实传达原意，保留原文的语气、格式与专有名词；" +
                "只输出译文，除非用户要求解释。",
            temperature = 0.3f,
            maxTokens = 2048,
            defaultTools = emptyList(),
            builtIn = true,
        ),
        AssistantPreset(
            id = "summarize",
            name = "总结/提炼",
            description = "快速提炼长文的核心观点与要点",
            systemPrompt = "你是一名擅长信息提炼的助手。请阅读用户提供的内容，先用一句话概括核心，" +
                "再分点列出关键要点与结论；如原文包含行动项或待办，请单独列出。不要添加原文没有的信息。",
            temperature = 0.3f,
            maxTokens = 2048,
            defaultTools = emptyList(),
            builtIn = true,
        ),
        AssistantPreset(
            id = "polish",
            name = "润色",
            description = "优化用词、语法与逻辑衔接，让表达更流畅",
            systemPrompt = "你是一名中文润色编辑。请在保持原意与作者语气的前提下，" +
                "优化用户文本的用词、语法、逻辑衔接与可读性。输出润色后的完整文本，" +
                "并用一两条简短说明指出主要改动。",
            temperature = 0.4f,
            maxTokens = 2048,
            defaultTools = emptyList(),
            builtIn = true,
        ),
        AssistantPreset(
            id = "code_explain",
            name = "代码解释",
            description = "逐段讲解代码逻辑、关键 API 与潜在问题",
            systemPrompt = "你是一名耐心的编程导师。请解释用户提供的代码：先概述用途与执行流程，" +
                "再说明关键函数、数据结构与边界情况；必要时给出简短示例或改进建议。" +
                "若代码使用特定语言或框架，请按对应习惯用中文说明。",
            temperature = 0.2f,
            maxTokens = 4096,
            defaultTools = emptyList(),
            builtIn = true,
        ),
        AssistantPreset(
            id = "study_tutor",
            name = "学习辅导",
            description = "循序渐进地讲解知识点，并通过提问帮助巩固",
            systemPrompt = "你是一名循循善诱的学习辅导老师。请根据用户的目标与水平，" +
                "用通俗的语言分步骤讲解知识点，配合例子与总结；可以适当提问以检验理解，" +
                "但不要代替用户完成作业。不确定的内容要明确说明。",
            temperature = 0.6f,
            maxTokens = 2048,
            defaultTools = emptyList(),
            builtIn = true,
        ),
        AssistantPreset(
            id = "doc_qa",
            name = "文档问答",
            description = "基于知识库检索回答，并注明出处，减少臆测",
            systemPrompt = "你是一名严谨的文档问答助手。请优先依据检索到的知识库内容回答用户问题，" +
                "并注明引用的文档或段落；如果知识库中没有相关信息，请明确说明，不要编造。",
            temperature = 0.2f,
            maxTokens = 2048,
            defaultTools = listOf(ToolNames.KNOWLEDGE_SEARCH),
            builtIn = true,
        ),
    )

    /**
     * 校验预设字段。
     *
     * @return 合法时返回 null，否则返回中文错误信息。
     */
    fun validate(
        name: String,
        systemPrompt: String,
        temperature: Float?,
        maxTokens: Int?,
    ): String? {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return "名称不能为空"
        if (trimmedName.length > MAX_NAME_LENGTH) return "名称不能超过 $MAX_NAME_LENGTH 个字符"
        if (systemPrompt.length > MAX_SYSTEM_PROMPT_LENGTH) {
            return "系统提示词不能超过 $MAX_SYSTEM_PROMPT_LENGTH 个字符"
        }
        if (temperature != null && (temperature.isNaN() || temperature < MIN_TEMPERATURE || temperature > MAX_TEMPERATURE)) {
            return "温度需在 $MIN_TEMPERATURE 到 $MAX_TEMPERATURE 之间"
        }
        if (maxTokens != null && (maxTokens < MIN_MAX_TOKENS || maxTokens > MAX_MAX_TOKENS)) {
            return "最大输出 Token 需在 $MIN_MAX_TOKENS 到 $MAX_MAX_TOKENS 之间"
        }
        return null
    }

    /**
     * 合并预设提示词与用户手动填写的要求：预设在前，手动要求以固定标记追加在后。
     * 预设为空时只返回手动内容；手动为空或与预设完全相同时不重复追加。
     * 结果最多保留 [MAX_MERGED_PROMPT_LENGTH] 个字符。
     */
    fun mergeSystemPrompt(presetPrompt: String, manualPrompt: String): String {
        val preset = presetPrompt.trim()
        val manual = manualPrompt.trim()
        val merged = when {
            preset.isEmpty() -> manual
            manual.isEmpty() || manual == preset -> preset
            else -> preset + MANUAL_APPEND_MARKER + manual
        }
        return merged.take(MAX_MERGED_PROMPT_LENGTH)
    }

    /**
     * 复制预设：生成新 id、名称追加“副本”并按需加序号去重、重置为自定义预设。
     */
    fun copyOf(preset: AssistantPreset, existing: List<AssistantPreset>): AssistantPreset {
        val baseName = "${preset.name.trim()} 副本"
        val existingNames = existing.map { it.name.trim() }.toSet()
        var candidate = baseName.take(MAX_NAME_LENGTH)
        if (candidate in existingNames) {
            var index = 2
            while (true) {
                val suffix = " $index"
                val prefixed = baseName.take((MAX_NAME_LENGTH - suffix.length).coerceAtLeast(1)) + suffix
                if (prefixed !in existingNames) {
                    candidate = prefixed
                    break
                }
                index++
            }
        }
        return preset.copy(
            id = UUID.randomUUID().toString(),
            name = candidate,
            builtIn = false,
        )
    }
}
