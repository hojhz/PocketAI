# 导入提示词型 Skill（预设助手）

> 适用版本：PocketAI 0.1.6（versionCode 7，2026-12-27 新增）

## 1. 入口

「设置 → 预设助手」页顶部，在「＋ 新建预设」右侧新增 **「导入预设」** 按钮。
点击后通过系统文件选择器选择一个或多个文件，支持从别人分享的提示词型 skill 直接导入为自定义预设。

- 导入的预设与手动「新建预设」完全等价：卡片标记为「自定义」，可编辑、复制、删除，可在对话中选择并应用。
- 导入不会修改或覆盖已有预设；同名时自动追加 ` (2)`、` (3)` 后缀。
- 备份/恢复仍走原有 `presets.json`，导入的预设随备份一起保存。

## 2. 支持的格式

| 输入 | 说明 |
|---|---|
| `SKILL.md` / 任意 `.md` / `.markdown` / `.txt` | 单个提示词型 skill；可选 YAML frontmatter，Markdown 正文作为系统提示词 |
| `.zip` 技能包 | 导入包内所有 `SKILL.md`（任意目录深度，忽略 `__MACOSX/` 与隐藏文件）；其他资源文件（references、scripts 等）不会被读取 |
| `.zip` 无 `SKILL.md` 但恰好只有一个 `.md` / `.markdown` / `.txt` | 作为单个 skill 导入；若存在多个文本文件且无 `SKILL.md` 则拒绝并提示无法确定 |

支持一次选择多个文件（例如多个 `.md` 一起选）；单个文件上限 2 MB，ZIP 内单个 skill 文本上限 200 KB、候选文本累计上限 1 MB、条目数上限 2048。

### 示例一：单个 `SKILL.md`

```markdown
---
name: 周报整理
description: 把零散工作记录整理成结构化周报
temperature: 0.3
max_tokens: 2048
default_tools: [knowledge_search]
---

# 周报整理

你是周报整理助手。请按「本周完成 / 进行中 / 风险与阻塞 / 下周计划」整理用户提供的记录，
不要编造未提供的事实。
```

### 示例二：ZIP 技能包

```
weekly-report/
├── SKILL.md            ← 被导入为 1 个预设
├── references/
│   └── template.md     ← 导入时忽略（不拼入提示词、不落盘）
└── scripts/
    └── render.py       ← 不执行、不导入
```

一个 ZIP 中可以包含多个子目录、每个子目录各一个 `SKILL.md`，会全部导入为独立预设；
其中个别 skill 不合法（空正文、提示词超过 4000 字等）会被跳过并汇报原因，不影响其它合法 skill。

## 3. frontmatter 字段

仅支持以下简单字段；未知字段（如 `license`、`allowed-tools`、`metadata` 等）会被安全忽略。

| 字段 | 键名 | 说明 |
|---|---|---|
| 名称 | `name` | 可选；最长 40 字，超出会截断。缺省取正文首个 `# 标题`，再缺省取文件名/父目录名（`SKILL.md` 无信息时为「导入技能」） |
| 简介 | `description` | 可选；支持单行、引号、`|` / `>` 块标量；缺省取正文首段非标题文字，最长 200 字 |
| 温度 | `temperature` / `temp` | 可选，0–2；非法/越界值回退为空（使用全局设置） |
| 最大输出 | `max_tokens` / `maxTokens` | 可选，64–4096；非法/越界值回退为空 |
| 默认工具 | `default_tools` / `defaultTools` / `tools` | 可选；支持 `[a, b]`、逗号分隔或 `- item` 块列表。识别 `calculator` / `datetime` / `web_search` / `knowledge_search` 及中文别名（计算器/日期时间/搜索/知识库检索等）；未指定或全部无法识别时默认启用全部内置工具 |

- **系统提示词** = 去掉 frontmatter 后的 Markdown 正文（trim 后），上限沿用现有预设的 **4000 字**；超过会拒绝导入并提示当前字数，不会静默截断。
- **只导入提示词与推荐参数**：不绑定默认知识库（`knowledgeBaseId = null`）、不执行任何脚本、不读取 `references/` 或其它文件；`allowed-tools` 等其它生态字段不会映射为可执行能力。
- 导入后的预设 `builtIn = false`，id 为新 UUID。
- 提示词来自他人内容，可能包含引导模型偏离的指令；导入后可在「编辑」中检查正文再使用。

## 4. 代码位置

| 文件 | 职责 |
|---|---|
| `core/presets/SkillImporter.kt` | 纯 Kotlin 解析：frontmatter、Markdown 正文/标题/简介回退、ZIP 安全读取、工具映射、唯一命名；异常 `SkillImportException` |
| `ui/PresetFragment.kt` | 「导入预设」按钮、系统文件选择器（可多选）、字节读取上限、逐个保存并展示导入/跳过摘要 |
| `core/presets/AssistantPreset.kt`、`core/data/PresetStore.kt` | 复用原有预设模型、校验（名称/提示词/温度/最大 token）与 `presets.json` 持久化，无新存储格式 |
| `test/.../presets/SkillImporterTest.kt` | 19 项 JVM 单测：frontmatter（引号/BOM/CRLF/块标量/块列表/行内数组/未知字段/非法可选值）、回退命名与简介、4000 字上限、空文件/超大/不支持类型、ZIP 单/多 skill、忽略 `__MACOSX` 与资源、单 md 回退、歧义/空 ZIP、部分损坏跳过、损坏 ZIP、重名唯一化 |

## 5. 验证

- 新增 `SkillImporterTest`：19 项通过；全量 `testCpuDebugUnitTest`：294 项通过，0 失败。
- 未执行真机文件选择器导入回归；已随 `PocketAI 0.1.6` 打包并发布 GitHub Release `v0.1.6`。
