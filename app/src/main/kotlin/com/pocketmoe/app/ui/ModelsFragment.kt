package com.pocketmoe.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.data.ModelDownloadManager
import com.pocketmoe.app.core.data.ModelDownloadState
import com.pocketmoe.app.core.device.DeviceGovernor
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.core.model.RemoteModel
import com.pocketmoe.app.core.model.RemoteModelCatalog
import com.pocketmoe.app.core.model.RemoteModelUrls
import com.pocketmoe.app.core.tts.VoiceDownloadState
import com.pocketmoe.app.core.tts.VoiceModelCatalog
import com.pocketmoe.app.core.tts.VoiceModelDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class ModelsFragment : Fragment() {
    private lateinit var summaryHost: LinearLayout
    private lateinit var listHost: LinearLayout
    private lateinit var titleHost: LinearLayout
    private lateinit var onlineHost: LinearLayout
    private lateinit var status: TextView
    private var importing = false
    private val downloadBindings = LinkedHashMap<String, DownloadCardBinding>()
    private var voiceBinding: DownloadCardBinding? = null

    private class DownloadCardBinding(
        val status: TextView,
        val progress: ProgressBar,
        val action: TextView,
        val cancel: TextView,
        val uncensoredSwitch: SwitchCompat? = null,
    )

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importUri(uri)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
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
                kicker = "POCKETMOE",
                title = "模型",
                subtitle = "模型库 · 本机存储",
                action = ctx.headerAction("＋ 导入") { launchPicker() },
            ),
        )

        status = ctx.label("模型保存在本机；下载或导入后自动校验 GGUF 并计算 SHA-256。", 11f, COLOR_MUTED).apply {
            setPadding(0, ctx.dp(1), 0, ctx.dp(9))
        }
        root.addView(status)

        summaryHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(summaryHost)

        titleHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(titleHost)
        root.addView(listHost)

        root.addView(ctx.sectionHeader("在线模型", "HTTPS · GGUF"))
        onlineHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(onlineHost)
        root.addView(ctx.buildMirrorToggle())

        root.addView(ctx.sectionHeader("添加模型", "SAF · LOCAL"))
        root.addView(ctx.buildImportCard())
        return scroll
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refresh()
        val app = requireContext().appContainer
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.modelDownloadManager.state.collect { state -> onDownloadState(state) }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.voiceModelDownloadManager.state.collect { state -> onVoiceDownloadState(state) }
            }
        }
    }

    private fun launchPicker() {
        if (importing) return
        picker.launch(arrayOf("application/octet-stream", "*/*"))
    }

    private fun Context.headerAction(text: String, onClick: () -> Unit): TextView =
        label(text, 12f, COLOR_PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = roundedDrawable(COLOR_SURFACE, 100f, COLOR_BORDER)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun Context.buildImportCard(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(15), dp(14), dp(13), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(20f)
                setColor(Color.TRANSPARENT)
                setStroke(
                    dp(1),
                    Color.parseColor("#A8CABB"),
                    dpF(5f),
                    dpF(4f),
                )
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { launchPicker() }

            addView(iconTile(R.drawable.ic_plus, COLOR_PRIMARY_SOFT, COLOR_PRIMARY, 42))
            val copy = LinearLayout(this@buildImportCard).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(label("导入 GGUF 模型", 14.5f, COLOR_TEXT, bold = true))
            copy.addView(
                label(
                    "从系统文件选择器复制到应用私有目录",
                    11f,
                    COLOR_MUTED,
                ).apply { setPadding(0, dp(3), 0, 0) },
            )
            addView(copy)
            addView(iconView(R.drawable.ic_chevron_right, COLOR_MUTED, 20))
        }

    private fun Context.buildMirrorToggle(): CheckBox = CheckBox(this).apply {
        text = getString(R.string.models_mirror_toggle_label)
        textSize = 11.5f
        setTextColor(COLOR_MUTED)
        isChecked = appContainer.settings.downloadUseMirror
        setPadding(0, dp(2), 0, dp(8))
        setOnCheckedChangeListener { _, checked ->
            appContainer.settings.downloadUseMirror = checked
        }
    }

    private fun renderOnlineModels() {
        val ctx = requireContext()
        val manager = ctx.appContainer.modelDownloadManager
        downloadBindings.clear()
        onlineHost.removeAllViews()
        RemoteModelCatalog.models.forEach { remote ->
            onlineHost.addView(ctx.buildRemoteModelCard(remote, manager))
        }
        if (RemoteModelCatalog.mtpModels.isNotEmpty()) {
            onlineHost.addView(ctx.sectionHeader("MTP 模型", "EXPERIMENTAL"))
            RemoteModelCatalog.mtpModels.forEach { remote ->
                onlineHost.addView(ctx.buildRemoteModelCard(remote, manager))
            }
        }
        onlineHost.addView(ctx.buildCustomLinkCard(manager))
        voiceBinding = null
        onlineHost.addView(ctx.buildVoiceModelCard(ctx.appContainer.voiceModelDownloadManager))
    }

    private fun effectiveRemote(base: RemoteModel): RemoteModel {
        val uncensored = base.uncensoredId?.let { RemoteModelCatalog.find(it) } ?: return base
        return if (requireContext().appContainer.settings.isUncensoredEnabled(base.id)) {
            uncensored
        } else {
            base
        }
    }

    private fun Context.buildVoiceModelCard(
        manager: VoiceModelDownloadManager,
    ): LinearLayout {
        val voice = VoiceModelCatalog.zipVoice
        return card().apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(9)
            setPadding(dp(14), dp(13), dp(14), dp(12))
            val top = LinearLayout(this@buildVoiceModelCard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(iconTile(R.drawable.ic_voice, COLOR_BLUE_SOFT, COLOR_BLUE, 40))
            val copy = LinearLayout(this@buildVoiceModelCard).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(label(voice.displayName, 14.5f, COLOR_TEXT, bold = true))
            copy.addView(
                label(
                    "%s · CPU / ONNX Runtime".format(Locale.US, formatBytes(voice.totalBytes)),
                    10.5f,
                    COLOR_MUTED,
                ).apply { setPadding(0, dp(4), 0, 0) },
            )
            copy.addView(
                label(voice.description, 11.5f, COLOR_MUTED).apply {
                    setPadding(0, dp(4), 0, 0)
                },
            )
            top.addView(copy)
            top.addView(pill("声音", PillTone.BLUE))
            addView(top)
            addDivider(this@buildVoiceModelCard)

            val progress = this@buildVoiceModelCard.buildDownloadProgress()
            addView(progress)
            val statusLabel = label("", 11f, COLOR_MUTED).apply {
                visibility = View.GONE
                setPadding(0, dp(6), 0, dp(2))
            }
            addView(statusLabel)
            val actions = LinearLayout(this@buildVoiceModelCard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val partial = manager.downloadedBytes(voice)
            val action = label(
                if (partial > 0L) "继续下载" else "下载声音模型",
                12f,
                COLOR_PRIMARY,
                bold = true,
            ).apply {
                setPadding(0, dp(5), 0, dp(5))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    val store = context.appContainer.voiceModelDownloadManager
                    if (store.state.value is VoiceDownloadState.Running) {
                        statusLabel.text = "已有声音模型任务进行中，请等待或取消。"
                        statusLabel.setTextColor(COLOR_WARN)
                        statusLabel.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                    if (store.state.value is VoiceDownloadState.Completed) store.clearTerminalState()
                    statusLabel.visibility = View.GONE
                    store.start(voice)
                }
            }
            val cancel = label("取消", 12f, COLOR_MUTED, bold = true).apply {
                setPadding(dp(8), dp(5), 0, dp(5))
                isClickable = true
                isFocusable = true
                visibility = View.GONE
                setOnClickListener { manager.cancel() }
            }
            actions.addView(action)
            actions.addView(cancel)
            addView(actions)
            voiceBinding = DownloadCardBinding(statusLabel, progress, action, cancel)
        }
    }

    private fun Context.buildRemoteModelCard(
        baseRemote: RemoteModel,
        manager: ModelDownloadManager,
    ): LinearLayout {
        val remote = this@ModelsFragment.effectiveRemote(baseRemote)
        val uncensoredVariant = baseRemote.uncensoredId?.let { RemoteModelCatalog.find(it) }
        val uncensoredEnabled = appContainer.settings.isUncensoredEnabled(baseRemote.id)
        return card().apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(9)
            setPadding(dp(14), dp(13), dp(14), dp(12))
            val top = LinearLayout(this@buildRemoteModelCard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(iconTile(R.drawable.ic_nav_models, COLOR_PRIMARY_SOFT, COLOR_PRIMARY, 40))
            val copy = LinearLayout(this@buildRemoteModelCard).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(label(remote.displayName, 14.5f, COLOR_TEXT, bold = true))
            val meta = buildString {
                append(remote.quantization)
                append(" · ")
                append(formatBytes(remote.totalBytes))
                if (remote.hasVisionProjector) append("（含视觉投影）")
                append(" · ")
                append(remote.license)
            }
            copy.addView(
                label(meta, 10.5f, COLOR_MUTED).apply {
                    setPadding(0, dp(4), 0, 0)
                },
            )
            copy.addView(
                label(remote.description, 11.5f, COLOR_MUTED).apply {
                    setPadding(0, dp(4), 0, 0)
                },
            )
            var uncensoredSwitch: SwitchCompat? = null
            if (uncensoredVariant != null) {
                val toggle = SwitchCompat(this@buildRemoteModelCard).apply {
                    text = this@buildRemoteModelCard.getString(R.string.models_uncensored_label)
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    isChecked = uncensoredEnabled
                    setPadding(0, dp(2), 0, 0)
                    var guard = false
                    setOnCheckedChangeListener { _, checked ->
                        if (guard) return@setOnCheckedChangeListener
                        val active = manager.state.value
                        if (active is ModelDownloadState.Running) {
                            guard = true
                            isChecked = !checked
                            guard = false
                            this@ModelsFragment.status.text = "下载进行中，完成或取消后再切换无限制版本"
                            this@ModelsFragment.status.setTextColor(COLOR_WARN)
                            return@setOnCheckedChangeListener
                        }
                        appContainer.settings.setUncensoredEnabled(baseRemote.id, checked)
                        this@ModelsFragment.renderOnlineModels()
                        this@ModelsFragment.applyDownloadState(manager.state.value)
                        this@ModelsFragment.applyVoiceDownloadState(
                            appContainer.voiceModelDownloadManager.state.value,
                        )
                    }
                }
                uncensoredSwitch = toggle
                copy.addView(toggle)
            }
            top.addView(copy)
            top.addView(
                if (remote.uncensored) {
                    pill("无限制", PillTone.AMBER)
                } else {
                    pill(
                        if (remote.experimental) "实验" else "推荐",
                        if (remote.experimental) PillTone.AMBER else PillTone.GREEN,
                    )
                },
            )
            addView(top)
            addDivider(this@buildRemoteModelCard)

            val progress = this@buildRemoteModelCard.buildDownloadProgress()
            addView(progress)
            val statusLabel = label("", 11f, COLOR_MUTED).apply {
                visibility = View.GONE
                setPadding(0, dp(6), 0, dp(2))
            }
            addView(statusLabel)
            val actions = LinearLayout(this@buildRemoteModelCard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val partial = manager.partialBytes(remote)
            val action = label(
                when {
                    partial > 0L -> "继续下载"
                    remote.hasVisionProjector -> "下载模型 + 视觉投影"
                    else -> "下载"
                },
                12f,
                COLOR_PRIMARY,
                bold = true,
            ).apply {
                setPadding(0, dp(5), 0, dp(5))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    val store = context.appContainer.modelDownloadManager
                    if (store.state.value is ModelDownloadState.Running) {
                        statusLabel.text = "已有下载任务进行中，请等待或取消。"
                        statusLabel.setTextColor(COLOR_WARN)
                        statusLabel.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                    if (store.state.value is ModelDownloadState.Completed) store.clearTerminalState()
                    statusLabel.visibility = View.GONE
                    store.start(remote)
                }
            }
            val cancel = label("取消", 12f, COLOR_MUTED, bold = true).apply {
                setPadding(dp(8), dp(5), 0, dp(5))
                isClickable = true
                isFocusable = true
                visibility = View.GONE
                setOnClickListener { manager.cancel() }
            }
            actions.addView(action)
            actions.addView(cancel)
            addView(actions)
            downloadBindings[baseRemote.id] = DownloadCardBinding(
                statusLabel,
                progress,
                action,
                cancel,
                uncensoredSwitch,
            )
        }
    }

    private fun Context.buildCustomLinkCard(manager: ModelDownloadManager): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(9)
        setPadding(dp(14), dp(13), dp(14), dp(12))
        val top = LinearLayout(this@buildCustomLinkCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(iconTile(R.drawable.ic_plus, COLOR_BLUE_SOFT, COLOR_BLUE, 40))
        val copy = LinearLayout(this@buildCustomLinkCard).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label("从链接下载 GGUF", 14.5f, COLOR_TEXT, bold = true))
        copy.addView(
            label("粘贴 HTTPS 直链，可选填写官方 SHA-256。", 11.5f, COLOR_MUTED).apply {
                setPadding(0, dp(4), 0, 0)
            },
        )
        top.addView(copy)
        addView(top)
        addDivider(this@buildCustomLinkCard)

        val progress = this@buildCustomLinkCard.buildDownloadProgress()
        addView(progress)
        val statusLabel = label("", 11f, COLOR_ERROR).apply {
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        addView(statusLabel)
        val actions = LinearLayout(this@buildCustomLinkCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val action = label("输入链接", 12f, COLOR_PRIMARY, bold = true).apply {
            setPadding(0, dp(5), 0, dp(5))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val state = manager.state.value
                if (state is ModelDownloadState.Failed && state.remoteId.startsWith(CUSTOM_ID_PREFIX)) {
                    manager.retry()
                } else {
                    showCustomLinkDialog()
                }
            }
        }
        val cancel = label("取消", 12f, COLOR_MUTED, bold = true).apply {
            setPadding(dp(8), dp(5), 0, dp(5))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { manager.cancel() }
        }
        actions.addView(action)
        actions.addView(cancel)
        addView(actions)
        downloadBindings[CUSTOM_CARD_KEY] = DownloadCardBinding(statusLabel, progress, action, cancel)
    }

    private fun Context.buildDownloadProgress(): ProgressBar =
        ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            visibility = View.GONE
        }

    private fun onDownloadState(state: ModelDownloadState) {
        if (!isAdded) return
        if (state is ModelDownloadState.Completed) {
            val manager = requireContext().appContainer.modelDownloadManager
            refresh()
            status.text = requireContext().getString(
                R.string.models_downloaded_verified,
                state.model.displayName,
                state.model.sha256.take(12),
            )
            status.setTextColor(COLOR_PRIMARY)
            manager.clearTerminalState()
            return
        }
        applyDownloadState(state)
    }

    private fun onVoiceDownloadState(state: VoiceDownloadState) {
        if (!isAdded) return
        if (state is VoiceDownloadState.Completed) {
            val manager = requireContext().appContainer.voiceModelDownloadManager
            status.text = requireContext().getString(
                R.string.models_voice_downloaded,
                state.model.displayName,
            )
            status.setTextColor(COLOR_PRIMARY)
            manager.clearTerminalState()
            return
        }
        applyVoiceDownloadState(state)
    }

    private fun applyVoiceDownloadState(state: VoiceDownloadState) {
        if (!isAdded) return
        val manager = requireContext().appContainer.voiceModelDownloadManager
        val binding = voiceBinding ?: return
        val voice = VoiceModelCatalog.zipVoice
        binding.progress.visibility = View.GONE
        binding.cancel.visibility = View.GONE
        binding.action.visibility = View.VISIBLE
        when {
            state is VoiceDownloadState.Running -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_PRIMARY)
                val sizeText = if (state.totalBytes > 0L) {
                    "${state.stage} · ${formatBytes(state.downloadedBytes)} / ${formatBytes(state.totalBytes)}"
                } else {
                    "${state.stage} · ${formatBytes(state.downloadedBytes)}"
                }
                val speedText = if (state.bytesPerSecond > 0L) {
                    " · ${formatBytes(state.bytesPerSecond)}/s"
                } else {
                    ""
                }
                binding.status.text = requireContext().getString(
                    R.string.models_voice_download_progress,
                    sizeText,
                    speedText,
                )
                binding.progress.visibility = View.VISIBLE
                binding.progress.progress = if (state.totalBytes > 0L) {
                    ((state.downloadedBytes * 1000L) / state.totalBytes).coerceIn(0L, 1000L).toInt()
                } else {
                    0
                }
                binding.action.visibility = View.GONE
                binding.cancel.visibility = View.VISIBLE
            }
            state is VoiceDownloadState.Failed -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_ERROR)
                binding.status.text = buildString {
                    append("下载失败：")
                    append(state.message)
                    if (state.downloadedBytes > 0L) {
                        append("（已保存 ")
                        append(formatBytes(state.downloadedBytes))
                        append("，可续传）")
                    }
                }
                binding.action.text = "重试"
                binding.action.setTextColor(COLOR_PRIMARY)
            }
            else -> {
                val partial = manager.downloadedBytes(voice)
                if (partial > 0L) {
                    binding.status.visibility = View.VISIBLE
                    binding.status.setTextColor(COLOR_MUTED)
                    binding.status.text = requireContext().getString(
                        R.string.models_paused_partial,
                        formatBytes(partial),
                    )
                    binding.action.text = "继续下载"
                } else {
                    binding.status.visibility = View.GONE
                    binding.action.text = "下载声音模型"
                }
                binding.action.setTextColor(COLOR_PRIMARY)
            }
        }
    }

    private fun applyDownloadState(state: ModelDownloadState) {
        if (!isAdded) return
        val manager = requireContext().appContainer.modelDownloadManager
        (RemoteModelCatalog.models + RemoteModelCatalog.mtpModels).forEach { base ->
            val binding = downloadBindings[base.id] ?: return@forEach
            bindDownloadCard(binding, effectiveRemote(base), state, manager)
        }
        downloadBindings[CUSTOM_CARD_KEY]?.let { bindCustomCard(it, state) }
    }

    private fun bindDownloadCard(
        binding: DownloadCardBinding,
        remote: RemoteModel,
        state: ModelDownloadState,
        manager: ModelDownloadManager,
    ) {
        binding.progress.visibility = View.GONE
        binding.cancel.visibility = View.GONE
        binding.action.visibility = View.VISIBLE
        binding.uncensoredSwitch?.isEnabled = state !is ModelDownloadState.Running
        when {
            state is ModelDownloadState.Running && state.remoteId == remote.id -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_PRIMARY)
                binding.status.text = downloadProgressText(state)
                binding.progress.visibility = View.VISIBLE
                binding.progress.progress = progressPermille(state)
                binding.action.visibility = View.GONE
                binding.cancel.visibility = View.VISIBLE
            }
            state is ModelDownloadState.Failed && state.remoteId == remote.id -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_ERROR)
                binding.status.text = buildString {
                    append("下载失败：")
                    append(state.message)
                    if (state.downloadedBytes > 0L) {
                        append("（已保存 ")
                        append(formatBytes(state.downloadedBytes))
                        append("，可续传）")
                    }
                }
                binding.action.text = "重试"
                binding.action.setTextColor(COLOR_PRIMARY)
            }
            state is ModelDownloadState.Running -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_MUTED)
                binding.status.text = "另一个模型正在下载"
                binding.action.text = "下载"
                binding.action.setTextColor(COLOR_MUTED)
            }
            else -> {
                val partial = manager.partialBytes(remote)
                if (partial > 0L) {
                    binding.status.visibility = View.VISIBLE
                    binding.status.setTextColor(COLOR_MUTED)
                    binding.status.text = requireContext().getString(
                        R.string.models_paused_partial,
                        formatBytes(partial),
                    )
                    binding.action.text = "继续下载"
                } else {
                    binding.status.visibility = View.GONE
                    binding.action.text =
                        if (remote.hasVisionProjector) "下载模型 + 视觉投影" else "下载"
                }
                binding.action.setTextColor(COLOR_PRIMARY)
            }
        }
    }

    private fun bindCustomCard(binding: DownloadCardBinding, state: ModelDownloadState) {
        binding.progress.visibility = View.GONE
        binding.cancel.visibility = View.GONE
        binding.action.visibility = View.VISIBLE
        binding.action.text = "输入链接"
        binding.action.setTextColor(COLOR_PRIMARY)
        when {
            state is ModelDownloadState.Running && state.remoteId.startsWith(CUSTOM_ID_PREFIX) -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_PRIMARY)
                binding.status.text = requireContext().getString(
                    R.string.models_custom_download_status,
                    state.displayName,
                    downloadProgressText(state),
                )
                binding.progress.visibility = View.VISIBLE
                binding.progress.progress = progressPermille(state)
                binding.action.visibility = View.GONE
                binding.cancel.visibility = View.VISIBLE
            }
            state is ModelDownloadState.Failed && state.remoteId.startsWith(CUSTOM_ID_PREFIX) -> {
                binding.status.visibility = View.VISIBLE
                binding.status.setTextColor(COLOR_ERROR)
                binding.status.text = requireContext().getString(
                    R.string.models_custom_download_failed,
                    state.displayName,
                    state.message,
                )
                binding.action.text = "重试"
            }
            state is ModelDownloadState.Running -> {
                binding.status.visibility = View.GONE
                binding.action.setTextColor(COLOR_MUTED)
            }
            else -> {
                binding.status.visibility = View.GONE
            }
        }
    }

    private fun downloadProgressText(state: ModelDownloadState.Running): String {
        val sizeText = if (state.totalBytes > 0L) {
            "${formatBytes(state.downloadedBytes)} / ${formatBytes(state.totalBytes)}"
        } else {
            "已下载 ${formatBytes(state.downloadedBytes)}"
        }
        val speedText = if (state.bytesPerSecond > 0L) " · ${formatBytes(state.bytesPerSecond)}/s" else ""
        return sizeText + speedText
    }

    private fun progressPermille(state: ModelDownloadState.Running): Int =
        if (state.totalBytes > 0L) {
            ((state.downloadedBytes * 1000L) / state.totalBytes).coerceIn(0L, 1000L).toInt()
        } else {
            0
        }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L ->
            "%.2f GB".format(Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L ->
            "%.0f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        bytes >= 1024L ->
            "%.0f KB".format(Locale.US, bytes / 1024.0)
        else ->
            "$bytes B"
    }

    private fun showCustomLinkDialog() {
        if (!isAdded) return
        val ctx = requireContext()
        val manager = ctx.appContainer.modelDownloadManager
        if (manager.state.value is ModelDownloadState.Running) {
            status.text = "已有下载任务进行中，请等待或取消。"
            status.setTextColor(COLOR_WARN)
            return
        }
        val urlInput = EditText(ctx).apply {
            hint = "https://…/model.gguf"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 13f
        }
        val shaInput = EditText(ctx).apply {
            hint = "SHA-256（可选，64 位十六进制）"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), 0)
            addView(urlInput)
            addView(shaInput)
        }
        AlertDialog.Builder(ctx)
            .setTitle("从链接下载 GGUF")
            .setMessage("仅支持 HTTPS 直链；文件保存到应用私有目录，并校验 GGUF 头与 SHA-256。")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始下载") { _, _ ->
                try {
                    val remote = RemoteModelUrls.customModel(
                        urlInput.text?.toString().orEmpty(),
                        shaInput.text?.toString(),
                    )
                    if (manager.state.value is ModelDownloadState.Completed) manager.clearTerminalState()
                    manager.start(remote)
                } catch (e: IllegalArgumentException) {
                    status.text = ctx.getString(R.string.models_invalid_link, e.message)
                    status.setTextColor(COLOR_ERROR)
                }
            }
            .show()
    }

    private fun refresh() {
        val ctx = requireContext()
        val app = ctx.appContainer
        val models = app.modelStore.list()
        val selectedId = app.modelStore.selectedId()
        val current = models.firstOrNull { it.id == selectedId }
        val usedBytes = models.sumOf { it.sizeBytes }
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val budgetBytes = preset.appBudgetBytes
        val usedGb = usedBytes / GIB
        val budgetGb = budgetBytes / GIB

        summaryHost.removeAllViews()
        summaryHost.addView(
            ctx.buildSummaryCard(
                models = models,
                current = current,
                usedBytes = usedBytes,
                budgetBytes = budgetBytes,
                usedGb = usedGb,
                budgetGb = budgetGb,
                profileBudgetFits = current?.let {
                    it.sizeBytes > 0 &&
                        it.sizeBytes + 512L * 1024 * 1024 <= preset.appBudgetBytes &&
                        it.sizeBytes <= profile.freeStorageBytes
                },
                presetLabel = preset.label,
            ),
        )

        titleHost.removeAllViews()
        titleHost.addView(
            ctx.sectionHeader(
                title = "本机模型",
                trailing = "${models.size} MODELS · %.1f GB".format(Locale.US, usedGb),
            ),
        )

        listHost.removeAllViews()
        if (models.isEmpty()) {
            listHost.addView(ctx.buildEmptyCard())
        } else {
            models.forEach { model ->
                listHost.addView(ctx.buildModelCard(model, model.id == selectedId))
            }
        }

        if (importing) {
            status.text = requireContext().getString(R.string.models_importing_sha)
            status.setTextColor(COLOR_PRIMARY)
        }

        renderOnlineModels()
        applyDownloadState(app.modelDownloadManager.state.value)
        applyVoiceDownloadState(app.voiceModelDownloadManager.state.value)
    }

    private fun Context.buildSummaryCard(
        models: List<ModelDescriptor>,
        current: ModelDescriptor?,
        usedBytes: Long,
        budgetBytes: Long,
        usedGb: Double,
        budgetGb: Double,
        profileBudgetFits: Boolean?,
        presetLabel: String,
    ): LinearLayout = card().apply {
        val ratio = if (budgetBytes > 0) usedBytes.toFloat() / budgetBytes else 0f
        val overview = LinearLayout(this@buildSummaryCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                GaugeView(this@buildSummaryCard).apply {
                    valueText = "%.1f".format(Locale.US, usedGb)
                    caption = "GB USED"
                    progress = ratio.coerceIn(0f, 1f)
                    ringColor = if (ratio > 0.9f) COLOR_WARN else COLOR_PRIMARY
                    layoutParams = LinearLayout.LayoutParams(dp(94), dp(94)).apply {
                        marginEnd = dp(15)
                    }
                },
            )
            val copy = LinearLayout(this@buildSummaryCard).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(eyebrow("本机模型库"))
            copy.addView(
                label(
                    if (current == null) "尚未选择模型" else current.displayName,
                    19f,
                    COLOR_TEXT,
                    bold = true,
                ).apply { setPadding(0, dp(4), 0, dp(5)) },
            )
            val detail =
                if (current == null) {
                    "%.1f / %.1f GB · 共 %d 个模型"
                        .format(Locale.US, usedGb, budgetGb, models.size)
                } else {
                    "%.1f / %.1f GB · %s · %s"
                        .format(
                            Locale.US,
                            usedGb,
                            budgetGb,
                            current.quantization,
                            current.architecture,
                        )
                }
            copy.addView(label(detail, 11.5f, COLOR_MUTED))
            val tagRow = LinearLayout(this@buildSummaryCard).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, 0)
            }
            if (current == null) {
                tagRow.addView(pill("待导入", PillTone.NEUTRAL))
            } else {
                tagRow.addView(pill("当前模型", PillTone.GREEN))
                tagRow.addView(
                    pill(
                        if (profileBudgetFits == true) "内存适配" else "需复核内存",
                        if (profileBudgetFits == true) PillTone.GREEN else PillTone.AMBER,
                    ).apply {
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = dp(6) }
                    },
                )
            }
            copy.addView(tagRow)
            addView(copy)
        }
        addView(overview)
        addDivider(this@buildSummaryCard)
        val currentCopy =
            if (current == null) {
                "从下方选择模型，或导入新的 GGUF 文件。模型不会离开这台手机。"
            } else {
                "%s · 上下文 %d tokens · 已用 %.0f MB".format(
                    Locale.US,
                    if (profileBudgetFits == true) "$presetLabel 可运行" else "建议先检查可用内存",
                    current.contextLength,
                    current.sizeBytes / (1024.0 * 1024.0),
                )
            }
        addView(label(currentCopy, 12f, COLOR_MUTED))
        if (current != null) {
            addView(
                primaryButton("继续对话").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(44),
                    ).apply { topMargin = dp(13) }
                    setOnClickListener {
                        parentFragmentManager.setFragmentResult(
                            "pocketmoe.navigation",
                            Bundle().apply { putString("target", "chat") },
                        )
                    }
                },
            )
        }
    }

    private fun Context.buildEmptyCard(): LinearLayout = card().apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(iconTile(R.drawable.ic_nav_models, COLOR_PRIMARY_SOFT, COLOR_PRIMARY, 44))
        val copy = LinearLayout(this@buildEmptyCard).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        copy.addView(label("还没有本地模型", 14f, COLOR_TEXT, bold = true))
        copy.addView(
            label("建议从 3–4 GB 的 Q4 量化 GGUF 开始。", 11.5f, COLOR_MUTED).apply {
                setPadding(0, dp(3), 0, 0)
            },
        )
        addView(copy)
    }

    private fun Context.buildModelCard(model: ModelDescriptor, selected: Boolean): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(9)
        setPadding(dp(14), dp(13), dp(14), dp(12))
        val top = LinearLayout(this@buildModelCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            iconTile(
                if (selected) R.drawable.ic_check else R.drawable.ic_nav_models,
                if (selected) COLOR_PRIMARY else COLOR_PRIMARY_SOFT,
                if (selected) Color.WHITE else COLOR_PRIMARY,
                40,
            ),
        )
        val copy = LinearLayout(this@buildModelCard).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label(model.displayName, 14.5f, COLOR_TEXT, bold = true))
        copy.addView(
            label(
                "%.0f MB · %s · %s · ctx %d".format(
                    Locale.US,
                    model.sizeBytes / (1024.0 * 1024.0),
                    model.quantization,
                    model.architecture,
                    model.contextLength,
                ),
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(4), 0, 0) },
        )
        top.addView(copy)
        if (selected) top.addView(pill("当前", PillTone.GREEN))
        addView(top)

        addDivider(this@buildModelCard)
        val actions = LinearLayout(this@buildModelCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(
            label(
                if (selected) "当前已使用" else "使用此模型",
                12f,
                if (selected) COLOR_MUTED else COLOR_PRIMARY,
                bold = true,
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
                isClickable = !selected
                isFocusable = !selected
                if (!selected) {
                    setOnClickListener {
                        this@buildModelCard.appContainer.modelStore.select(model.id)
                        status.text = this@buildModelCard.getString(
                            R.string.models_selected,
                            model.displayName,
                        )
                        status.setTextColor(COLOR_PRIMARY)
                        refresh()
                    }
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        actions.addView(
            label("删除", 12f, COLOR_ERROR, bold = true).apply {
                setPadding(dp(8), dp(5), 0, dp(5))
                isClickable = true
                isFocusable = true
                setOnClickListener { confirmDelete(model) }
            },
        )
        addView(actions)
    }

    private fun confirmDelete(model: ModelDescriptor) {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle("删除模型？")
            .setMessage("将删除本机应用私有目录中的“${model.displayName}”，无法从应用内恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                ctx.appContainer.modelStore.delete(model.id)
                status.text = ctx.getString(R.string.models_deleted, model.displayName)
                status.setTextColor(COLOR_MUTED)
                refresh()
            }
            .show()
    }

    private fun importUri(uri: Uri) {
        val activityContext = requireContext()
        val app = activityContext.appContainer
        importing = true
        status.text = activityContext.getString(R.string.models_importing_sha)
        status.setTextColor(COLOR_PRIMARY)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var lastPostedMb = -1L
                val descriptor = withContext(Dispatchers.IO) {
                    app.modelStore.importFromUri(uri) { copiedBytes ->
                        val copiedMb = copiedBytes / (1024 * 1024)
                        if (copiedMb >= lastPostedMb + 8) {
                            lastPostedMb = copiedMb
                            status.post {
                                if (isAdded) {
                                    status.text = activityContext.getString(
                                        R.string.models_importing_progress,
                                        copiedMb,
                                    )
                                }
                            }
                        }
                    }
                }
                importing = false
                refresh()
                status.text = activityContext.getString(
                    R.string.models_imported,
                    descriptor.displayName,
                    descriptor.sizeBytes / (1024.0 * 1024.0),
                )
                status.setTextColor(COLOR_PRIMARY)
            } catch (error: Throwable) {
                importing = false
                status.text = activityContext.getString(
                    R.string.error_import_failed,
                    error.message ?: error.javaClass.simpleName,
                )
                status.setTextColor(COLOR_ERROR)
            }
        }
    }

    private companion object {
        const val GIB = 1024.0 * 1024.0 * 1024.0
        const val CUSTOM_CARD_KEY = "custom"
        const val CUSTOM_ID_PREFIX = "custom-"
    }
}
