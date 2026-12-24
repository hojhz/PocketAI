package com.pocketmoe.app.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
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
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.rag.KnowledgeBase
import com.pocketmoe.app.core.rag.KnowledgeDocument
import com.pocketmoe.app.core.rag.KnowledgeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Local knowledge bases: create/delete bases, import TXT/MD/DOCX/HTML, paste text, rebuild index. */
class KnowledgeFragment : Fragment() {
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var listHost: LinearLayout
    private lateinit var status: TextView
    private var selectedBaseId: String? = null
    private var loadJob: Job? = null
    private var pendingStatus: Pair<String, Int>? = null
    private val importPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> importUris(uris) }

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
        val header = ctx.appHeader(
            kicker = "LOCAL RAG",
            title = "知识库",
            subtitle = "文档只保存在本机 · 检索结果注入对话并标注来源",
        )
        root.addView(header)
        status = ctx.label("", 11.5f, COLOR_MUTED).apply {
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 13f)
            setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(10) }
        }
        root.addView(status)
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
        val store = ctx.appContainer.knowledgeStore
        val baseId = selectedBaseId
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val bases = withContext(Dispatchers.IO) { runCatching { store.listBases() }.getOrDefault(emptyList()) }
            val documents = if (baseId != null) {
                withContext(Dispatchers.IO) {
                    runCatching { store.listDocuments(baseId) }.getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
            val selected = bases.firstOrNull { it.id == baseId }
            if (baseId != null && selected == null) {
                selectedBaseId = null
                refresh()
                return@launch
            }
            if (!isAdded || view == null) return@launch
            render(ctx, bases, selected, documents)
        }
    }

    private fun render(
        ctx: Context,
        bases: List<KnowledgeBase>,
        selected: KnowledgeBase?,
        documents: List<KnowledgeDocument>,
    ) {
        listHost.removeAllViews()
        if (selected == null) {
            status.text = getString(
                com.pocketmoe.app.R.string.knowledge_count_summary,
                bases.size,
            )
            status.setTextColor(COLOR_MUTED)
            listHost.addView(primaryAction(ctx, "＋ 新建知识库") { showCreateBaseDialog(ctx) })
            if (bases.isEmpty()) {
                listHost.addView(
                    ctx.label(
                        "还没有知识库。新建一个知识库后，可导入 TXT / Markdown / DOCX / HTML 文档或直接粘贴文本；所有切块与索引都在本机完成，不联网。",
                        12f,
                        COLOR_MUTED,
                    ).apply { setPadding(0, ctx.dp(10), 0, 0) },
                )
            }
            if (bases.isNotEmpty()) {
            listHost.addView(ctx.sectionHeader("我的知识库", "${bases.size} 个"))
            for (base in bases) {
                val card = ctx.card().apply {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        selectedBaseId = base.id
                        refresh()
                    }
                }
                card.addView(
                    ctx.label(base.name, 15f, COLOR_TEXT, bold = true),
                )
                card.addView(
                    ctx.label(
                        "${base.documentCount} 个文档 · ${base.chunkCount} 个块 · ${formatSize(base.sizeBytes)}",
                        11f,
                        COLOR_MUTED,
                    ).apply { setPadding(0, ctx.dp(4), 0, 0) },
                )
                listHost.addView(card)
            }
            }
        } else {
            status.text = getString(
                com.pocketmoe.app.R.string.knowledge_detail_summary,
                selected.name,
                selected.documentCount,
                selected.chunkCount,
            )
            status.setTextColor(COLOR_PRIMARY)
            val back = ctx.label("← 返回知识库列表", 12f, COLOR_PRIMARY, bold = true).apply {
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedBaseId = null
                    refresh()
                }
            }
            listHost.addView(back, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) })

            val actionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actionRow.addView(actionChip(ctx, "导入文档") {
                importPicker.launch(arrayOf("*/*"))
            })
            actionRow.addView(actionChip(ctx, "粘贴文本") { showPasteDialog(ctx, selected.id) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) })
            actionRow.addView(actionChip(ctx, "重建索引") { rebuild(ctx, selected.id) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) })
            actionRow.addView(actionChip(ctx, "重命名") {
                showRenameDialog(ctx, selected)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) })
            actionRow.addView(actionChip(ctx, "删除", emphasized = true) {
                confirmDeleteBase(ctx, selected)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) })
            listHost.addView(actionRow)

            listHost.addView(ctx.sectionHeader("文档", "${documents.size} 篇"))
            if (documents.isEmpty()) {
                listHost.addView(
                    ctx.label(
                        "还没有文档。支持 TXT / Markdown / DOCX / HTML；PDF 首版暂不支持。",
                        12f,
                        COLOR_MUTED,
                    ),
                )
            } else {
            for (doc in documents) {
                val card = ctx.card().apply {
                    setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                }
                val head = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                head.addView(
                    ctx.label(doc.name, 13.5f, COLOR_TEXT, bold = true).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                head.addView(
                    ctx.label("删除", 11.5f, COLOR_ERROR, bold = true).apply {
                        setPadding(ctx.dp(10), ctx.dp(2), ctx.dp(2), ctx.dp(2))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { confirmDeleteDocument(ctx, selected.id, doc) }
                    },
                )
                card.addView(head)
                card.addView(
                    ctx.label(
                        "${formatSize(doc.sizeBytes)} · ${doc.charCount} 字符 · ${doc.chunkCount} 个块",
                        10.5f,
                        COLOR_MUTED,
                    ).apply { setPadding(0, ctx.dp(3), 0, 0) },
                )
                listHost.addView(card)
            }
            }
        }
        pendingStatus?.let { (text, color) ->
            status.text = text
            status.setTextColor(color)
            pendingStatus = null
        }
    }

    private fun primaryAction(ctx: Context, text: String, onClick: () -> Unit): TextView =
        ctx.label(text, 12f, android.graphics.Color.WHITE, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY, 100f)
            setPadding(ctx.dp(14), ctx.dp(9), ctx.dp(14), ctx.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }
        }

    private fun actionChip(
        ctx: Context,
        text: String,
        emphasized: Boolean = false,
        onClick: () -> Unit,
    ): TextView = ctx.label(
        text,
        11.5f,
        if (emphasized) COLOR_ERROR else COLOR_PRIMARY_DARK,
        bold = true,
    ).apply {
        background = ctx.roundedDrawable(
            if (emphasized) COLOR_ERROR_SOFT else COLOR_PRIMARY_SOFT,
            100f,
        )
        setPadding(ctx.dp(11), ctx.dp(6), ctx.dp(11), ctx.dp(6))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun showCreateBaseDialog(ctx: Context) {
        if (!isAdded) return
        val input = EditText(ctx).apply {
            hint = "知识库名称（最长 40 字）"
            setSingleLine(true)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("新建知识库")
            .setView(input)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    setStatus("名称不能为空", COLOR_ERROR)
                    return@setPositiveButton
                }
                runMutation(ctx) {
                    val base = ctx.appContainer.knowledgeStore.createBase(name)
                    selectedBaseId = base.id
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenameDialog(ctx: Context, base: KnowledgeBase) {
        if (!isAdded) return
        val input = EditText(ctx).apply {
            setText(base.name)
            setSingleLine(true)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("重命名知识库")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    setStatus("名称不能为空", COLOR_ERROR)
                    return@setPositiveButton
                }
                runMutation(ctx) {
                    ctx.appContainer.knowledgeStore.renameBase(base.id, name)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPasteDialog(ctx: Context, baseId: String) {
        if (!isAdded) return
        val input = EditText(ctx).apply {
            hint = "粘贴文本内容…"
            textSize = 13f
            minLines = 6
            maxLines = 12
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("粘贴文本到知识库")
            .setView(input)
            .setPositiveButton("导入") { _, _ ->
                val text = input.text.toString()
                if (text.isBlank()) {
                    setStatus("文本为空", COLOR_ERROR)
                    return@setPositiveButton
                }
                val name = "粘贴文本-${java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US).format(java.util.Date())}.txt"
                runMutation(ctx, "正在切块并建立索引…") {
                    ctx.appContainer.knowledgeStore.addDocument(
                        baseId = baseId,
                        name = name,
                        mimeType = "text/plain",
                        bytes = text.toByteArray(Charsets.UTF_8),
                    )
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rebuild(ctx: Context, baseId: String) {
        runMutation(ctx, "正在重建索引…") {
            ctx.appContainer.knowledgeStore.rebuildIndex(baseId)
        }
    }

    private fun confirmDeleteBase(ctx: Context, base: KnowledgeBase) {
        if (!isAdded) return
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("删除知识库？")
            .setMessage("将同时删除「${base.name}」的所有文档副本与索引，无法恢复。")
            .setPositiveButton("删除") { _, _ ->
                runMutation(ctx, "正在删除知识库…") {
                    ctx.appContainer.knowledgeStore.deleteBase(base.id)
                    selectedBaseId = null
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteDocument(ctx: Context, baseId: String, doc: KnowledgeDocument) {
        if (!isAdded) return
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("删除文档？")
            .setMessage(doc.name)
            .setPositiveButton("删除") { _, _ ->
                runMutation(ctx) {
                    ctx.appContainer.knowledgeStore.deleteDocument(doc.id)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ctx = context ?: return
        val baseId = selectedBaseId ?: return
        val resolver = ctx.contentResolver
        setStatus("正在导入 ${uris.size} 个文档…", COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            val (imported, failures) = withContext(Dispatchers.IO) {
                runCatching {
            var imported = 0
            val failures = mutableListOf<String>()
            for (uri in uris) {
                val name = queryDisplayName(ctx, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document.txt"
                if (!KnowledgeText.isSupported(name, resolver.getType(uri).orEmpty())) {
                    failures += "$name（不支持的格式）"
                    continue
                }
                try {
                    val bytes = readBytesLimited(ctx, uri, KnowledgeText.MAX_FILE_BYTES)
                    ctx.appContainer.knowledgeStore.addDocument(
                        baseId = baseId,
                        name = name,
                        mimeType = resolver.getType(uri).orEmpty(),
                        bytes = bytes,
                    )
                    imported += 1
                } catch (t: Throwable) {
                    failures += "$name（${t.message ?: t.javaClass.simpleName}）"
                }
            }
                    imported to failures
                }.getOrElse { error ->
                    0 to listOf("导入失败：${error.message ?: error.javaClass.simpleName}")
                }
            }
            if (!isAdded || view == null) return@launch
            pendingStatus = if (failures.isEmpty()) {
                "已导入 $imported 个文档" to COLOR_PRIMARY
            } else {
                "已导入 $imported 个；失败：${failures.joinToString("；").take(160)}" to COLOR_WARN
            }
            refresh()
        }
    }

    private fun readBytesLimited(ctx: Context, uri: Uri, limit: Long): ByteArray {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法打开文件")
        input.use { source ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) throw IllegalArgumentException("文件超过 ${limit / (1024 * 1024)} MB 上限")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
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

    private fun runMutation(ctx: Context, busyText: String = "正在处理…", block: () -> Unit) {
        setStatus(busyText, COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { block() }
            }
            if (!isAdded || view == null) return@launch
            result.onFailure { error ->
                pendingStatus = "失败：${error.message ?: error.javaClass.simpleName}" to COLOR_ERROR
            }
            result.onSuccess {
                pendingStatus = "完成" to COLOR_PRIMARY
            }
            refresh()
        }
    }

    private fun setStatus(text: String, color: Int) {
        if (::status.isInitialized) {
            status.text = text
            status.setTextColor(color)
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(java.util.Locale.US, bytes / 1024.0)
        else -> "$bytes B"
    }
}
