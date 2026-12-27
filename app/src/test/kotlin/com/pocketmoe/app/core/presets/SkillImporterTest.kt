package com.pocketmoe.app.core.presets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillImporterTest {
    private fun zipOf(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun expectImportError(block: () -> Unit): String {
        val error = assertThrows(SkillImportException::class.java) { block() }
        return error.message.orEmpty()
    }

    @Test
    fun importsSkillMarkdownWithFrontMatter() {
        val md = """
            ---
            name: "pdf-tools"
            description: 处理 PDF 的提示词技能
            temperature: 0.3
            max_tokens: 2048
            default_tools: [calculator, knowledge_search]
            license: MIT
            ---
            # PDF 工具
            请先分析文档结构，再给出结论。
        """.trimIndent()
        val result = SkillImporter.import("SKILL.md", md.toByteArray(Charsets.UTF_8))

        assertEquals(1, result.presets.size)
        assertTrue(result.skipped.isEmpty())
        val preset = result.presets.single()
        assertEquals("pdf-tools", preset.name)
        assertEquals("处理 PDF 的提示词技能", preset.description)
        assertEquals(0.3f, preset.temperature!!, 0.0001f)
        assertEquals(2048, preset.maxTokens)
        assertEquals(listOf(ToolNames.CALCULATOR, ToolNames.KNOWLEDGE_SEARCH), preset.defaultTools)
        assertTrue(preset.systemPrompt.startsWith("# PDF 工具"))
        assertFalse(preset.systemPrompt.contains("license:"))
        assertFalse(preset.builtIn)
        assertNull(preset.knowledgeBaseId)
        assertNotNull(preset.id)
    }

    @Test
    fun fallsBackToHeadingAndDescriptionFromBody() {
        val md = "# 写作教练\n\n把草稿改得更清楚。\n\n- 保留原意"
        val preset = SkillImporter.parseMarkdown("writing.md", md)

        assertEquals("写作教练", preset.name)
        assertEquals("把草稿改得更清楚。", preset.description)
        assertEquals(ToolNames.ALL, preset.defaultTools)
        assertNull(preset.temperature)
        assertNull(preset.maxTokens)
        assertEquals(md, preset.systemPrompt)
    }

    @Test
    fun fallsBackToFileNameWhenNoFrontMatterOrHeading() {
        val preset = SkillImporter.parseMarkdown("meeting-notes.md", "总结会议要点。")
        assertEquals("meeting-notes", preset.name)
        assertEquals("总结会议要点。", preset.description)

        val skillOnly = SkillImporter.parseMarkdown("SKILL.md", "按步骤完成检查。")
        assertEquals("导入技能", skillOnly.name)
    }

    @Test
    fun handlesBomCrlfQuotesFoldedDescriptionAndBlockTools() {
        val md = "\uFEFF---\r\n" +
            "name: 'My Skill'\r\n" +
            "description: >-\r\n" +
            "  第一行说明\r\n" +
            "  第二行说明\r\n" +
            "temp: 0.6\r\n" +
            "maxTokens: 1024\r\n" +
            "default_tools:\r\n" +
            "  - 计算器\r\n" +
            "  - web-search\r\n" +
            "  - 不存在的工具\r\n" +
            "---\r\n" +
            "# My Skill\r\n" +
            "正文内容\r\n"
        val preset = SkillImporter.parseMarkdown("SKILL.md", md)

        assertEquals("My Skill", preset.name)
        assertEquals("第一行说明 第二行说明", preset.description)
        assertEquals(0.6f, preset.temperature!!, 0.0001f)
        assertEquals(1024, preset.maxTokens)
        assertEquals(listOf(ToolNames.CALCULATOR, ToolNames.WEB_SEARCH), preset.defaultTools)
        assertEquals("# My Skill\n正文内容", preset.systemPrompt)
    }

    @Test
    fun parsesInlineCommaToolsAndIgnoresUnknownTools() {
        val md = """
            ---
            name: 检查助手
            default_tools: 知识库, calculator, unknown_tool
            ---
            检查内容。
        """.trimIndent()
        val preset = SkillImporter.parseMarkdown("check.md", md)
        assertEquals(listOf(ToolNames.CALCULATOR, ToolNames.KNOWLEDGE_SEARCH), preset.defaultTools)
        // 逗号分隔列表里中文"知识库"映射为 knowledge_search；输出按内置工具顺序排列。
        assertEquals("检查助手", preset.name)
    }

    @Test
    fun invalidOptionalParametersAreIgnored() {
        val md = """
            ---
            name: 容错测试
            temperature: 9.9
            max_tokens: 99999
            default_tools: [unknown]
            ---
            正文。
        """.trimIndent()
        val preset = SkillImporter.parseMarkdown("tolerant.md", md)
        assertNull(preset.temperature)
        assertNull(preset.maxTokens)
        assertEquals(ToolNames.ALL, preset.defaultTools)
    }

    @Test
    fun closedFrontMatterWithOnlyParagraphUsesDefaultDescription() {
        val preset = SkillImporter.parseMarkdown("plain.txt", "只需要输出要点。")
        assertEquals("plain", preset.name)
        assertEquals("只需要输出要点。", preset.description)
    }

    @Test
    fun unclosedFrontMatterIsTreatedAsBody() {
        val text = "---\nname: 不算 frontmatter\n\n正文仍是提示词"
        val preset = SkillImporter.parseMarkdown("broken.md", text)
        assertEquals("broken", preset.name)
        assertTrue(preset.systemPrompt.contains("正文仍是提示词"))
    }

    @Test
    fun rejectsEmptyOversizedAndUnsupportedInput() {
        val empty = expectImportError { SkillImporter.import("a.md", "   \n ".toByteArray()) }
        assertTrue(empty.contains("内容为空"))

        val tooLong = "# 长技能\n" + "字".repeat(4001)
        val tooLongError = expectImportError { SkillImporter.import("long.md", tooLong.toByteArray()) }
        assertTrue(tooLongError.contains("4000"))

        val unsupported = expectImportError { SkillImporter.import("skill.json", "{}".toByteArray()) }
        assertTrue(unsupported.contains("不支持的文件类型"))

        val oversized = ByteArray(SkillImporter.MAX_INPUT_BYTES + 1)
        val oversizedError = expectImportError { SkillImporter.import("big.md", oversized) }
        assertTrue(oversizedError.contains("文件过大"))
    }

    @Test
    fun uppercaseExtensionsAreSupported() {
        val result = SkillImporter.import("MY-SKILL.MD", "# 大写扩展名\n正文".toByteArray())
        assertEquals("大写扩展名", result.presets.single().name)
    }

    @Test
    fun uniqueNameAvoidsCollisionsAndRespectsLimit() {
        assertEquals("写作助手", SkillImporter.uniqueName("写作助手", listOf("翻译")))
        assertEquals("写作助手 (2)", SkillImporter.uniqueName("写作助手", listOf("写作助手")))
        assertEquals("写作助手 (3)", SkillImporter.uniqueName("写作助手", listOf("写作助手", "写作助手 (2)")))
        assertEquals("导入技能", SkillImporter.uniqueName("  ", emptyList()))

        val longBase = "长".repeat(40)
        val renamed = SkillImporter.uniqueName(longBase, listOf(longBase))
        assertTrue(renamed.length <= AssistantPresets.MAX_NAME_LENGTH)
        assertTrue(renamed.endsWith(" (2)"))
        val renamedAgain = SkillImporter.uniqueName(longBase, listOf(longBase, renamed))
        assertTrue(renamedAgain.length <= AssistantPresets.MAX_NAME_LENGTH)
        assertTrue(renamedAgain != renamed)
    }

    @Test
    fun importsSingleSkillFromNestedZipAndIgnoresOtherFiles() {
        val md = """
            ---
            name: 压缩包技能
            description: 来自 ZIP
            ---
            # 任务
            只处理提示词。
        """.trimIndent()
        val bytes = zipOf(
            linkedMapOf(
                "my-skill/SKILL.md" to md,
                "my-skill/references/notes.txt" to "不应该进入提示词",
                "__MACOSX/my-skill/._SKILL.md" to "junk",
                "my-skill/scripts/run.sh" to "echo hi",
            ),
        )
        val result = SkillImporter.import("my-skill.zip", bytes)

        assertEquals(1, result.presets.size)
        assertTrue(result.skipped.isEmpty())
        val preset = result.presets.single()
        assertEquals("压缩包技能", preset.name)
        assertEquals("来自 ZIP", preset.description)
        assertFalse(preset.systemPrompt.contains("不应该进入提示词"))
        assertTrue(preset.systemPrompt.contains("只处理提示词"))
    }

    @Test
    fun zipWithoutFrontMatterNameUsesParentDirectoryAsFallback() {
        val bytes = zipOf(mapOf("skills/daily-review/SKILL.md" to "按清单检查今天的工作。"))
        val preset = SkillImporter.import("pack.zip", bytes).presets.single()
        assertEquals("daily-review", preset.name)
        assertEquals("按清单检查今天的工作。", preset.description)
    }

    @Test
    fun importsAllSkillMdFilesFromOneZip() {
        val bytes = zipOf(
            linkedMapOf(
                "a/SKILL.md" to "---\nname: Skill A\n---\n正文 A",
                "b/SKILL.md" to "---\nname: Skill B\n---\n正文 B",
            ),
        )
        val result = SkillImporter.import("pack.ZIP", bytes)
        assertEquals(listOf("Skill A", "Skill B"), result.presets.map { it.name })
        assertEquals(listOf("正文 A", "正文 B"), result.presets.map { it.systemPrompt })
    }

    @Test
    fun zipFallsBackToSinglePlainMarkdownFile() {
        val bytes = zipOf(mapOf("docs/guide.md" to "# 使用指南\n照做即可。", "docs/readme.txt" to "说明"))
        // 有 2 个 .md/.txt 且无 SKILL.md，无法确定唯一目标。
        val ambiguous = expectImportError { SkillImporter.import("docs.zip", bytes) }
        assertTrue(ambiguous.contains("无法确定"))

        val single = zipOf(mapOf("docs/guide.md" to "# 使用指南\n照做即可。"))
        val preset = SkillImporter.import("docs.zip", single).presets.single()
        assertEquals("使用指南", preset.name)
    }

    @Test
    fun zipWithoutMarkdownIsRejected() {
        val bytes = zipOf(mapOf("skills/a/script.py" to "print(1)", "skills/a/data.json" to "{}"))
        val message = expectImportError { SkillImporter.import("empty.zip", bytes) }
        assertTrue(message.contains("没有找到 SKILL.md"))
    }

    @Test
    fun invalidSkillInZipIsSkippedWhileValidOneImports() {
        val bytes = zipOf(
            linkedMapOf(
                "bad/SKILL.md" to "---\nname: 坏技能\n---\n",
                "good/SKILL.md" to "---\nname: 好技能\n---\n正常工作。",
            ),
        )
        val result = SkillImporter.import("mixed.zip", bytes)
        assertEquals(listOf("好技能"), result.presets.map { it.name })
        assertEquals(1, result.skipped.size)
        assertTrue(result.skipped.single().contains("bad/SKILL.md"))
    }

    @Test
    fun zipWithOnlyInvalidSkillsIsRejected() {
        val bytes = zipOf(mapOf("bad/SKILL.md" to "---\nname: 坏技能\n---\n"))
        val message = expectImportError { SkillImporter.import("bad.zip", bytes) }
        assertTrue(message.contains("没有可导入"))
    }

    @Test
    fun malformedZipIsRejected() {
        val message = expectImportError { SkillImporter.import("broken.zip", "not a zip".toByteArray()) }
        assertTrue(message.contains("ZIP"))
    }
}
