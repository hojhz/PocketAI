package com.pocketmoe.app.core.presets

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** 单个 skill 文件解析/导入失败时的异常，消息为中文，可直接展示给用户。 */
class SkillImportException(message: String) : Exception(message)

/**
 * 一次 skill 导入的结果。
 *
 * @property presets 成功解析出的预设（尚未写入 PresetStore，id 为新 UUID、builtIn=false）
 * @property skipped 被跳过的 skill 及原因（ZIP 中个别 skill 不合法时不会影响其它 skill）
 */
data class SkillImportResult(
    val presets: List<AssistantPreset>,
    val skipped: List<String> = emptyList(),
)

/**
 * 导入提示词型 skill（纯 Kotlin，不依赖 Android，可直接 JVM 单测）：
 *
 * - 单个 `.md` / `.markdown` / `.txt` 文件（典型为 `SKILL.md`）：可选的 YAML frontmatter
 *   （`name`、`description`、`temperature`/`temp`、`max_tokens`/`maxTokens`、
 *   `default_tools`/`defaultTools`/`tools`），Markdown 正文作为系统提示词；
 * - `.zip` 技能包：导入其中全部 `SKILL.md`（忽略 `__MACOSX` 与隐藏文件）；
 *   若没有 `SKILL.md` 但恰好只有一个 `.md`/`.markdown`/`.txt`，把它当作单个 skill；
 * - 仅读取提示词与推荐参数，不执行脚本、不读取 references/ 等资源文件，也不会绑定知识库。
 */
object SkillImporter {
    /** 单个上传文件读取上限（ZIP 或 md/txt 原始字节）。 */
    const val MAX_INPUT_BYTES: Int = 2 * 1024 * 1024

    /** ZIP 内单个 skill 文本的读取上限。 */
    const val MAX_SKILL_FILE_BYTES: Int = 200 * 1024

    /** ZIP 内所有候选 skill 文本的累计读取上限。 */
    const val MAX_TOTAL_SKILL_BYTES: Int = 1024 * 1024

    /** ZIP 条目数量上限（防 zip 炸弹/超多条目）。 */
    const val MAX_ZIP_ENTRIES: Int = 2048

    private const val DEFAULT_DESCRIPTION = "导入的提示词型 skill"
    private val LIST_KEYS = setOf("default_tools", "defaulttools", "tools")
    private val WHITESPACE = Regex("\\s+")

