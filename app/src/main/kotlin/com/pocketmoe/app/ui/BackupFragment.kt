package com.pocketmoe.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.MainActivity
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.backup.BackupOptions
import com.pocketmoe.app.core.backup.BackupProgress
import com.pocketmoe.app.core.backup.BackupSummary
import com.pocketmoe.app.core.backup.ImportMode
import com.pocketmoe.app.core.backup.ImportSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Manual backup export / import with SAF, preview, merge/replace and rollback. */
class BackupFragment : Fragment() {
    private lateinit var status: TextView
    private lateinit var progressText: TextView
    private lateinit var cancelButton: TextView
    private lateinit var exportButton: TextView
    private lateinit var importButton: TextView
    private var includeKnowledge: CheckBox? = null
    private var includeAttachments: CheckBox? = null
    private var workJob: Job? = null
    private val cancelRequested = AtomicBoolean(false)

    private val exportPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> if (uri != null) startExport(uri) }

    private val importPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) startPrepareImport(uri) }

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
                kicker = "BACKUP",
                title = "备份与恢复",
                subtitle = "设置、会话、预设与知识库 · 不含模型权重",
            ),
        )
        val info = ctx.card().apply {
            addView(ctx.label("备份包内容（ZIP + manifest.json）", 13.5f, COLOR_TEXT, bold = true))
            addView(
                ctx.label(
                    "包含：设置、会话与当前选择、预设助手、知识库元数据与索引、知识库原文（可选）、远程知识库连接/绑定配置（不含 API Key）、检索调优参数、对话附件（可选）。\n" +
                        "不包含：GGUF / 语音模型权重、语音参考 WAV、远程知识库 API Key、日志、APK、签名材料。\n" +
                        "导入前会完整校验 ZIP（路径穿越、条目数量、解压大小、SHA-256），恢复前自动做本机回滚备份。",
                    11.5f,
                    COLOR_MUTED,
                ).apply {
                    setLineSpacing(0f, 1.15f)
                    setPadding(0, ctx.dp(6), 0, ctx.dp(10))
                },
            )
            val kb = CheckBox(ctx).apply {
                text = "包含知识库原文副本"
                textSize = 12.5f
                isChecked = true
            }
            val att = CheckBox(ctx).apply {
                text = getString(com.pocketmoe.app.R.string.backup_include_attachments)
                textSize = 12.5f
                isChecked = true
            }
            includeKnowledge = kb
            includeAttachments = att
            addView(kb)
            addView(att)
        }
        root.addView(info)

        val buttons = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        exportButton = actionButton(ctx, "导出备份", filled = true) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            exportPicker.launch("pocketai-backup-$stamp.zip")
        }
        importButton = actionButton(ctx, "导入备份", filled = false) {
            importPicker.launch(arrayOf("application/zip", "application/octet-stream"))
        }
        buttons.addView(exportButton)
        buttons.addView(importButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = ctx.dp(8) })
        root.addView(buttons)

        status = ctx.label("尚未开始", 12f, COLOR_MUTED).apply {
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 13f)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(10)
                bottomMargin = ctx.dp(6)
            }
        }
        root.addView(status)
        progressText = ctx.label("", 11f, COLOR_MUTED).apply {
            setPadding(ctx.dp(4), 0, 0, ctx.dp(6))
        }
        root.addView(progressText)
        cancelButton = actionButton(ctx, "取消当前任务", filled = false) {
            cancelRequested.set(true)
            setStatus("正在取消…", COLOR_WARN)
        }
        cancelButton.visibility = View.GONE
        root.addView(cancelButton)
        root.addView(
            ctx.label(
                "提示：恢复完成后会话页会自动重新加载；已下载的模型不会被覆盖或删除。",
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, ctx.dp(10), 0, 0) },
        )
        return scroll
    }

    private fun actionButton(ctx: Context, text: String, filled: Boolean, onClick: () -> Unit): TextView =
        ctx.label(
            text,
            12f,
            if (filled) android.graphics.Color.WHITE else COLOR_PRIMARY_DARK,
            bold = true,
        ).apply {
            background = ctx.roundedDrawable(
                if (filled) COLOR_PRIMARY else COLOR_SURFACE,
                100f,
                if (filled) null else COLOR_BORDER,
            )
            setPadding(ctx.dp(14), ctx.dp(9), ctx.dp(14), ctx.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun setBusy(busy: Boolean) {
        if (!isAdded || view == null) return
        exportButton.isEnabled = !busy
        exportButton.alpha = if (busy) 0.5f else 1f
        importButton.isEnabled = !busy
        importButton.alpha = if (busy) 0.5f else 1f
        cancelButton.visibility = if (busy) View.VISIBLE else View.GONE
        if (!busy) {
            exportButton.isEnabled = true
            exportButton.alpha = 1f
            importButton.isEnabled = true
            importButton.alpha = 1f
        }
    }

    private fun setStatus(text: String, color: Int) {
        if (::status.isInitialized) {
            status.text = text
            status.setTextColor(color)
        }
    }

    private fun setProgress(progress: BackupProgress) {
        if (!isAdded || view == null) return
        activity?.runOnUiThread {
            if (isAdded && ::progressText.isInitialized) {
                progressText.text = buildString {
                    append(progress.message)
                    progress.fraction?.let { append(" · ${(it * 100).toInt().coerceIn(0, 100)}%") }
                }
            }
        }
    }

    private fun startExport(uri: Uri) {
        val ctx = context ?: return
        val manager = ctx.appContainer.backupManager
        val options = BackupOptions(
            includeKnowledgeOriginals = includeKnowledge?.isChecked ?: true,
            includeAttachments = includeAttachments?.isChecked ?: true,
        )
        cancelRequested.set(false)
        if (workJob?.isActive == true) return
        setBusy(true)
        setStatus("正在导出备份…", COLOR_MUTED)
        workJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val output = ctx.contentResolver.openOutputStream(uri)
                        ?: throw java.io.IOException("无法写入所选位置")
                    output.use { stream ->
                        manager.exportZip(
                            output = stream,
                            options = options,
                            onProgress = ::setProgress,
                            isCancelled = { cancelRequested.get() },
                        )
                    }
                }
            }
            if (!isAdded || view == null) return@launch
            setBusy(false)
            result.onSuccess { summary ->
                setStatus(
                    "导出完成：${summary.sessionCount} 个会话 · ${summary.presetCount} 个预设 · " +
                        "${summary.knowledgeBaseCount} 个知识库（${formatBytes(summary.knowledgeSizeBytes)}）",
                    COLOR_PRIMARY,
                )
            }
            result.onFailure { error ->
                val message = error.message ?: error.javaClass.simpleName
                setStatus(
                    if (message.contains("取消")) "已取消导出" else "导出失败：$message",
                    if (message.contains("取消")) COLOR_WARN else COLOR_ERROR,
                )
            }
            progressText.text = ""
        }
    }

    private fun startPrepareImport(uri: Uri) {
        val ctx = context ?: return
        val manager = ctx.appContainer.backupManager
        if (workJob?.isActive == true) return
        cancelRequested.set(false)
        setBusy(true)
        setStatus("正在校验备份包…", COLOR_MUTED)
        workJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val input = ctx.contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException("无法读取所选文件")
                    input.use { stream ->
                        manager.prepareImport(stream) { progress -> setProgress(progress) }
                    }
                }
            }
            if (!isAdded || view == null) return@launch
            progressText.text = ""
            result.onFailure { error ->
                setBusy(false)
                setStatus("备份校验失败：${error.message ?: error.javaClass.simpleName}", COLOR_ERROR)
            }
            result.onSuccess { session ->
                setStatus("校验通过，等待选择恢复方式", COLOR_PRIMARY)
                showPreview(ctx, manager, session)
            }
        }
    }

    private fun showPreview(ctx: Context, manager: com.pocketmoe.app.core.backup.BackupManager, session: ImportSession) {
        if (!isAdded) return
        val p: BackupSummary = session.preview
        val message = buildString {
            append("备份内容：\n")
            append("• 会话：${p.sessionCount} 个\n")
            append("• 预设：${p.presetCount} 个\n")
            append("• 设置项：${p.settingsCount} 项\n")
            if (p.hasKnowledge) {
                append("• 知识库：${p.knowledgeBaseCount} 个（${formatBytes(p.knowledgeSizeBytes)}）\n")
            } else {
                append("• 知识库：不包含\n")
            }
            append("• 对话附件：${if (p.includesAttachments) "包含" else "不包含"}\n\n")
            append("合并：保留现有数据，按 id 合并备份内容；\n替换：用备份内容覆盖设置、预设、会话与知识库。\n")
            append("恢复前会自动创建本机回滚备份，失败自动回滚。")
        }
        AlertDialog.Builder(ctx)
            .setTitle("导入预览")
            .setMessage(message)
            .setPositiveButton("合并") { _, _ -> applyImport(ctx, manager, session, ImportMode.MERGE) }
            .setNeutralButton("替换") { _, _ -> confirmReplace(ctx, manager, session) }
            .setNegativeButton("取消") { _, _ ->
                manager.cleanup(session)
                setBusy(false)
                setStatus("已取消导入", COLOR_WARN)
            }
            .setOnCancelListener {
                manager.cleanup(session)
                setBusy(false)
            }
            .show()
    }

    private fun confirmReplace(ctx: Context, manager: com.pocketmoe.app.core.backup.BackupManager, session: ImportSession) {
        AlertDialog.Builder(ctx)
            .setTitle("替换本机数据？")
            .setMessage("将用备份内容覆盖当前设置、会话、预设与知识库，当前数据会被覆盖（失败会自动回滚）。")
            .setPositiveButton("确认替换") { _, _ -> applyImport(ctx, manager, session, ImportMode.REPLACE) }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun applyImport(
        ctx: Context,
        manager: com.pocketmoe.app.core.backup.BackupManager,
        session: ImportSession,
        mode: ImportMode,
    ) {
        cancelRequested.set(false)
        setBusy(true)
        setStatus("正在恢复（${if (mode == ImportMode.MERGE) "合并" else "替换"}）…", COLOR_MUTED)
        workJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { manager.applyImport(session, mode) }
            }
            if (!isAdded || view == null) return@launch
            setBusy(false)
            result.onFailure { error ->
                val message = error.message ?: error.javaClass.simpleName
                setStatus(
                    if (message.contains("回滚")) "恢复失败，已回滚：$message" else "恢复失败：$message",
                    COLOR_ERROR,
                )
            }
            result.onSuccess { outcome ->
                setStatus(
                    "恢复完成：${outcome.summary.sessionCount} 个会话 · ${outcome.summary.presetCount} 个预设" +
                        if (outcome.rollbackUsed) "（已回滚）" else "",
                    COLOR_PRIMARY,
                )
                AlertDialog.Builder(ctx)
                    .setTitle("恢复完成")
                    .setMessage("已恢复 ${outcome.summary.sessionCount} 个会话、${outcome.summary.presetCount} 个预设。\n返回对话页后会自动重新加载数据。")
                    .setPositiveButton("返回对话") { _, _ -> navigateToChat() }
                    .setNegativeButton("留在本页", null)
                    .show()
            }
        }
    }

    private fun navigateToChat() {
        parentFragmentManager.setFragmentResult(
            MainActivity.NAVIGATION_RESULT,
            Bundle().apply { putString("target", "chat") },
        )
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(Locale.US, bytes / 1024.0)
        else -> "$bytes B"
    }
}
