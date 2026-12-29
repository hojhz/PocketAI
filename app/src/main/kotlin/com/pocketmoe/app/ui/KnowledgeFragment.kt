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
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.rag.KnowledgeBase
import com.pocketmoe.app.core.rag.KnowledgeDocument
import com.pocketmoe.app.core.rag.KnowledgeText
import com.pocketmoe.app.core.rag.RemoteBinding
import com.pocketmoe.app.core.rag.RemoteConnector
import com.pocketmoe.app.core.rag.RemoteProvider
import com.pocketmoe.app.core.rag.RemoteSearchRequest
import com.pocketmoe.app.core.rag.RetrievalOutcome
import com.pocketmoe.app.core.rag.RetrievalTuning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Knowledge bases: local create/import/paste/rebuild plus optional bindings to remote
 * knowledge services (Dify / FastGPT / RAGFlow / generic HTTP JSON), retrieval testing
 * and retrieval-tuning controls.
 */
class KnowledgeFragment : Fragment() {
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var listHost: LinearLayout
    private lateinit var status: TextView
    private var selectedBaseId: String? = null
    private var loadJob: Job? = null
    private var pendingStatus: Pair<String, Int>? = null
    private data class LoadedState(
        val bases: List<KnowledgeBase>,
        val documents: List<KnowledgeDocument>,
        val bindings: List<RemoteBinding>,
        val connectors: List<RemoteConnector>,
    )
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
            kicker = "LOCAL + REMOTE RAG",
            title = "知识库",
            subtitle = "本地文档可选绑定远程知识库 · 融合检索并标注来源",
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
            val state = withContext(Dispatchers.IO) {
                LoadedState(
                    bases = runCatching { store.listBases() }.getOrDefault(emptyList()),
                    documents = if (baseId != null) {
                        runCatching { store.listDocuments(baseId) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    },
                    bindings = runCatching { ctx.appContainer.remoteKnowledgeStore.listBindings() }
                        .getOrDefault(emptyList()),
                    connectors = runCatching { ctx.appContainer.remoteKnowledgeStore.listConnectors() }
                        .getOrDefault(emptyList()),
                )
            }
            val selected = state.bases.firstOrNull { it.id == baseId }
            if (baseId != null && selected == null) {
                selectedBaseId = null
                refresh()
                return@launch
            }
            if (!isAdded || view == null) return@launch
            render(ctx, state, selected)
        }
    }

    private fun render(
        ctx: Context,
        state: LoadedState,
        selected: KnowledgeBase?,
    ) {
        val bases = state.bases
        val documents = state.documents
        val bindings = state.bindings
        val connectors = state.connectors
        listHost.removeAllViews()
        if (selected == null) {
            status.text = getString(
                com.pocketmoe.app.R.string.knowledge_count_summary,
                bases.size,
            ) + " · 远程绑定 ${bindings.size} 个"
            status.setTextColor(COLOR_MUTED)
            listHost.addView(primaryAction(ctx, "＋ 新建知识库") { showCreateBaseDialog(ctx) })
            if (bases.isEmpty()) {
                listHost.addView(
                    ctx.label(
                        "还没有知识库。新建后可以导入 TXT / Markdown / DOCX / HTML 文档、粘贴文本，本地切块与索引不联网；每个知识库还可以绑定一个或多个远程知识库，一起参与检索。",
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
                        "${base.documentCount} 个文档 · ${base.chunkCount} 个块 · ${formatSize(base.sizeBytes)}" +
                            remoteBadge(bindings, base.id),
                        11f,
                        COLOR_MUTED,
                    ).apply { setPadding(0, ctx.dp(4), 0, 0) },
                )
                listHost.addView(card)
            }
            }
            if (connectors.isNotEmpty()) {
                listHost.addView(ctx.sectionHeader("远程服务", "${connectors.size} 个"))
                for (connector in connectors) {
                    val card = ctx.card().apply {
                        setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                    }
                    card.addView(ctx.label(connector.name, 14f, COLOR_TEXT, bold = true))
                    card.addView(
                        ctx.label(
                            "${connector.provider.label} · ${connector.baseUrl} · 密钥${if (connector.hasApiKey) "已配置" else "未配置"}",
                            10.5f,
                            COLOR_MUTED,
                        ).apply {
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            setPadding(0, ctx.dp(3), 0, ctx.dp(6))
                        },
                    )
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(actionChip(ctx, "编辑") { showConnectorDialog(ctx, null, connector) })
                    row.addView(actionChip(ctx, "删除", emphasized = true) {
                        confirmDeleteConnector(ctx, connector, bindings)
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = ctx.dp(6) })
                    card.addView(row)
                    listHost.addView(card)
                }
            }
            if (bases.isNotEmpty()) {
                listHost.addView(
                    ctx.label(
                        "提示：进入任意知识库，可绑定 Dify / FastGPT / RAGFlow 或通用 HTTP JSON 远程知识库；绑定后该库检索会同时查询本地与远程，并用 RRF 融合排序。",
                        11f,
                        COLOR_MUTED,
                    ).apply { setPadding(0, ctx.dp(8), 0, 0) },
                )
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

            val remoteRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ctx.dp(6), 0, 0)
            }
            remoteRow.addView(actionChip(ctx, "＋ 绑定远程知识库") { showBindRemoteDialog(ctx, selected) })
            remoteRow.addView(actionChip(ctx, "检索测试") { showRetrievalTestDialog(ctx, selected) },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = ctx.dp(6) })
            remoteRow.addView(actionChip(ctx, "检索调优") { showTuningDialog(ctx) },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = ctx.dp(6) })
            listHost.addView(remoteRow)

            val baseBindings = bindings.filter { it.baseId == selected.id }
            listHost.addView(ctx.sectionHeader("远程知识库", "${baseBindings.size} 个绑定"))
            if (baseBindings.isEmpty()) {
                listHost.addView(
                    ctx.label(
                        "未绑定远程知识库。绑定后，检索会同时查询本地文档与远程知识库，并按加权 RRF 融合排序；单个远程源失败不影响本地结果。",
                        12f,
                        COLOR_MUTED,
                    ),
                )
            } else {
                for (binding in baseBindings) {
                    val connector = connectors.firstOrNull { it.id == binding.connectorId }
                    val card = ctx.card().apply {
                        setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                    }
                    val head = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    head.addView(
                        ctx.label(binding.remoteName.ifBlank { binding.remoteBaseId.ifBlank { "远程知识库" } }, 13.5f, COLOR_TEXT, bold = true)
                            .apply {
                                maxLines = 2
                                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            },
                    )
                    head.addView(
                        ctx.label(
                            if (binding.enabled) "已启用" else "已停用",
                            10.5f,
                            if (binding.enabled) COLOR_PRIMARY else COLOR_MUTED,
                            bold = true,
                        ),
                    )
                    card.addView(head)
                    card.addView(
                        ctx.label(
                            buildString {
                                append(connector?.provider?.label ?: "连接已删除")
                                append(" · ").append(connector?.name ?: binding.connectorId.take(8))
                                append("\n远程 ID：").append(binding.remoteBaseId.ifBlank { "（不适用）" })
                                append(" · Top ").append(binding.topK)
                                append(" · 阈值 ").append("%.2f".format(Locale.US, binding.scoreThreshold))
                                append(" · 权重 ").append("%.2f".format(Locale.US, binding.weight))
                            },
                            10.5f,
                            COLOR_MUTED,
                        ).apply { setPadding(0, ctx.dp(4), 0, ctx.dp(2)) },
                    )
                    val testInfo = binding.lastTestAt?.let { at ->
                        val time = java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US).format(java.util.Date(at))
                        "上次测试 $time · ${if (binding.lastTestOk == true) "成功" else "失败"}" +
                            binding.lastTestMessage.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    } ?: "尚未测试连接"
                    card.addView(
                        ctx.label(testInfo, 10.5f, if (binding.lastTestOk == false) COLOR_ERROR else COLOR_MUTED)
                            .apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END },
                    )
                    val actions = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, ctx.dp(6), 0, 0)
                    }
                    actions.addView(actionChip(ctx, "测试连接") { testBinding(ctx, binding) })
                    actions.addView(actionChip(ctx, if (binding.enabled) "停用" else "启用") {
                        toggleBinding(ctx, binding)
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = ctx.dp(6) })
                    actions.addView(actionChip(ctx, "解绑", emphasized = true) {
                        confirmUnbind(ctx, binding)
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = ctx.dp(6) })
                    card.addView(actions)
                    listHost.addView(card)
                }
            }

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
            .setMessage("将同时删除「${base.name}」的所有文档副本、索引与远程绑定，无法恢复；远程服务端数据不受影响。")
            .setPositiveButton("删除") { _, _ ->
                runMutation(ctx, "正在删除知识库…") {
                    ctx.appContainer.knowledgeStore.deleteBase(base.id)
                    ctx.appContainer.remoteKnowledgeStore.deleteBindingsForBase(base.id)
                    ctx.appContainer.knowledgeRetriever.clearCache()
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

    // ------------------------------------------------------------ remote knowledge

    private fun remoteBadge(bindings: List<RemoteBinding>, baseId: String): String {
        val count = bindings.count { it.baseId == baseId && it.enabled }
        return if (count > 0) " · 远程 $count 源" else ""
    }

    private fun dialogInput(
        ctx: Context,
        hint: String,
        value: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
    ): EditText = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        setSingleLine(true)
        textSize = 13f
        this.inputType = inputType
        setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
    }

    private fun numericInputType(): Int =
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

    private fun dialogFieldLabel(ctx: Context, text: String, error: Boolean = false): TextView =
        ctx.label(text, 11f, if (error) COLOR_ERROR else COLOR_MUTED).apply {
            setPadding(0, ctx.dp(8), 0, 0)
        }

    private fun showBindRemoteDialog(ctx: Context, base: KnowledgeBase) {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch {
            val connectors = withContext(Dispatchers.IO) {
                runCatching { ctx.appContainer.remoteKnowledgeStore.listConnectors() }
                    .getOrDefault(emptyList())
            }
            if (!isAdded || view == null) return@launch
            if (connectors.isEmpty()) {
                AlertDialog.Builder(ctx)
                    .setTitle("还没有远程服务")
                    .setMessage(
                        "请先添加一个远程知识库服务（Dify / FastGPT / RAGFlow 或通用 HTTP JSON）。" +
                            "API Key 只保存在本机，不进入备份。",
                    )
                    .setPositiveButton("添加服务") { _, _ -> showConnectorDialog(ctx, base, null) }
                    .setNegativeButton("取消", null)
                    .show()
                return@launch
            }
            val pad = ctx.dp(14)
            val form = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, ctx.dp(4), pad, ctx.dp(4))
            }
            form.addView(
                ctx.label("目标本地知识库：${base.name}", 11.5f, COLOR_MUTED, bold = true),
            )
            form.addView(dialogFieldLabel(ctx, "远程服务连接"))
            val connectorSpinner = Spinner(ctx).apply {
                adapter = ArrayAdapter(
                    ctx,
                    android.R.layout.simple_spinner_item,
                    connectors.map { "${it.name}（${it.provider.label}）" },
                ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            }
            form.addView(connectorSpinner)
            form.addView(dialogFieldLabel(ctx, "远程知识库 ID（Dify 数据集 ID / FastGPT datasetId / RAGFlow 数据集 ID；知渊填知识库 ID 或名称，如 kb_default / 默认知识库，可留空；通用接口可留空）"))
            val remoteIdInput = dialogInput(ctx, "远程知识库 ID")
            form.addView(remoteIdInput)
            form.addView(dialogFieldLabel(ctx, "显示名称（可选，默认使用连接名）"))
            val nameInput = dialogInput(ctx, "显示名称")
            form.addView(nameInput)
            form.addView(dialogFieldLabel(ctx, "单源 Top K（1-20）"))
            val topKInput = dialogInput(ctx, "6", "6", numericInputType())
            form.addView(topKInput)
            form.addView(dialogFieldLabel(ctx, "远程相似度阈值（0-1，按提供方分数过滤）"))
            val thresholdInput = dialogInput(ctx, "0.20", "0.20", numericInputType())
            form.addView(thresholdInput)
            form.addView(dialogFieldLabel(ctx, "融合权重（0.05-5，越大越优先保留该远程源结果）"))
            val weightInput = dialogInput(ctx, "1.0", "1.0", numericInputType())
            form.addView(weightInput)
            val errorView = ctx.label("", 11f, COLOR_ERROR).apply {
                visibility = View.GONE
                setPadding(0, ctx.dp(8), 0, 0)
            }
            form.addView(errorView)
            val dialog = AlertDialog.Builder(ctx)
                .setTitle("绑定远程知识库")
                .setView(ScrollView(ctx).apply { addView(form) })
                .setPositiveButton("测试并绑定", null)
                .setNegativeButton("取消", null)
                .setNeutralButton("新增服务", null)
                .create()
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                showConnectorDialog(ctx, base, null)
            }
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val connector = connectors.getOrNull(connectorSpinner.selectedItemPosition)
                if (connector == null) {
                    errorView.text = "请选择远程服务"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val remoteId = remoteIdInput.text.toString().trim()
                if (connector.provider in setOf(RemoteProvider.DIFY, RemoteProvider.FASTGPT, RemoteProvider.RAGFLOW) &&
                    remoteId.isEmpty()
                ) {
                    errorView.text = "请填写远程知识库 ID（${connector.provider.label} 必填）"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val topK = topKInput.text.toString().trim().toIntOrNull() ?: 6
                val threshold = thresholdInput.text.toString().trim().toDoubleOrNull() ?: 0.20
                val weight = weightInput.text.toString().trim().toDoubleOrNull() ?: 1.0
                if (topK !in 1..20) {
                    errorView.text = "Top K 需在 1..20 之间"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (threshold !in 0.0..1.0) {
                    errorView.text = "阈值需在 0..1 之间"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (weight !in 0.05..5.0) {
                    errorView.text = "权重需在 0.05..5 之间"
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                errorView.visibility = View.GONE
                positive.isEnabled = false
                errorView.text = "正在测试连接并绑定…"
                errorView.setTextColor(COLOR_MUTED)
                errorView.visibility = View.VISIBLE
                val displayName = nameInput.text.toString().trim().ifBlank { connector.name }
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val full = ctx.appContainer.remoteKnowledgeStore.getConnector(connector.id)
                                ?: throw IllegalStateException("远程服务配置不存在，请重新编辑保存")
                            val response = ctx.appContainer.remoteKnowledgeClient.retrieve(
                                RemoteSearchRequest(
                                    provider = full.provider,
                                    baseUrl = full.baseUrl,
                                    apiKey = full.apiKey,
                                    remoteBaseId = remoteId,
                                    query = "测试",
                                    topK = 1,
                                    scoreThreshold = 0.0,
                                    timeoutMs = 8_000,
                                ),
                            )
                            val saved = ctx.appContainer.remoteKnowledgeStore.saveBinding(
                                RemoteBinding(
                                    id = "",
                                    baseId = base.id,
                                    connectorId = connector.id,
                                    remoteBaseId = remoteId,
                                    remoteName = displayName,
                                    enabled = true,
                                    topK = topK,
                                    scoreThreshold = threshold,
                                    weight = weight,
                                    timeoutMs = 8_000,
                                    lastTestAt = System.currentTimeMillis(),
                                    lastTestOk = true,
                                    lastTestMessage = "连接成功 · 返回 ${response.hits.size} 条",
                                ),
                            )
                            ctx.appContainer.knowledgeRetriever.clearCache()
                            saved
                        }
                    }
                    if (!isAdded || view == null) {
                        dialog.dismiss()
                        return@launch
                    }
                    result.onSuccess { saved ->
                        dialog.dismiss()
                        pendingStatus = "已绑定远程知识库：${saved.remoteName}" to COLOR_PRIMARY
                        refresh()
                    }.onFailure { error ->
                        positive.isEnabled = true
                        errorView.setTextColor(COLOR_ERROR)
                        errorView.text = "连接失败：${error.message ?: error.javaClass.simpleName}"
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun showConnectorDialog(
        ctx: Context,
        base: KnowledgeBase?,
        existing: RemoteConnector?,
    ) {
        if (!isAdded) return
        val providers = RemoteProvider.values()
        val pad = ctx.dp(14)
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, ctx.dp(4), pad, ctx.dp(4))
        }
        form.addView(dialogFieldLabel(ctx, "连接名称"))
        val nameInput = dialogInput(ctx, "如：公司 Dify", existing?.name.orEmpty())
        form.addView(nameInput)
        form.addView(dialogFieldLabel(ctx, "平台类型"))
        val providerSpinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(
                ctx,
                android.R.layout.simple_spinner_item,
                providers.map { it.label },
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val current = providers.indexOf(existing?.provider ?: RemoteProvider.DIFY)
            if (current >= 0) setSelection(current)
        }
        form.addView(providerSpinner)
        form.addView(dialogFieldLabel(ctx, "服务地址"))
        val urlInput = dialogInput(
            ctx,
            "https://api.dify.ai/v1 或 http://192.168.5.2:18760",
            existing?.baseUrl.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        form.addView(urlInput)
        form.addView(dialogFieldLabel(ctx, "API Key（${if (existing?.hasApiKey == true) "留空保留现有密钥" else "仅存本机，不进入备份"}）"))
        val keyInput = dialogInput(
            ctx,
            "API Key",
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        form.addView(keyInput)
        form.addView(
            ctx.label(
                "地址说明：Dify 填到 /v1；FastGPT / RAGFlow / 知渊填服务根地址（知渊如 http://192.168.5.2:18760，不含 /api/search，填完整地址也会自动处理）；通用 HTTP JSON 填完整检索地址（POST）。支持 https:// 与 http:// 局域网地址（HTTP 为明文传输，建议仅在可信网络使用）；请求不带密钥时 API Key 可留空。",
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, ctx.dp(8), 0, 0) },
        )
        val errorView = ctx.label("", 11f, COLOR_ERROR).apply {
            visibility = View.GONE
            setPadding(0, ctx.dp(8), 0, 0)
        }
        form.addView(errorView)
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新增远程服务" else "编辑远程服务")
            .setView(ScrollView(ctx).apply { addView(form) })
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive.setOnClickListener {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                errorView.text = "连接名称不能为空"
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val provider = providers.getOrNull(providerSpinner.selectedItemPosition) ?: RemoteProvider.GENERIC
            val baseUrl = urlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            errorView.visibility = View.GONE
            positive.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val saved = ctx.appContainer.remoteKnowledgeStore.saveConnector(
                            RemoteConnector(
                                id = existing?.id.orEmpty(),
                                name = name,
                                provider = provider,
                                baseUrl = baseUrl,
                                apiKey = key.takeIf { it.isNotEmpty() },
                                createdAt = existing?.createdAt ?: 0L,
                                hasApiKey = existing?.hasApiKey ?: false,
                            ),
                        )
                        ctx.appContainer.knowledgeRetriever.clearCache()
                        saved
                    }
                }
                if (!isAdded || view == null) {
                    dialog.dismiss()
                    return@launch
                }
                result.onSuccess { saved ->
                    dialog.dismiss()
                    pendingStatus = "已保存远程服务：${saved.name}" to COLOR_PRIMARY
                    refresh()
                    if (base != null) showBindRemoteDialog(ctx, base)
                }.onFailure { error ->
                    positive.isEnabled = true
                    errorView.text = "保存失败：${error.message ?: error.javaClass.simpleName}"
                    errorView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun confirmDeleteConnector(
        ctx: Context,
        connector: RemoteConnector,
        bindings: List<RemoteBinding>,
    ) {
        if (!isAdded) return
        val bound = bindings.count { it.connectorId == connector.id }
        AlertDialog.Builder(ctx)
            .setTitle("删除远程服务？")
            .setMessage(
                "删除「${connector.name}」将同时解除 $bound 个知识库对它的绑定，并删除本机保存的 API Key；" +
                    "远程服务端的数据不会受影响。",
            )
            .setPositiveButton("删除") { _, _ ->
                runMutation(ctx, "正在删除远程服务…") {
                    ctx.appContainer.remoteKnowledgeStore.deleteConnector(connector.id)
                    ctx.appContainer.knowledgeRetriever.clearCache()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testBinding(ctx: Context, binding: RemoteBinding) {
        if (!isAdded) return
        setStatus("正在测试「${binding.remoteName}」…", COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val connector = ctx.appContainer.remoteKnowledgeStore.getConnector(binding.connectorId)
                        ?: throw IllegalStateException("远程服务配置不存在")
                    val started = System.nanoTime()
                    val response = ctx.appContainer.remoteKnowledgeClient.retrieve(
                        RemoteSearchRequest(
                            provider = connector.provider,
                            baseUrl = connector.baseUrl,
                            apiKey = connector.apiKey,
                            remoteBaseId = binding.remoteBaseId,
                            query = "测试",
                            topK = 1,
                            scoreThreshold = 0.0,
                            timeoutMs = binding.timeoutMs.coerceIn(1_000, 30_000),
                        ),
                    )
                    val ms = (System.nanoTime() - started) / 1_000_000L
                    val message = "连接成功 · 返回 ${response.hits.size} 条 · ${ms} ms"
                    ctx.appContainer.remoteKnowledgeStore.saveBinding(
                        binding.copy(
                            lastTestAt = System.currentTimeMillis(),
                            lastTestOk = true,
                            lastTestMessage = message,
                        ),
                    )
                    ctx.appContainer.knowledgeRetriever.clearCache()
                    message
                }
            }
            if (!isAdded || view == null) return@launch
            result.onFailure { error ->
                val message = "连接失败：${error.message ?: error.javaClass.simpleName}".take(200)
                withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.appContainer.remoteKnowledgeStore.saveBinding(
                            binding.copy(
                                lastTestAt = System.currentTimeMillis(),
                                lastTestOk = false,
                                lastTestMessage = message,
                            ),
                        )
                        ctx.appContainer.knowledgeRetriever.clearCache()
                    }
                }
            }
            pendingStatus = result.fold(
                { it to COLOR_PRIMARY },
                { "连接失败：${it.message ?: it.javaClass.simpleName}".take(200) to COLOR_ERROR },
            )
            refresh()
        }
    }

    private fun toggleBinding(ctx: Context, binding: RemoteBinding) {
        if (!isAdded) return
        runMutation(ctx, if (binding.enabled) "正在停用远程源…" else "正在启用远程源…") {
            val latest = ctx.appContainer.remoteKnowledgeStore.getBinding(binding.id) ?: binding
            ctx.appContainer.remoteKnowledgeStore.saveBinding(latest.copy(enabled = !latest.enabled))
            ctx.appContainer.knowledgeRetriever.clearCache()
        }
    }

    private fun confirmUnbind(ctx: Context, binding: RemoteBinding) {
        if (!isAdded) return
        AlertDialog.Builder(ctx)
            .setTitle("解绑远程知识库？")
            .setMessage("将解除「${binding.remoteName.ifBlank { binding.remoteBaseId }}」与此本地知识库的绑定；不会删除远程服务本身或其数据。")
            .setPositiveButton("解绑") { _, _ ->
                runMutation(ctx, "正在解绑…") {
                    ctx.appContainer.remoteKnowledgeStore.deleteBinding(binding.id)
                    ctx.appContainer.knowledgeRetriever.clearCache()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------ retrieval test / tuning

    private fun showRetrievalTestDialog(ctx: Context, base: KnowledgeBase) {
        if (!isAdded) return
        val pad = ctx.dp(14)
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, ctx.dp(4), pad, ctx.dp(4))
        }
        val queryInput = dialogInput(ctx, "输入测试问题，例如：如何绑定远程知识库？")
        content.addView(queryInput)
        content.addView(
            ctx.label(
                "同时检索本地文档与该库绑定的远程知识库，显示逐源命中、耗时、融合分数与片段。",
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, ctx.dp(6), 0, ctx.dp(6)) },
        )
        val resultView = ctx.label("", 11.5f, COLOR_TEXT).apply {
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, ctx.dp(4), 0, ctx.dp(4))
        }
        content.addView(resultView)
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("检索测试 · ${base.name}")
            .setView(ScrollView(ctx).apply { addView(content) })
            .setPositiveButton("检索", null)
            .setNegativeButton("关闭", null)
            .setNeutralButton("清空缓存", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            ctx.appContainer.knowledgeRetriever.clearCache()
            resultView.text = "检索缓存已清空（同时会在本地库、远程绑定或调优参数变化时自动失效）。"
            resultView.setTextColor(COLOR_MUTED)
        }
        val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive.setOnClickListener {
            val query = queryInput.text.toString().trim()
            if (query.isEmpty()) {
                resultView.text = "请输入测试问题"
                resultView.setTextColor(COLOR_ERROR)
                return@setOnClickListener
            }
            positive.isEnabled = false
            resultView.setTextColor(COLOR_MUTED)
            resultView.text = "正在检索本地与远程知识库…"
            viewLifecycleOwner.lifecycleScope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        val topK = ctx.appContainer.retrievalTuningStore.load().topK
                        ctx.appContainer.knowledgeRetriever.retrieve(listOf(base.id), query, topK = topK)
                    }
                }
                if (!isAdded) return@launch
                resultView.setTextColor(COLOR_TEXT)
                resultView.text = outcome.fold(
                    onSuccess = { formatRetrievalOutcome(it, query) },
                    onFailure = { "检索失败：${it.message ?: it.javaClass.simpleName}" },
                )
                positive.isEnabled = true
            }
        }
    }

    private fun formatRetrievalOutcome(outcome: RetrievalOutcome, query: String): String = buildString {
        val d = outcome.diagnostics
        append("查询：").append(query).append('\n')
        append("诊断：").append(d.summary()).append('\n')
        append("本地命中 ").append(d.localCount)
        append(" · 远程命中 ").append(d.remoteCount)
        append(" · 融合后 ").append(outcome.hits.size).append(" 条\n")
        append("逐源状态：\n")
        d.sources.forEach { s ->
            append("· ").append(s.label.ifBlank { s.sourceId }).append(" [").append(s.kind).append("] ")
            append(if (s.ok) "成功 ${s.hitCount} 条" else "失败").append(" · ").append(s.latencyMs).append(" ms")
            if (!s.ok && !s.error.isNullOrBlank()) append(" · ").append(s.error)
            append('\n')
        }
        if (outcome.hits.isEmpty()) {
            append("\n没有命中片段。")
        } else {
            append("\nTop 结果：\n")
            outcome.hits.forEachIndexed { index, hit ->
                append(index + 1).append(". [score ")
                    .append("%.3f".format(Locale.US, hit.score))
                    .append("] ").append(hit.documentName)
                    .append(" · 第 ").append(hit.chunkIndex + 1).append(" 块")
                if (hit.source != "local") append(" · 远程 ").append(hit.sourceLabel)
                append('\n')
                append(hit.text.replace(Regex("\\s+"), " ").take(260)).append("\n\n")
            }
        }
    }

    private fun showTuningDialog(ctx: Context) {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch {
            val current = withContext(Dispatchers.IO) {
                ctx.appContainer.retrievalTuningStore.load()
            }
            if (!isAdded || view == null) return@launch
            showTuningDialogContent(ctx, current)
        }
    }

    private fun showTuningDialogContent(ctx: Context, current: RetrievalTuning) {
        val pad = ctx.dp(14)
        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, ctx.dp(4), pad, ctx.dp(4))
        }
        fun addNumericField(label: String, value: String): EditText {
            form.addView(dialogFieldLabel(ctx, label))
            val input = dialogInput(ctx, "", value, numericInputType())
            form.addView(input)
            return input
        }
        form.addView(
            ctx.label(
                "参数影响本地重排与远程融合排序，保存后立即生效并清空检索缓存；超出范围的数值会自动收敛到安全区间。默认值来自离线评测（见 docs/remote-knowledge.md）。",
                10.5f,
                COLOR_MUTED,
            ),
        )
        val topKInput = addNumericField("Top K（1-12）", current.topK.toString())
        val candidateInput = addNumericField("候选池倍数（1-16，越大召回越全但越慢）", current.candidateMultiplier.toString())
        val minScoreInput = addNumericField("最低本地相关性（0-1）", current.minScore.toString())
        val saturationInput = addNumericField("词频饱和常数 k（0.1-5，越大越依赖重复次数）", current.tfSaturation.toString())
        val phraseInput = addNumericField("短语命中奖励权重（0-1）", current.phraseWeight.toString())
        val titleInput = addNumericField("文档名覆盖奖励权重（0-1）", current.titleWeight.toString())
        val lengthInput = addNumericField("长块长度惩罚（0-0.5）", current.lengthWeight.toString())
        val rrfInput = addNumericField("RRF 常数 k（1-200，越小名次差异越大）", current.rrfK.toString())
        val localWeightInput = addNumericField("本地源权重（0.05-5）", current.localWeight.toString())
        val remoteWeightInput = addNumericField("远程源基础权重（0.05-5）", current.remoteWeight.toString())
        val lambdaInput = addNumericField("MMR 多样性 λ（0.5-1，1 等价分数排序）", current.diversityLambda.toString())
        val cacheInput = addNumericField("检索缓存 TTL 毫秒（0=关闭）", current.cacheTtlMs.toString())
        val rewriteBox = CheckBox(ctx).apply {
            text = "启用查询改写（去疑问前后缀扩召回）"
            textSize = 12f
            isChecked = current.enableQueryRewrite
        }
        form.addView(rewriteBox)
        val diversityBox = CheckBox(ctx).apply {
            text = "启用 MMR 多样性重排"
            textSize = 12f
            isChecked = current.enableDiversity
        }
        form.addView(diversityBox)
        AlertDialog.Builder(ctx)
            .setTitle("检索调优")
            .setView(ScrollView(ctx).apply { addView(form) })
            .setPositiveButton("保存") { _, _ ->
                fun readDouble(input: EditText, fallback: Double): Double =
                    input.text.toString().trim().toDoubleOrNull() ?: fallback
                fun readInt(input: EditText, fallback: Int): Int =
                    input.text.toString().trim().toIntOrNull() ?: fallback
                val updated = current.copy(
                    topK = readInt(topKInput, current.topK),
                    candidateMultiplier = readInt(candidateInput, current.candidateMultiplier),
                    minScore = readDouble(minScoreInput, current.minScore),
                    tfSaturation = readDouble(saturationInput, current.tfSaturation),
                    phraseWeight = readDouble(phraseInput, current.phraseWeight),
                    titleWeight = readDouble(titleInput, current.titleWeight),
                    lengthWeight = readDouble(lengthInput, current.lengthWeight),
                    rrfK = readInt(rrfInput, current.rrfK),
                    localWeight = readDouble(localWeightInput, current.localWeight),
                    remoteWeight = readDouble(remoteWeightInput, current.remoteWeight),
                    diversityLambda = readDouble(lambdaInput, current.diversityLambda),
                    cacheTtlMs = readInt(cacheInput, current.cacheTtlMs.toInt()).toLong(),
                    enableQueryRewrite = rewriteBox.isChecked,
                    enableDiversity = diversityBox.isChecked,
                )
                runMutation(ctx, "正在保存调优参数…") {
                    ctx.appContainer.retrievalTuningStore.save(updated)
                    ctx.appContainer.knowledgeRetriever.clearCache()
                }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("恢复默认") { _, _ ->
                runMutation(ctx, "正在恢复默认调优参数…") {
                    ctx.appContainer.retrievalTuningStore.reset()
                    ctx.appContainer.knowledgeRetriever.clearCache()
                }
            }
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