    /**
     * 导入文件。
     *
     * @param fileName 用户选择的文件名（仅用于扩展名判断与后备名称）
     * @param bytes 文件内容
     * @throws SkillImportException 文件为空/过大/格式不支持/内容不合法/无可导入 skill 时抛出
     */
    fun import(fileName: String, bytes: ByteArray): SkillImportResult {
        if (bytes.isEmpty()) throw SkillImportException("文件为空")
        if (bytes.size > MAX_INPUT_BYTES) {
            throw SkillImportException("文件过大（上限 ${MAX_INPUT_BYTES / 1024} KB）")
        }
        val displayName = fileName.trim().substringAfterLast('/').substringAfterLast('\\')
        val lower = displayName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt") -> {
                val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                SkillImportResult(listOf(parseMarkdown(displayName, text, null)))
            }
            lower.endsWith(".zip") -> importZip(bytes)
            else -> throw SkillImportException("不支持的文件类型：${displayName.ifBlank { fileName }}（支持 .md / .txt / .zip）")
        }
    }

    /**
     * 解析一个 Markdown skill 文本。
     *
     * @param displayName 原始文件名或 ZIP 内路径（用于错误消息/后备名称）
     * @param text 文件文本（允许带 BOM / CRLF）
     * @param fallbackName 后备显示名（例如 ZIP 条目所在目录名）；为空时使用文件名
     */
    fun parseMarkdown(displayName: String, text: String, fallbackName: String? = null): AssistantPreset {
        val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        var frontMatterLines: List<String>? = null
        var bodyStart = 0
        if (lines.isNotEmpty() && lines[0].trim() == "---") {
            var close = -1
            for (i in 1 until lines.size) {
                val t = lines[i].trim()
                if (t == "---" || t == "...") {
                    close = i
                    break
                }
            }
            if (close > 0) {
                frontMatterLines = lines.subList(1, close)
                bodyStart = close + 1
            }
        }
        val bodyLines = lines.subList(bodyStart.coerceAtMost(lines.size), lines.size)
        val body = bodyLines.joinToString("\n").trim()
        if (body.isEmpty()) {
            throw SkillImportException("skill 内容为空：${displayName.ifBlank { "未命名文件" }} 没有可用的提示词正文")
        }
        if (body.length > AssistantPresets.MAX_SYSTEM_PROMPT_LENGTH) {
            throw SkillImportException(
                "系统提示词 ${body.length} 字，超过 ${AssistantPresets.MAX_SYSTEM_PROMPT_LENGTH} 字上限，请精简后再导入",
            )
        }
        val fm = frontMatterLines?.let(::parseFrontMatter) ?: FrontMatter()
        val frontName = fm.scalars["name"]?.trim().orEmpty()
        val headingName = findH1(bodyLines)
        val rawName = frontName
            .ifBlank { headingName }
            .ifBlank { fallbackName?.trim().orEmpty() }
            .ifBlank { fromFileName(displayName) }
        var name = rawName.replace(WHITESPACE, " ").trim().take(AssistantPresets.MAX_NAME_LENGTH).trim()
        if (name.isEmpty()) name = "导入技能"

        val frontDesc = fm.scalars["description"]?.replace(WHITESPACE, " ")?.trim().orEmpty()
        val description = frontDesc
            .ifBlank { extractDescription(bodyLines) }
            .take(200)
            .ifBlank { DEFAULT_DESCRIPTION }

        val temperature = (fm.scalars["temperature"] ?: fm.scalars["temp"])
            ?.trim()
            ?.toFloatOrNull()
            ?.takeIf { it.isFinite() && it >= AssistantPresets.MIN_TEMPERATURE && it <= AssistantPresets.MAX_TEMPERATURE }
        val maxTokens = (fm.scalars["max_tokens"] ?: fm.scalars["maxtokens"])
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it >= AssistantPresets.MIN_MAX_TOKENS && it <= AssistantPresets.MAX_MAX_TOKENS }

        val rawTools = fm.lists["default_tools"] ?: fm.lists["defaulttools"] ?: fm.lists["tools"]
        val mappedTools = rawTools.orEmpty().mapNotNull(::normalizeTool).toSet()
        // 统一按内置工具列表顺序输出，便于 UI 展示且结果稳定；未指定/全不认识时默认启用全部内置工具。
        val defaultTools = ToolNames.ALL.filter { it in mappedTools }.ifEmpty { ToolNames.ALL }

        val error = AssistantPresets.validate(name, body, temperature, maxTokens)
        if (error != null) throw SkillImportException(error)

        return AssistantPreset(
            id = UUID.randomUUID().toString(),
            name = name,
            description = description,
            systemPrompt = body,
            temperature = temperature,
            maxTokens = maxTokens,
            defaultTools = defaultTools,
            knowledgeBaseId = null,
            builtIn = false,
        )
    }

    /**
     * 为重名的新预设生成不冲突的名称：`base` 已存在时依次尝试 `base (2)`、`base (3)`…
     * 结果不超过 [AssistantPresets.MAX_NAME_LENGTH] 个字符。
     */
    fun uniqueName(base: String, existingNames: Collection<String>): String {
        val taken = existingNames.map { it.trim() }.toSet()
        val cleanBase = base.trim().ifEmpty { "导入技能" }.take(AssistantPresets.MAX_NAME_LENGTH)
        if (cleanBase !in taken) return cleanBase
        var index = 2
        while (true) {
            val suffix = " ($index)"
            val candidate = cleanBase
                .take((AssistantPresets.MAX_NAME_LENGTH - suffix.length).coerceAtLeast(1))
                .trimEnd() + suffix
            if (candidate !in taken) return candidate
            index += 1
        }
    }

    // ------------------------------------------------------------ zip import

    private data class ZipSkillEntry(
        val path: String,
        val text: String,
        val fallbackName: String,
    )

    private fun importZip(bytes: ByteArray): SkillImportResult {
        val skillEntries = ArrayList<ZipSkillEntry>()
        val otherTextEntries = ArrayList<ZipSkillEntry>()
        val skipped = ArrayList<String>()
        var entryCount = 0
        var totalRead = 0
        val stream = ZipInputStream(ByteArrayInputStream(bytes))
        try {
            var entry = stream.nextEntry
            while (entry != null) {
                entryCount += 1
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw SkillImportException("ZIP 条目过多（上限 $MAX_ZIP_ENTRIES）")
                }
                val path = (entry.name ?: "").replace('\\', '/')
                val segments = path.split('/')
                val baseName = segments.lastOrNull().orEmpty()
                val ignored = entry.isDirectory ||
                    path.startsWith("__MACOSX/") ||
                    segments.any { it == "__MACOSX" || it == ".." } ||
                    baseName.startsWith(".") ||
                    path.startsWith("/")
                if (!ignored && baseName.isNotEmpty()) {
                    val lower = baseName.lowercase(Locale.ROOT)
                    val isSkill = lower == "skill.md"
                    val isOtherText = lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")
                    if (isSkill || isOtherText) {
                        try {
                            val remainingTotal = MAX_TOTAL_SKILL_BYTES - totalRead
                            if (remainingTotal <= 0) {
                                throw SkillImportException("ZIP 内可读文本总量超过 ${MAX_TOTAL_SKILL_BYTES / 1024} KB 上限")
                            }
                            val data = readLimited(stream, minOf(MAX_SKILL_FILE_BYTES, remainingTotal), "ZIP 条目 $path")
                            totalRead += data.size
                            val text = data.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                            val item = ZipSkillEntry(
                                path = path,
                                text = text,
                                fallbackName = if (isSkill) parentNameOf(path) else fromFileName(baseName),
                            )
                            if (isSkill) skillEntries.add(item) else otherTextEntries.add(item)
                        } catch (e: SkillImportException) {
                            skipped.add("$path: ${e.message}")
                        }
                    }
                }
                entry = stream.nextEntry
            }
        } catch (e: SkillImportException) {
            throw e
        } catch (e: ZipException) {
            throw SkillImportException("ZIP 文件损坏或格式不受支持")
        } catch (e: java.io.IOException) {
            throw SkillImportException("读取 ZIP 失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { stream.close() }
        }

        val candidates: List<ZipSkillEntry> = when {
            skillEntries.isNotEmpty() -> skillEntries
            otherTextEntries.size == 1 -> otherTextEntries
            otherTextEntries.isEmpty() -> throw SkillImportException("ZIP 中没有找到 SKILL.md")
            else -> throw SkillImportException(
                "ZIP 中没有 SKILL.md，且包含 ${otherTextEntries.size} 个 .md/.txt 文件，无法确定要导入哪一个",
            )
        }
        val presets = ArrayList<AssistantPreset>()
        for (candidate in candidates) {
            try {
                presets.add(parseMarkdown(candidate.path, candidate.text, candidate.fallbackName))
            } catch (e: SkillImportException) {
                skipped.add("${candidate.path}: ${e.message}")
            }
        }
        if (presets.isEmpty()) {
            throw SkillImportException("ZIP 中没有可导入的 skill：${skipped.joinToString("；").take(300)}")
        }
        return SkillImportResult(presets, skipped)
    }

    private fun readLimited(stream: java.io.InputStream, limit: Int, label: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                throw SkillImportException("$label 超过 ${limit / 1024} KB 上限")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun parentNameOf(entryPath: String): String {
        val path = entryPath.replace('\\', '/')
        val parent = path.substringBeforeLast('/', "").substringAfterLast('/')
        return parent.takeIf { it.isNotBlank() && !it.equals("skill", ignoreCase = true) } ?: "导入技能"
    }

    // --------------------------------------------------------- front matter

    private data class FrontMatter(
        val scalars: Map<String, String> = emptyMap(),
        val lists: Map<String, List<String>> = emptyMap(),
    )

    /**
     * 极简 YAML frontmatter 解析：只支持本功能用到的 `key: value`、行内数组 `[a, b]`、
     * 逗号分隔值、块列表 `- item` 与块标量 `|` / `>`；未知字段一律忽略。
     */
    private fun parseFrontMatter(lines: List<String>): FrontMatter {
        val scalars = LinkedHashMap<String, String>()
        val lists = LinkedHashMap<String, MutableList<String>>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                index += 1
                continue
            }
            if (line.first().isWhitespace()) {
                index += 1
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                index += 1
                continue
            }
            val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val rawValue = line.substring(colon + 1).trim()
            if (rawValue.isEmpty()) {
                val items = ArrayList<String>()
                var hasList = false
                var next = index + 1
                while (next < lines.size) {
                    val candidate = lines[next]
                    if (candidate.isBlank()) {
                        next += 1
                        continue
                    }
                    if (!candidate.first().isWhitespace()) break
                    val t = candidate.trim()
                    if (!(t == "-" || t.startsWith("- "))) break
                    hasList = true
                    val item = unquote(t.removePrefix("-").trim())
                    if (item.isNotEmpty()) items.add(item)
                    next += 1
                }
                if (hasList) {
                    lists[key] = items
                    index = next
                    continue
                }
                scalars[key] = ""
                index += 1
                continue
            }
            if (rawValue in BLOCK_SCALARS) {
                val folded = rawValue.startsWith(">")
                val parts = ArrayList<String>()
                var next = index + 1
                while (next < lines.size) {
                    val candidate = lines[next]
                    if (candidate.isBlank()) {
                        parts.add("")
                        next += 1
                        continue
                    }
                    if (!candidate.first().isWhitespace()) break
                    parts.add(candidate.trim())
                    next += 1
                }
                while (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeAt(parts.size - 1)
                scalars[key] = if (folded) {
                    parts.filter { it.isNotEmpty() }.joinToString(" ")
                } else {
                    parts.joinToString("\n").trim()
                }
                index = next
                continue
            }
            if (rawValue.startsWith("[") && rawValue.endsWith("]")) {
                val inner = rawValue.substring(1, rawValue.length - 1).trim()
                val items = if (inner.isEmpty()) {
                    ArrayList<String>()
                } else {
                    inner.split(',').map { unquote(it.trim()) }.filter { it.isNotEmpty() }.toMutableList()
                }
                lists[key] = items
            } else if (key in LIST_KEYS && rawValue.contains(',')) {
                lists[key] = rawValue.split(',').map { unquote(it.trim()) }.filter { it.isNotEmpty() }.toMutableList()
            } else {
                scalars[key] = unquote(rawValue)
            }
            index += 1
        }
        return FrontMatter(scalars, lists)
    }

    private val BLOCK_SCALARS = setOf("|", ">", "|-", ">-", "|+", ">+")

    private fun unquote(value: String): String {
        val v = value.trim()
        if (v.length >= 2) {
            val first = v.first()
            val last = v.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                val inner = v.substring(1, v.length - 1)
                return if (first == '"') {
                    inner.replace("\\\"", "\"").replace("\\\\", "\\")
                } else {
                    inner.replace("''", "'")
                }
            }
        }
        return v
    }

    // -------------------------------------------------------------- helpers

    private fun findH1(lines: List<String>): String {
        for (line in lines) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("# ")) return t.removePrefix("# ").trim().trimEnd('#').trim()
            return ""
        }
        return ""
    }

    private fun extractDescription(lines: List<String>): String {
        var inCode = false
        for (line in lines) {
            val t = line.trim()
            if (t.startsWith("```")) {
                inCode = !inCode
                continue
            }
            if (inCode || t.isEmpty() || t.startsWith("#") || t.startsWith("---")) continue
            val cleaned = t
                .removePrefix(">")
                .trim()
                .trimStart('-', '*', '+')
                .trim()
                .replace(Regex("^\\d+[.)]\\s+"), "")
                .replace(Regex("[`*_]+"), "")
                .replace(WHITESPACE, " ")
                .trim()
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    private fun fromFileName(displayName: String): String {
        val base = displayName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
        return if (base.isBlank() || base.equals("SKILL", ignoreCase = true)) "导入技能" else base
    }

    private fun normalizeTool(raw: String): String? = when (raw.trim().lowercase(Locale.ROOT)) {
        "calculator", "calc", "计算器", "计算" -> ToolNames.CALCULATOR
        "datetime", "date_time", "日期时间", "时间" -> ToolNames.DATETIME
        "web_search", "web-search", "websearch", "联网搜索", "搜索" -> ToolNames.WEB_SEARCH
        "knowledge_search", "knowledge-search", "knowledgesearch", "知识库检索", "知识库" -> ToolNames.KNOWLEDGE_SEARCH
        else -> null
    }
}
