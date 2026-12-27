package com.pocketmoe.app.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.presets.AssistantPreset
import com.pocketmoe.app.core.presets.AssistantPresets
import com.pocketmoe.app.core.presets.SkillImporter
import com.pocketmoe.app.core.presets.ToolNames
import com.pocketmoe.app.core.tools.ToolRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID

/** Built-in and custom assistant presets (prompt templates + recommended parameters). */
class PresetFragment : Fragment() {
    private lateinit var listHost: LinearLayout
    private lateinit var status: TextView
    private var loadJob: Job? = null
    private var pendingStatus: Pair<String, Int>? = null
    private val importPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> if (uris.isNotEmpty()) importSkillUris(uris) }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val scroll = ScrollView(ctx).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            clipToPadding = false
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(24))
        }
        scroll.addView(
            root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            ctx.appHeader(
                kicker = "ASSISTANTS",
                title = "预设助手",
                subtitle = "系统提示词与推荐参数 · 只影响后续轮次",
            ),
        )
        status = ctx.label("", 11.5f, COLOR_MUTED).apply {
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 13f)
            setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(10) }
        }
        root.addView(status)
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val newButton = ctx.label("＋ 新建预设", 12f, android.graphics.Color.WHITE, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY, 100f)
            setPadding(ctx.dp(14), ctx.dp(9), ctx.dp(14), ctx.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { editPreset(null) }
        }
        actionRow.addView(newButton)
        val importButton = ctx.label("导入预设", 12f, COLOR_PRIMARY_DARK, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 100f)
            setPadding(ctx.dp(14), ctx.dp(9), ctx.dp(14), ctx.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { importPicker.launch(arrayOf("*/*")) }
        }
        actionRow.addView(importButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = ctx.dp(8) })
        root.addView(actionRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ctx.dp(6) })
        root.addView(
            ctx.label(
                "导入提示词型 skill：SKILL.md / .md / .txt（可选 YAML frontmatter），或包含 SKILL.md 的 ZIP 技能包；只导入提示词与推荐参数，不执行脚本。",
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, 0, 0, ctx.dp(8)) },
        )
        listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listHost)
        return scroll
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refresh()
    }

    private fun refresh() {
        val ctx = context ?: return
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val presets = withContext(Dispatchers.IO) {
                runCatching { ctx.appContainer.presetStore.list() }.getOrDefault(emptyList())
            }
            if (!isAdded || view == null) return@launch
            render(ctx, presets)
        }
    }

    private fun render(ctx: Context, presets: List<AssistantPreset>) {
        listHost.removeAllViews()
        status.text = getString(
            com.pocketmoe.app.R.string.preset_list_summary,
            presets.size,
        )
        status.setTextColor(COLOR_MUTED)
        pendingStatus?.let { (text, color) ->
            status.text = text
            status.setTextColor(color)
            pendingStatus = null
        }
        for (preset in presets) {
            val card = ctx.card().apply {
                setPadding(ctx.dp(13), ctx.dp(11), ctx.dp(13), ctx.dp(10))
            }
            val head = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(
                ctx.label(preset.name, 14.5f, COLOR_TEXT, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            head.addView(
                ctx.pill(
                    when {
                        preset.id == AssistantPresets.GENERAL_ID -> "默认"
                        preset.builtIn -> "内置"
                        else -> "自定义"
                    },
                    if (preset.builtIn) PillTone.GREEN else PillTone.BLUE,
                ),
            )
            card.addView(head)
            if (preset.description.isNotBlank()) {
                card.addView(
                    ctx.label(preset.description, 11f, COLOR_MUTED).apply {
                        setPadding(0, ctx.dp(4), 0, 0)
                    },
                )
            }
            val detail = buildString {
                append("提示词 ${preset.systemPrompt.length} 字")
                preset.temperature?.let { append(" · temp $it") }
                preset.maxTokens?.let { append(" · max $it") }
                if (preset.defaultTools.isNotEmpty()) {
                    append(" · 工具 ").append(preset.defaultTools.joinToString("/") { toolShortName(it) })
                }
                preset.knowledgeBaseId?.let { append(" · 默认知识库") }
            }
            card.addView(
                ctx.label(detail, 10f, COLOR_SUBTLE).apply {
                    setPadding(0, ctx.dp(4), 0, ctx.dp(6))
                },
            )
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actions.addView(presetChip(ctx, "编辑") { editPreset(preset) })
            actions.addView(presetChip(ctx, "复制", COLOR_PRIMARY_DARK) {
                val copied = AssistantPresets.copyOf(preset, ctx.appContainer.presetStore.list())
                val saved = ctx.appContainer.presetStore.save(copied)
                setStatus(if (saved) "已复制为「${copied.name}」" else "复制失败", if (saved) COLOR_PRIMARY else COLOR_ERROR)
                refresh()
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) })
            if (preset.id != AssistantPresets.GENERAL_ID && !preset.builtIn) {
                actions.addView(presetChip(ctx, "删除", COLOR_ERROR) {
                    confirmDelete(ctx, preset)
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = ctx.dp(6) })
            }
            card.addView(actions)
            listHost.addView(card)
        }
    }

    private fun presetChip(ctx: Context, text: String, color: Int = COLOR_PRIMARY_DARK, onClick: () -> Unit): TextView =
        ctx.label(text, 11.5f, color, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 100f)
            setPadding(ctx.dp(11), ctx.dp(6), ctx.dp(11), ctx.dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun toolShortName(tool: String): String = when (tool) {
        ToolNames.CALCULATOR -> "计算"
        ToolNames.DATETIME -> "时间"
        ToolNames.WEB_SEARCH -> "搜索"
        ToolNames.KNOWLEDGE_SEARCH -> "知识库"
        else -> tool
    }

    private fun editPreset(existing: AssistantPreset?) {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val bases = withContext(Dispatchers.IO) {
                runCatching { ctx.appContainer.knowledgeStore.listBases() }.getOrDefault(emptyList())
            }
            if (!isAdded || view == null) return@launch
            showEditDialog(ctx, existing, bases)
        }
    }

    private fun showEditDialog(
        ctx: Context,
        existing: AssistantPreset?,
        bases: List<com.pocketmoe.app.core.rag.KnowledgeBase>,
    ) {
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(4))
        }
        fun input(value: String, hint: String, singleLine: Boolean = true, type: Int = InputType.TYPE_CLASS_TEXT): EditText =
            EditText(ctx).apply {
                setText(value)
                this.hint = hint
                if (singleLine) setSingleLine(true)
                inputType = type
                textSize = 13f
                setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = ctx.dp(6) }
            }
        val nameField = input(existing?.name.orEmpty(), "名称（1–40 字）")
        val descField = input(existing?.description.orEmpty(), "简介（可选）")
        val promptField = input(existing?.systemPrompt.orEmpty(), "系统提示词（≤4000 字）", singleLine = false)
        promptField.minLines = 4
        promptField.maxLines = 8
        val tempField = input(existing?.temperature?.toString().orEmpty(), "Temperature（可选，0–2）", type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val maxField = input(existing?.maxTokens?.toString().orEmpty(), "最大输出 tokens（可选，64–4096）", type = InputType.TYPE_CLASS_NUMBER)
        form.addView(nameField)
        form.addView(descField)
        form.addView(promptField)
        form.addView(tempField)
        form.addView(maxField)

        val toolChecks = LinkedHashMap<String, SwitchCompat>()
        for (tool in ToolNames.ALL) {
            val switch = SwitchCompat(ctx).apply {
                text = getString(
                    com.pocketmoe.app.R.string.preset_default_tool,
                    ToolRegistry.displayName(tool),
                )
                textSize = 12.5f
                isChecked = existing == null || (existing.defaultTools.contains(tool))
            }
            toolChecks[tool] = switch
            form.addView(switch)
        }
        var chosenBaseId = existing?.knowledgeBaseId
        val kbLabel = ctx.label(
            "默认知识库：${bases.firstOrNull { it.id == chosenBaseId }?.name ?: "不使用"}",
            12f,
            COLOR_PRIMARY_DARK,
            bold = true,
        ).apply {
            setPadding(ctx.dp(2), ctx.dp(8), 0, ctx.dp(4))
            isClickable = true
            isFocusable = true
        }
        kbLabel.setOnClickListener {
            val names = listOf("不使用") + bases.map { it.name }
            AlertDialog.Builder(ctx)
                .setTitle("默认知识库")
                .setItems(names.toTypedArray()) { _, which ->
                    chosenBaseId = if (which == 0) null else bases[which - 1].id
                    kbLabel.text = getString(
                        com.pocketmoe.app.R.string.preset_default_kb,
                        if (which == 0) getString(com.pocketmoe.app.R.string.preset_kb_none)
                        else bases[which - 1].name,
                    )
                }
                .show()
        }
        form.addView(kbLabel)
        val errorLabel = ctx.label("", 11f, COLOR_ERROR).apply {
            setPadding(0, ctx.dp(4), 0, 0)
        }
        form.addView(errorLabel)

        val scroll = ScrollView(ctx).apply {
            addView(form)
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新建预设" else "编辑预设")
            .setView(scroll)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameField.text.toString().trim()
                val prompt = promptField.text.toString().trim()
                val tempText = tempField.text.toString().trim()
                val maxText = maxField.text.toString().trim()
                val temperature = if (tempText.isEmpty()) null else tempText.toFloatOrNull()
                val maxTokens = if (maxText.isEmpty()) null else maxText.toIntOrNull()
                val error = when {
                    tempText.isNotEmpty() && temperature == null -> "Temperature 必须是数字"
                    maxText.isNotEmpty() && maxTokens == null -> "最大输出必须是整数"
                    else -> AssistantPresets.validate(name, prompt, temperature, maxTokens)
                }
                if (error != null) {
                    errorLabel.text = error
                    return@setOnClickListener
                }
                val preset = AssistantPreset(
                    id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    name = name,
                    description = descField.text.toString().trim().take(200),
                    systemPrompt = prompt,
                    temperature = temperature,
                    maxTokens = maxTokens,
                    defaultTools = toolChecks.filterValues { it.isChecked }.keys.toList(),
                    knowledgeBaseId = chosenBaseId,
                    builtIn = existing?.builtIn ?: false,
                )
                val saved = ctx.appContainer.presetStore.save(preset)
                if (!saved) {
                    errorLabel.text = "保存失败，请检查输入"
                    return@setOnClickListener
                }
                dialog.dismiss()
                setStatus("已保存预设「${preset.name}」", COLOR_PRIMARY)
                refresh()
            }
        }
        dialog.show()
    }

    private fun confirmDelete(ctx: Context, preset: AssistantPreset) {
        if (!isAdded) return
        AlertDialog.Builder(ctx)
            .setTitle("删除预设？")
            .setMessage("「${preset.name}」删除后无法恢复；正在使用它的会话会自动回落到「通用助手」。")
            .setPositiveButton("删除") { _, _ ->
                val deleted = ctx.appContainer.presetStore.delete(preset.id)
                setStatus(
                    if (deleted) "已删除「${preset.name}」" else "内置预设不可删除，可复制后修改",
                    if (deleted) COLOR_PRIMARY else COLOR_WARN,
                )
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // --------------------------------------------------------- skill import

    private fun importSkillUris(uris: List<Uri>) {
        val ctx = context ?: return
        setStatus("正在读取并导入 skill…", COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val imported = ArrayList<String>()
                val failures = ArrayList<String>()
                val existingNames = runCatching {
                    ctx.appContainer.presetStore.list().map { it.name }
                }.getOrDefault(emptyList()).toMutableList()
                for (uri in uris) {
                    val displayName = queryDisplayName(ctx, uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/') ?: "skill.md"
                    try {
                        val bytes = readBytesLimited(ctx, uri, SkillImporter.MAX_INPUT_BYTES)
                        val parsed = SkillImporter.import(displayName, bytes)
                        for (candidate in parsed.presets) {
                            val uniqueName = SkillImporter.uniqueName(candidate.name, existingNames)
                            val saved = ctx.appContainer.presetStore.save(
                                candidate.copy(id = UUID.randomUUID().toString(), name = uniqueName),
                            )
                            if (saved) {
                                imported.add(uniqueName)
                                existingNames.add(uniqueName)
                            } else {
                                failures.add("$displayName（保存失败，请检查名称/提示词长度）")
                            }
                        }
                        for (skip in parsed.skipped) failures.add("$displayName：$skip")
                    } catch (t: Throwable) {
                        failures.add("$displayName：${t.message ?: t.javaClass.simpleName}")
                    }
                }
                imported to failures
            }
            if (!isAdded || view == null) return@launch
            val (imported, failures) = result
            pendingStatus = when {
                imported.isEmpty() -> {
                    "导入失败：${failures.joinToString("；").ifBlank { "没有可导入的 skill" }}"
                        .take(220) to COLOR_ERROR
                }
                failures.isEmpty() -> {
                    "已导入 ${imported.size} 个预设：${imported.joinToString("、")}"
                        .take(160) to COLOR_PRIMARY
                }
                else -> {
                    (
                        "已导入 ${imported.size} 个（${imported.joinToString("、").take(60)}）；" +
                            "跳过 ${failures.size} 项：${failures.joinToString("；").take(90)}"
                        ).take(200) to COLOR_WARN
                }
            }
            refresh()
        }
    }

    private fun readBytesLimited(ctx: Context, uri: Uri, limit: Int): ByteArray {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法打开所选文件")
        input.use { source ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) throw IllegalArgumentException("文件超过 ${limit / 1024} KB 上限")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            } else {
                null
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun setStatus(text: String, color: Int) {
        if (::status.isInitialized) {
            status.text = text
            status.setTextColor(color)
        }
    }
}
