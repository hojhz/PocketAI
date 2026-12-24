package com.pocketmoe.app.ui

import android.graphics.Color
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.AppContainer
import com.pocketmoe.app.MainActivity
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.chat.AttachmentKind
import com.pocketmoe.app.core.chat.ChatAttachment
import com.pocketmoe.app.core.chat.ChatBudget
import com.pocketmoe.app.core.data.ChatMessage
import com.pocketmoe.app.core.data.Conversation
import com.pocketmoe.app.core.presets.AssistantPreset
import com.pocketmoe.app.core.presets.AssistantPresets
import com.pocketmoe.app.core.text.CodeFences
import com.pocketmoe.app.core.text.MarkdownLite
import com.pocketmoe.app.core.tts.SpeechText
import com.pocketmoe.app.core.tts.TtsAudioPlayer
import com.pocketmoe.app.core.tts.TtsPlaybackOutcome
import com.pocketmoe.app.core.tts.ZipVoiceModelDescriptor
import com.pocketmoe.app.core.tts.ZipVoiceSynthesisRequest
import com.pocketmoe.app.core.tts.ZipVoiceTtsRuntime
import com.pocketmoe.app.core.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

private class MessageUi(
    val container: View,
    var content: TextView,
    val contentHost: LinearLayout? = null,
    val speakButton: TextView? = null,
    var expanded: Boolean = false,
)

private class VoiceRun(
    val generation: Long,
    val epoch: Long,
    val rawText: String,
    val speakButton: TextView?,
    val runtime: ZipVoiceTtsRuntime,
    val player: TtsAudioPlayer,
) {
    var job: Job? = null
}

/** Edge-swipe right opens the conversation drawer; swipe left closes it. */
@SuppressLint("ViewConstructor")
private class SwipeDrawerContainer(
    context: Context,
    private val isOpen: () -> Boolean,
    private val onOpen: () -> Unit,
    private val onClose: () -> Unit,
) : FrameLayout(context) {
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val edgePx = 28f * resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var fired = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                fired = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!fired) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    val horizontal = abs(dx) > abs(dy) * 1.6f && abs(dx) > touchSlop * 4
                    if (!isOpen() && downX <= edgePx && dx > 0f && horizontal) {
                        fired = true
                        onOpen()
                    } else if (isOpen() && dx < 0f && horizontal) {
                        fired = true
                        onClose()
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

class ChatFragment : Fragment() {
    private val vm: ChatViewModel by viewModels()
    private lateinit var transcript: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var chatHeader: View
    private lateinit var voiceCard: View
    private lateinit var actionsRow: View
    private lateinit var status: TextView
    private lateinit var attachmentsHost: LinearLayout
    private lateinit var autoSpeak: CheckBox
    private lateinit var voiceState: TextView
    private lateinit var topModelPill: TextView
    private lateinit var presetPill: TextView
    private lateinit var knowledgePill: TextView
    private lateinit var quickToolsRow: View
    private val toolChips = mutableMapOf<String, TextView>()
    private var pendingTool: String? = null
    private var emptyState: View? = null
    private var turnUserView: View? = null
    private var assistantUi: MessageUi? = null
    private var lastAssistantSpeakButton: TextView? = null
    private var transcriptWindow = MESSAGE_WINDOW
    private var viewAlive = false
    private var draftInput = ""
    private var app: AppContainer? = null
    private var activeVoiceRun: VoiceRun? = null
    private var voiceGeneration = 0L
    private var lastImeVisible = false
    private var drawerListJob: Job? = null
    private var drawerWidthPx = 0
    private var drawerOpen = false
    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: LinearLayout
    private lateinit var drawerListHost: LinearLayout
    private lateinit var drawerSearch: EditText
    private val attachments = mutableListOf<ChatAttachment>()
    private var exportConversationId: String? = null
    private var exportFormat: String = "md"
    private var cameraFile: File? = null
    private val attachmentPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) importAttachments(uris)
    }
    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success: Boolean ->
        val file = cameraFile
        cameraFile = null
        if (success && file != null) importCameraFile(file) else file?.delete()
    }
    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        val id = exportConversationId
        val format = exportFormat
        exportConversationId = null
        if (uri != null && id != null) {
            val ctx = context ?: return@registerForActivityResult
            viewLifecycleOwner.lifecycleScope.launch {
                val content = runCatching { vm.exportConversation(id, format) }.getOrNull()
                if (content == null) {
                    if (isAdded) setStatus("导出失败：找不到会话", StatusTone.ERROR)
                    return@launch
                }
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { output ->
                            output.write(content.toByteArray(Charsets.UTF_8))
                        } ?: throw java.io.IOException("无法写入所选位置")
                    }.isSuccess
                }
                if (isAdded) {
                    if (ok) setStatus("会话已导出", StatusTone.PRIMARY)
                    else setStatus("导出失败", StatusTone.ERROR)
                }
            }
        }
    }
    @Suppress("DEPRECATION")
    private val memoryCallbacks = object : ComponentCallbacks2 {
        @Suppress("DEPRECATION")
        override fun onTrimMemory(level: Int) {
            if (isAdded && view != null) handleMemoryTrim(level)
        }

        @Suppress("DEPRECATION")
        override fun onLowMemory() {
            if (isAdded && view != null) handleMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        app = ctx.appContainer
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
        }

        topModelPill = ctx.pill("未选择模型", PillTone.NEUTRAL).apply {
            maxWidth = ctx.dp(108)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { navigateTo("models") }
        }
        presetPill = ctx.pill("预设：通用助手", PillTone.NEUTRAL).apply {
            maxWidth = ctx.dp(108)
            ellipsize = android.text.TextUtils.TruncateAt.END
            contentDescription = "切换预设助手"
            setOnClickListener { showPresetPicker() }
        }
        val voiceEntry = ctx.iconButton(
            R.drawable.ic_voice,
            description = "打开 ZipVoice 声音设置",
            accent = true,
            sizeDp = 40,
        ).apply {
            setOnClickListener { navigateTo("tts") }
        }
        val menuEntry = ctx.iconButton(
            R.drawable.ic_menu,
            description = "打开会话侧栏",
            sizeDp = 40,
        ).apply {
            setOnClickListener { openDrawer() }
        }
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }
            addView(menuEntry, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            addView(
                View(ctx),
                LinearLayout.LayoutParams(0, 1, 1f),
            )
            addView(presetPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = ctx.dp(6) })
            addView(topModelPill)
            addView(voiceEntry, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)).apply {
                leftMargin = ctx.dp(7)
            })
        }
        chatHeader = topBar
        root.addView(chatHeader)

        autoSpeak = CheckBox(ctx).apply {
            text = "自动播报"
            textSize = 10f
            setTextColor(COLOR_MUTED)
            includeFontPadding = false
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            buttonTintList = android.content.res.ColorStateList.valueOf(COLOR_PRIMARY)
            isChecked = ctx.appContainer.settings.ttsAutoSpeak
            setOnCheckedChangeListener { _, checked ->
                val currentApp = app ?: return@setOnCheckedChangeListener
                currentApp.settings.ttsAutoSpeak = checked
                if (viewAlive) {
                    status.text = if (checked) {
                        "自动语音回复已开启"
                    } else {
                        "自动语音回复已关闭；仍可点单条消息下的「朗读」"
                    }
                }
            }
        }
        voiceState = ctx.label(voiceAvailabilityLabel(ctx.appContainer), 9.5f, COLOR_MUTED)
        voiceCard = buildVoiceCard(ctx)
        root.addView(voiceCard)

        scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
            clipToPadding = false
            setPadding(0, ctx.dp(2), 0, ctx.dp(6))
        }
        transcript = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(
            transcript,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(scroll)

        status = ctx.label("尚未加载模型", 11.5f, COLOR_MUTED).apply {
            maxLines = 3
            setLineSpacing(0f, 1.08f)
            setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 13f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(7) }
        }
        root.addView(status)

        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(7) }
        }
        val stop = actionChip(ctx, "停止", emphasized = true) { stopTextOrVoice() }
        val clear = actionChip(ctx, "清空会话", emphasized = false) { clearConversation() }
        actions.addView(stop)
        actions.addView(clear, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = ctx.dp(7) })
        actions.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(ctx.monoLabel("LOCAL ONLY", 8.5f, COLOR_SUBTLE))
        actionsRow = actions
        root.addView(actionsRow)

        quickToolsRow = buildQuickToolsRow(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }
        }
        root.addView(quickToolsRow)

        attachmentsHost = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }
        }
        root.addView(attachmentsHost)

        input = EditText(ctx).apply {
            hint = "输入消息…"
            setHintTextColor(COLOR_SUBTLE)
            setTextColor(COLOR_TEXT)
            textSize = 15f
            background = null
            includeFontPadding = false
            minLines = 1
            maxLines = 4
            minHeight = 0
            setPadding(ctx.dp(12), ctx.dp(9), ctx.dp(8), ctx.dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (draftInput.isNotEmpty()) {
                setText(draftInput)
                setSelection(text?.length ?: 0)
            }
        }
        draftInput = ""
        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(ctx.dp(6), ctx.dp(4), ctx.dp(5), ctx.dp(4))
            background = ctx.roundedDrawable(COLOR_SURFACE, 25f, COLOR_BORDER)
            elevation = ctx.dpF(1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        inputRow.addView(input)
        val attach = TextView(ctx).apply {
            text = "＋"
            textSize = 20f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(COLOR_MUTED)
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            contentDescription = "添加附件文件"
            isClickable = true
            isFocusable = true
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 22f)
            setOnClickListener { showAttachMenu() }
            layoutParams = LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)).apply {
                rightMargin = ctx.dp(4)
            }
        }
        inputRow.addView(attach)
        val send = TextView(ctx).apply {
            text = "↑"
            textSize = 22f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(android.graphics.Color.WHITE)
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            contentDescription = "发送消息"
            isClickable = true
            isFocusable = true
            background = ctx.roundedDrawable(COLOR_PRIMARY, 22f)
            setOnClickListener { sendMessage() }
            layoutParams = LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44))
        }
        inputRow.addView(send)
        root.addView(inputRow)
        val rootContainer = SwipeDrawerContainer(
            ctx,
            isOpen = { drawerOpen },
            onOpen = { openDrawer() },
            onClose = { closeDrawer() },
        ).apply {
            setBackgroundColor(COLOR_BG)
        }
        rootContainer.addView(
            root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        drawerScrim = View(ctx).apply {
            setBackgroundColor(Color.parseColor("#66000000"))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeDrawer() }
        }
        rootContainer.addView(
            drawerScrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        drawerWidthPx = minOf(
            (resources.displayMetrics.widthPixels * 0.84f).toInt(),
            ctx.dp(380),
        )
        drawerPanel = buildConversationDrawer(ctx).apply {
            visibility = View.INVISIBLE
            translationX = -drawerWidthPx.toFloat()
        }
        rootContainer.addView(
            drawerPanel,
            FrameLayout.LayoutParams(
                drawerWidthPx,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ),
        )
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            chatHeader.isVisible = !imeVisible
            voiceCard.isVisible = !imeVisible
            actionsRow.isVisible = !imeVisible
            if (imeVisible != lastImeVisible) {
                lastImeVisible = imeVisible
                scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
            }
            insets
        }
        if (attachments.isNotEmpty()) renderAttachments()
        ViewCompat.requestApplyInsets(rootContainer)
        viewAlive = true
        return rootContainer
    }

    private fun buildVoiceCard(ctx: android.content.Context): View {
        val card = ctx.softCard().apply {
            setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(8), ctx.dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(6) }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "打开 ZipVoice 声音设置"
            setOnClickListener { navigateTo("tts") }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(ctx.iconTile(R.drawable.ic_voice, sizeDp = 30))
        val copy = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(8), 0, ctx.dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(ctx.label("AI 语音回复", 11.5f, COLOR_TEXT, bold = true))
        voiceState.maxLines = 1
        voiceState.textSize = 9.5f
        copy.addView(voiceState)
        head.addView(copy)
        head.addView(ctx.iconView(R.drawable.ic_chevron_right, COLOR_MUTED, 16))
        row.addView(head)
        autoSpeak.textSize = 10f
        autoSpeak.includeFontPadding = false
        autoSpeak.minHeight = 0
        autoSpeak.minimumHeight = 0
        autoSpeak.setPadding(ctx.dp(4), 0, 0, 0)
        row.addView(autoSpeak)
        card.addView(row)
        return card
    }

    private fun actionChip(
        ctx: android.content.Context,
        text: String,
        emphasized: Boolean,
        onClick: () -> Unit,
    ): TextView = ctx.label(
        text,
        12f,
        if (emphasized) COLOR_PRIMARY_DARK else COLOR_MUTED,
        bold = emphasized,
    ).apply {
        gravity = Gravity.CENTER
        setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
        background = ctx.roundedDrawable(
            if (emphasized) COLOR_PRIMARY_SOFT else COLOR_SURFACE,
            100f,
            if (emphasized) null else COLOR_BORDER,
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun showEmptyState() {
        if (emptyState != null || !isAdded) return
        val ctx = requireContext()
        val card = ctx.card().apply {
            isClickable = true
            isFocusable = true
            contentDescription = "前往模型页导入 GGUF"
            setOnClickListener { navigateTo("models") }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(22)
                bottomMargin = ctx.dp(22)
            }
        }
        card.addView(ctx.iconTile(R.drawable.ic_sparkle, sizeDp = 42))
        card.addView(ctx.eyebrow("Offline Chat").apply {
            setPadding(0, ctx.dp(14), 0, 0)
        })
        card.addView(ctx.label("开始一段本地对话", 18f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(5), 0, ctx.dp(5))
        })
        card.addView(ctx.label(
            "先在「模型」页下载或导入 GGUF。对话、附件、会话历史和声音参考都只保存在这台手机上，只有你主动下载模型时才会联网。",
            12.5f,
            COLOR_MUTED,
        ).apply {
            setLineSpacing(0f, 1.16f)
        })
        val tags = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ctx.dp(12), 0, 0)
        }
        tags.addView(ctx.pill("本地推理"))
        tags.addView(ctx.pill("默认 NPU", PillTone.BLUE).apply {
            setPadding(ctx.dp(9), ctx.dp(5), ctx.dp(9), ctx.dp(5))
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = ctx.dp(6) })
        card.addView(tags)
        emptyState = card
        transcript.addView(card)
    }

    private fun buildQuickToolsRow(ctx: android.content.Context): View {
        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        knowledgePill = toolChip(ctx, "知识库：无 ▾") { showKnowledgePicker() }
        row.addView(knowledgePill)
        for ((tool, label) in listOf(
            ToolRegistry.CALCULATOR to "∑ 计算",
            ToolRegistry.DATETIME to "◷ 时间",
            ToolRegistry.WEB_SEARCH to "⌕ 搜索",
            ToolRegistry.KNOWLEDGE_SEARCH to "▤ 知识库检索",
        )) {
            val chip = toolChip(ctx, label) { togglePendingTool(tool) }
            toolChips[tool] = chip
            row.addView(
                chip,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = ctx.dp(6) },
            )
        }
        scroll.addView(row)
        return scroll
    }

    private fun toolChip(ctx: android.content.Context, text: String, onClick: () -> Unit): TextView =
        ctx.label(text, 10.5f, COLOR_MUTED, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_SURFACE, 100f, COLOR_BORDER)
            setPadding(ctx.dp(9), ctx.dp(5), ctx.dp(9), ctx.dp(5))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun togglePendingTool(tool: String) {
        val ctx = requireContext()
        val settings = ctx.appContainer.settings
        if (tool == ToolRegistry.CALCULATOR && !settings.calculatorToolEnabled) {
            setStatus("计算器工具已在「设置」中关闭", StatusTone.WARN)
            return
        }
        if (tool == ToolRegistry.DATETIME && !settings.dateTimeToolEnabled) {
            setStatus("日期时间工具已在「设置」中关闭", StatusTone.WARN)
            return
        }
        if (tool == ToolRegistry.KNOWLEDGE_SEARCH && !settings.knowledgeToolEnabled) {
            setStatus("知识库检索已在「设置」中关闭", StatusTone.WARN)
            return
        }
        if (tool == ToolRegistry.WEB_SEARCH && !settings.webSearchEnabled) {
            setStatus("联网搜索未开启，请先到「设置」开启", StatusTone.WARN)
            return
        }
        if (tool == ToolRegistry.KNOWLEDGE_SEARCH && vm.currentKnowledgeBaseId() == null) {
            setStatus("请先选择知识库（点左侧「知识库：无」）", StatusTone.WARN)
            return
        }
        pendingTool = if (pendingTool == tool) null else tool
        updateQuickToolUi()
        status.text = pendingTool?.let {
            "已选择工具：${ToolRegistry.displayName(it)}（发送时生效）"
        } ?: "已取消工具选择"
        status.setTextColor(COLOR_PRIMARY)
    }

    private fun updateQuickToolUi() {
        if (!isAdded) return
        val ctx = requireContext()
        for ((tool, chip) in toolChips) {
            val selected = pendingTool == tool
            chip.background = ctx.roundedDrawable(
                if (selected) COLOR_PRIMARY_SOFT else COLOR_SURFACE,
                100f,
                if (selected) COLOR_PRIMARY else COLOR_BORDER,
            )
            chip.setTextColor(if (selected) COLOR_PRIMARY_DARK else COLOR_MUTED)
        }
    }

    private fun refreshHeaderPills() {
        if (!isAdded || !::presetPill.isInitialized || !::knowledgePill.isInitialized) return
        val ctx = requireContext()
        val preset: AssistantPreset = vm.currentPreset()
        presetPill.text = ctx.getString(R.string.chat_preset_pill, preset.name.take(8))
        presetPill.contentDescription = "当前预设：${preset.name}"
        val baseId = vm.currentKnowledgeBaseId()
        if (baseId == null) {
            knowledgePill.text = "知识库：无 ▾"
            knowledgePill.setTextColor(COLOR_MUTED)
        } else {
            knowledgePill.text = "知识库：… ▾"
            knowledgePill.setTextColor(COLOR_PRIMARY_DARK)
            viewLifecycleOwner.lifecycleScope.launch {
                val name = withContext(Dispatchers.IO) {
                    runCatching { ctx.appContainer.knowledgeStore.findBase(baseId)?.name }.getOrNull()
                } ?: "已删除"
                if (isAdded && vm.currentKnowledgeBaseId() == baseId) {
                    knowledgePill.text = ctx.getString(R.string.chat_knowledge_pill, name.take(8))
                }
            }
        }
        updateQuickToolUi()
    }

    private fun showPresetPicker() {
        if (!isAdded) return
        val presets = vm.presetList()
        if (presets.isEmpty()) return
        val currentId = vm.currentPreset().id
        val labels = presets.map { p ->
            val mark = if (p.id == currentId) "✓ " else ""
            "$mark${p.name}"
        }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("选择预设助手")
            .setItems(labels) { _, which ->
                val preset = presets[which]
                vm.setConversationPreset(preset.id)
                refreshHeaderPills()
                status.text = getString(R.string.chat_preset_switched, preset.name)
                status.setTextColor(COLOR_PRIMARY)
            }
            .setNeutralButton("管理预设") { _, _ -> navigateTo("presets") }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showKnowledgePicker() {
        if (!isAdded) return
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val bases = withContext(Dispatchers.IO) {
                runCatching { ctx.appContainer.knowledgeStore.listBases() }.getOrDefault(emptyList())
            }
            if (!isAdded) return@launch
            val labels = (listOf("不使用知识库") + bases.map { it.name }).toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle("本会话启用知识库")
                .setItems(labels) { _, which ->
                    vm.setKnowledgeBase(if (which == 0) null else bases[which - 1].id)
                    refreshHeaderPills()
                    status.text = if (which == 0) {
                        "本会话不使用知识库"
                    } else {
                        "已启用知识库：${bases[which - 1].name}"
                    }
                    status.setTextColor(COLOR_PRIMARY)
                }
                .setNeutralButton("管理知识库") { _, _ -> navigateTo("knowledge") }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun navigateTo(target: String) {
        parentFragmentManager.setFragmentResult(
            MainActivity.NAVIGATION_RESULT,
            Bundle().apply { putString("target", target) },
        )
    }

    private fun buildConversationDrawer(ctx: android.content.Context): LinearLayout {
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            elevation = ctx.dpF(10f)
            setPadding(ctx.dp(14), ctx.dp(18), ctx.dp(14), ctx.dp(14))
        }
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCopy = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        titleCopy.addView(ctx.monoLabel("POCKETMOE", 9.5f, COLOR_PRIMARY, bold = true))
        titleCopy.addView(ctx.label("对话", 21f, COLOR_TEXT, bold = true))
        topRow.addView(titleCopy)
        val newChat = ctx.label("＋ 新对话", 11.5f, Color.WHITE, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY, 100f)
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { createNewConversation() }
        }
        topRow.addView(newChat)
        val close = ctx.label("×", 20f, COLOR_MUTED).apply {
            setPadding(ctx.dp(10), ctx.dp(0), ctx.dp(2), ctx.dp(4))
            isClickable = true
            isFocusable = true
            contentDescription = "关闭会话侧栏"
            setOnClickListener { closeDrawer() }
        }
        topRow.addView(close)
        panel.addView(topRow)

        drawerSearch = EditText(ctx).apply {
            hint = "搜索对话"
            textSize = 13f
            setSingleLine()
            setPadding(ctx.dp(12), ctx.dp(9), ctx.dp(12), ctx.dp(9))
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 16f, COLOR_BORDER)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    refreshDrawerList()
                }
            })
        }
        panel.addView(
            drawerSearch,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(12) },
        )

        val listScroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = ctx.dp(8) }
        }
        drawerListHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(
            drawerListHost,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(listScroll)
        panel.addView(
            ctx.label("会话保存在本机 · 点击切换，长按更多（重命名/置顶/导出/删除）", 9.5f, COLOR_MUTED).apply {
                setPadding(0, ctx.dp(8), 0, 0)
            },
        )
        return panel
    }

    private fun openDrawer() {
        if (!::drawerPanel.isInitialized) return
        refreshDrawerList()
        drawerOpen = true
        drawerScrim.visibility = View.VISIBLE
        drawerScrim.alpha = 0f
        drawerPanel.visibility = View.VISIBLE
        drawerPanel.translationX = -drawerWidthPx.toFloat()
        drawerPanel.animate().translationX(0f).setDuration(180L).start()
        drawerScrim.animate().alpha(1f).setDuration(180L).start()
    }

    private fun closeDrawer() {
        if (!::drawerPanel.isInitialized || !drawerOpen) return
        drawerOpen = false
        drawerPanel.animate()
            .translationX(-drawerWidthPx.toFloat())
            .setDuration(150L)
            .withEndAction {
                drawerPanel.visibility = View.INVISIBLE
                drawerScrim.visibility = View.GONE
            }
            .start()
        drawerScrim.animate().alpha(0f).setDuration(150L).start()
    }

    private fun refreshDrawerList() {
        if (!isAdded || !::drawerListHost.isInitialized) return
        val ctx = requireContext()
        val query = drawerSearch.text?.toString()?.trim().orEmpty()
        drawerListJob?.cancel()
        drawerListJob = viewLifecycleOwner.lifecycleScope.launch {
            val all = vm.listConversations()
            if (!isAdded || !::drawerListHost.isInitialized) return@launch
            val conversations = all.filter { conversation ->
                query.isEmpty() ||
                    conversation.title.contains(query, ignoreCase = true) ||
                    conversation.messages.any { it.text.contains(query, ignoreCase = true) }
            }
            renderDrawerList(ctx, conversations, query)
        }
    }

    private fun renderDrawerList(
        ctx: Context,
        conversations: List<Conversation>,
        query: String,
    ) {
        drawerListHost.removeAllViews()
        if (conversations.isEmpty()) {
            drawerListHost.addView(
                ctx.label(
                    if (query.isEmpty()) "还没有对话" else "没有匹配的对话",
                    12f,
                    COLOR_MUTED,
                ).apply { setPadding(ctx.dp(8), ctx.dp(14), 0, 0) },
            )
            return
        }
        val groups = linkedMapOf(
            "今天" to mutableListOf<Conversation>(),
            "昨天" to mutableListOf(),
            "本周" to mutableListOf(),
            "更早" to mutableListOf(),
        )
        val today = java.time.LocalDate.now()
        for (conversation in conversations) {
            val date = java.time.Instant.ofEpochMilli(conversation.updatedAt)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate()
            val group = when {
                date == today -> "今天"
                date == today.minusDays(1) -> "昨天"
                !date.isBefore(today.minusDays(6)) -> "本周"
                else -> "更早"
            }
            groups.getValue(group).add(conversation)
        }
        for ((label, items) in groups) {
            if (items.isEmpty()) continue
            drawerListHost.addView(
                ctx.label(label, 10.5f, COLOR_MUTED, bold = true).apply {
                    setPadding(ctx.dp(6), ctx.dp(10), 0, ctx.dp(4))
                },
            )
            for (conversation in items) {
                val selected = conversation.id == vm.currentConversationId
                val item = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = if (selected) {
                        ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 14f, COLOR_BORDER)
                    } else {
                        null
                    }
                    setPadding(ctx.dp(10), ctx.dp(9), ctx.dp(10), ctx.dp(9))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { switchConversation(conversation.id) }
                    setOnLongClickListener {
                        showConversationOptions(conversation)
                        true
                    }
                }
                item.addView(
                    ctx.label(
                        (if (conversation.pinned) "📌 " else "") + conversation.title,
                        13f,
                        if (selected) COLOR_PRIMARY_DARK else COLOR_TEXT,
                        bold = selected,
                    ).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                )
                val preview = conversation.messages.lastOrNull()?.text
                    ?.replace('\n', ' ')
                    ?.take(40)
                    .orEmpty()
                val time = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(java.util.Date(conversation.updatedAt))
                val subtitle = buildString {
                    append(conversation.messages.size)
                    append(" 条 · ")
                    append(time)
                    if (preview.isNotBlank()) {
                        append(" · ")
                        append(preview)
                    }
                }
                item.addView(
                    ctx.label(subtitle, 9.5f, COLOR_MUTED).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, ctx.dp(2), 0, 0)
                    },
                )
                drawerListHost.addView(
                    item,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = ctx.dp(4) },
                )
            }
        }
    }

    private fun renderConversationMessages() {
        val ctx = requireContext()
        transcript.removeAllViews()
        emptyState = null
        val messages = vm.messages.value
        val total = messages.size
        val start = maxOf(0, total - transcriptWindow)
        if (start > 0) {
            val more = ctx.label("显示更早的 $start 条消息", 11.5f, COLOR_PRIMARY, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, ctx.dp(10), 0, ctx.dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    transcriptWindow += MESSAGE_WINDOW
                    renderConversationMessages()
                }
            }
            transcript.addView(
                more,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        for (index in start until total) {
            val message = messages[index]
            if (message.role == ChatMessage.TOOL) {
                addToolCardView(message)
            } else {
                addMessageView(message.role, message.text, index, message.citations)
            }
        }
        if (messages.isEmpty()) showEmptyState()
    }

    private fun resetTurnUi() {
        turnUserView = null
        assistantUi = null
        lastAssistantSpeakButton = null
    }

    private fun applyStatusTone(tone: StatusTone?) {
        when (tone) {
            StatusTone.MUTED -> status.setTextColor(COLOR_MUTED)
            StatusTone.WARN -> status.setTextColor(COLOR_WARN)
            StatusTone.ERROR -> status.setTextColor(COLOR_ERROR)
            StatusTone.PRIMARY -> status.setTextColor(COLOR_PRIMARY)
            null -> Unit
        }
    }

    private fun setStatus(text: String, tone: StatusTone? = null) {
        if (!isAdded || !::status.isInitialized) return
        status.text = text
        if (tone != null) applyStatusTone(tone)
    }

    private fun onChatEvent(event: ChatEvent) {
        if (event is ChatEvent.StopVoice) {
            val run = interruptVoice() ?: return
            app?.ioScope?.launch { cleanupVoiceRun(run) }
            return
        }
        if (event.epoch != vm.conversationEpoch) return
        when (event) {
            is ChatEvent.Status -> {
                status.text = event.text
                applyStatusTone(event.tone)
            }
            is ChatEvent.AssistantStarted -> {
                if (!viewAlive) return
                val ui = addMessageView(ChatMessage.ASSISTANT, "")
                assistantUi = ui
                lastAssistantSpeakButton = ui.speakButton
            }
            is ChatEvent.AssistantReset -> {
                if (!viewAlive) return
                removeMessageView(assistantUi?.container)
                assistantUi = null
                lastAssistantSpeakButton = null
            }
            is ChatEvent.ToolCard -> {
                if (!viewAlive) return
                addToolCardView(event.message)
                scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
            }
            is ChatEvent.MessagesChanged -> {
                if (!viewAlive) return
                resetTurnUi()
                transcriptWindow = MESSAGE_WINDOW
                renderConversationMessages()
                scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
            }
            is ChatEvent.AssistantText -> {
                assistantUi?.content?.text = MarkdownLite.render(event.text)
                scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
            }
            is ChatEvent.TurnFinalized -> handleTurnFinalized(event)
            is ChatEvent.ConversationActionCompleted -> handleConversationAction(event)
            is ChatEvent.ConversationLoaded -> {
                if (event.failed) {
                    status.text = "会话加载失败"
                } else {
                    transcriptWindow = MESSAGE_WINDOW
                    renderConversationMessages()
                    refreshHeaderPills()
                    if (event.messageCount > 0) {
                        status.text = getString(R.string.chat_restored_messages, event.messageCount)
                    }
                }
            }
            is ChatEvent.VoiceAutoSpeak -> startReplyVoice(
                rawText = event.text,
                speakButton = lastAssistantSpeakButton,
                automatic = true,
            )
            is ChatEvent.StopVoice -> Unit
        }
    }

    private fun handleTurnFinalized(event: ChatEvent.TurnFinalized) {
        val ui = assistantUi
        val reply = event.reply
        if (reply.isNotEmpty()) {
            if (ui != null) {
                renderAssistantRich(ui, reply, event.citations)
            } else if (viewAlive) {
                val created = addMessageView(
                    ChatMessage.ASSISTANT,
                    reply,
                    vm.messages.value.lastIndex.coerceAtLeast(-1),
                    event.citations,
                )
                assistantUi = created
                lastAssistantSpeakButton = created.speakButton
            }
            if (event.outcome == TurnOutcome.FINISHED) {
                lastAssistantSpeakButton?.let { button ->
                    button.isVisible = true
                    configureSpeakButton(button, reply)
                }
            }
        } else if (event.outcome == TurnOutcome.FINISHED) {
            removeMessageView(ui?.container)
        } else {
            if (viewAlive) {
                transcript.removeView(turnUserView)
                removeMessageView(ui?.container)
                event.restoreInput?.let { text ->
                    input.setText(text)
                    input.setSelection(input.text?.length ?: 0)
                }
            }
            event.restoreInput?.let { draftInput = it }
        }
        event.statusText?.let { status.text = it }
    }

    private fun handleConversationAction(event: ChatEvent.ConversationActionCompleted) {
        if (!isAdded) return
        refreshDrawerList()
        if (event.failed) {
            status.text = "会话操作失败"
            status.setTextColor(COLOR_ERROR)
            if (event.action != "delete" || event.changedCurrent) {
                transcriptWindow = MESSAGE_WINDOW
                renderConversationMessages()
            }
            return
        }
        if (event.action == "meta") {
            refreshHeaderPills()
            return
        }
        if (event.action == "rename" || event.action == "pin") {
            return
        }
        if (event.action == "delete" && !event.changedCurrent) return
        transcriptWindow = MESSAGE_WINDOW
        renderConversationMessages()
        refreshHeaderPills()
        status.setTextColor(COLOR_MUTED)
        status.text = when (event.action) {
            "new" -> "新对话"
            "clear" -> "会话已清空"
            else -> if (event.messageCount == 0) "新对话" else "已切换会话（${event.messageCount} 条）"
        }
        if (event.action == "new" || event.action == "switch" || event.action == "clear") {
            closeDrawer()
        }
    }

    private fun clearCurrentAttachments() {
        val currentApp = app ?: return
        if (attachments.isEmpty()) return
        attachments.forEach { currentApp.attachmentStore.delete(it) }
        attachments.clear()
        renderAttachments()
    }

    private fun switchConversation(id: String) {
        if (id == vm.currentConversationId) {
            closeDrawer()
            return
        }
        val interrupted = interruptVoice()
        if (interrupted != null) app?.ioScope?.launch { cleanupVoiceRun(interrupted) }
        vm.switchConversation(id)
        transcriptWindow = MESSAGE_WINDOW
        input.text.clear()
        draftInput = ""
        clearCurrentAttachments()
        pendingTool = null
        updateQuickToolUi()
        resetTurnUi()
        status.setTextColor(COLOR_MUTED)
        status.text = "正在切换会话…"
        closeDrawer()
    }

    private fun startNewConversation() {
        val interrupted = interruptVoice()
        if (interrupted != null) app?.ioScope?.launch { cleanupVoiceRun(interrupted) }
        vm.startNewConversation()
        transcriptWindow = MESSAGE_WINDOW
        input.text.clear()
        draftInput = ""
        clearCurrentAttachments()
        pendingTool = null
        updateQuickToolUi()
        resetTurnUi()
        transcript.removeAllViews()
        emptyState = null
        showEmptyState()
        status.setTextColor(COLOR_MUTED)
        status.text = "正在新建对话…"
        closeDrawer()
    }

    private fun createNewConversation() {
        startNewConversation()
    }

    private fun confirmDeleteConversation(conversation: Conversation) {
        if (!isAdded) return
        AlertDialog.Builder(requireContext())
            .setTitle("删除对话？")
            .setMessage(conversation.title)
            .setPositiveButton("删除") { _, _ ->
                val deletingCurrent = conversation.id == vm.currentConversationId
                if (deletingCurrent) {
                    val interrupted = interruptVoice()
                    if (interrupted != null) app?.ioScope?.launch { cleanupVoiceRun(interrupted) }
                }
                vm.deleteConversation(conversation.id)
                if (deletingCurrent) {
                    clearCurrentAttachments()
                    transcriptWindow = MESSAGE_WINDOW
                    input.text.clear()
                    draftInput = ""
                    resetTurnUi()
                    transcript.removeAllViews()
                    emptyState = null
                    showEmptyState()
                    status.setTextColor(COLOR_MUTED)
                    status.text = "正在删除会话…"
                }
                refreshDrawerList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showConversationOptions(conversation: Conversation) {
        if (!isAdded) return
        val options = arrayOf(
            "重命名",
            if (conversation.pinned) "取消置顶" else "置顶",
            "导出为 Markdown",
            "导出为 JSON",
            "删除",
        )
        AlertDialog.Builder(requireContext())
            .setTitle(conversation.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRenameDialog(conversation)
                    1 -> {
                        vm.setPinned(conversation.id, !conversation.pinned)
                        status.text = if (conversation.pinned) "已取消置顶" else "已置顶"
                        status.setTextColor(COLOR_PRIMARY)
                    }
                    2 -> startExportConversation(conversation.id, "md")
                    3 -> startExportConversation(conversation.id, "json")
                    else -> confirmDeleteConversation(conversation)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenameDialog(conversation: Conversation) {
        if (!isAdded) return
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(conversation.title)
            setSingleLine(true)
            setSelection(text?.length ?: 0)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        AlertDialog.Builder(ctx)
            .setTitle("重命名会话")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    status.text = "名称不能为空"
                    status.setTextColor(COLOR_ERROR)
                } else {
                    vm.renameConversation(conversation.id, name)
                    status.text = "已重命名"
                    status.setTextColor(COLOR_PRIMARY)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startExportConversation(id: String, format: String) {
        exportConversationId = id
        exportFormat = format
        viewLifecycleOwner.lifecycleScope.launch {
            val title = runCatching {
                vm.listConversations().firstOrNull { it.id == id }?.title
            }.getOrNull()
            val safe = (title ?: "conversation")
                .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
                .take(40)
                .ifBlank { "conversation" }
            exportPicker.launch(if (format == "json") "$safe.json" else "$safe.md")
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        runCatching { requireActivity().application.registerComponentCallbacks(memoryCallbacks) }
        refreshModelOverview()
        refreshHeaderPills()
        refreshVoiceState(requireContext().appContainer)
        status.text = "正在恢复会话…"
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (drawerOpen) {
                        closeDrawer()
                    } else {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
        vm.setViewActive(true)
        viewLifecycleOwner.lifecycleScope.launch {
            vm.events.collect { event -> onChatEvent(event) }
        }
        if (vm.conversationLoaded.value) {
            transcriptWindow = MESSAGE_WINDOW
            renderConversationMessages()
            val count = vm.messages.value.size
            if (count > 0) status.text = getString(R.string.chat_restored_messages, count)
        } else {
            vm.ensureConversationLoaded()
        }
    }

    private fun refreshModelOverview() {
        topModelPill.text = vm.refreshModelOverview()
    }

    private fun addMessageView(
        role: String,
        text: String,
        messageIndex: Int = -1,
        citations: List<String> = emptyList(),
    ): MessageUi {
        val ctx = requireContext()
        emptyState?.let { state ->
            transcript.removeView(state)
            emptyState = null
        }
        val isUser = role == ChatMessage.USER
        val wrapper = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(5)
                bottomMargin = ctx.dp(7)
            }
        }
        val tv = TextView(ctx).apply {
            textSize = 15f
            includeFontPadding = false
            setLineSpacing(0f, 1.18f)
            setTextColor(if (isUser) COLOR_PRIMARY_DARK else COLOR_TEXT)
            this.text = when {
                isUser -> userDisplayText(text)
                text.isBlank() -> "正在思考…"
                else -> MarkdownLite.render(text)
            }
        }
        if (isUser) {
            tv.maxWidth = (resources.displayMetrics.widthPixels - ctx.dp(76)).coerceAtLeast(ctx.dp(180))
            tv.setPadding(ctx.dp(14), ctx.dp(11), ctx.dp(14), ctx.dp(11))
            tv.background = ctx.roundedDrawable(
                Color.parseColor("#DCEEE4"),
                18f,
                Color.parseColor("#C5E1D1"),
            )
            val userColumn = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                addView(tv)
                val actions = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, ctx.dp(4), 0, 0)
                }
                actions.addView(messageActionChip(ctx, "复制") { copyToClipboard(text) })
                actions.addView(
                    messageActionChip(ctx, "编辑重发") { showEditMessageDialog(messageIndex, text) },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = ctx.dp(6) },
                )
                addView(actions)
            }
            wrapper.addView(
                userColumn,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END,
                ),
            )
            transcript.addView(wrapper)
            scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
            return MessageUi(container = wrapper, content = tv)
        }

        val speak = compactSpeakButton(ctx).apply {
            isVisible = text.isNotBlank()
            if (text.isNotBlank()) configureSpeakButton(this, text)
        }
        tv.setPadding(0, 0, 0, 0)
        val contentHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        contentHost.addView(
            tv,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(7), 0, 0)
        }
        actionRow.addView(speak)
        actionRow.addView(
            messageActionChip(ctx, "复制") { copyToClipboard(text) },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) },
        )
        actionRow.addView(
            messageActionChip(ctx, "重新生成") { regenerateLastMessage() },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = ctx.dp(6) },
        )
        val bubble = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(14), ctx.dp(11), ctx.dp(14), ctx.dp(9))
            background = ctx.roundedDrawable(COLOR_SURFACE, 18f, COLOR_BORDER)
            addView(contentHost)
            addView(actionRow)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, 0, ctx.dp(18), 0)
            addView(ctx.iconTile(R.drawable.ic_sparkle, sizeDp = 30))
            addView(bubble, LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { leftMargin = ctx.dp(8) })
        }
        wrapper.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START,
            ),
        )
        transcript.addView(wrapper)
        val ui = MessageUi(container = wrapper, content = tv, contentHost = contentHost, speakButton = speak)
        if (text.isNotBlank()) {
            renderAssistantRich(ui, text, citations)
        }
        scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
        return ui
    }

    private fun messageActionChip(ctx: Context, text: String, onClick: () -> Unit): TextView =
        ctx.label(text, 11f, COLOR_PRIMARY, bold = true).apply {
            background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 100f)
            setPadding(ctx.dp(9), ctx.dp(4), ctx.dp(9), ctx.dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun copyToClipboard(text: String) {
        if (!isAdded) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("PocketAI", text))
        status.text = "已复制到剪贴板"
        status.setTextColor(COLOR_PRIMARY)
    }

    /** Rich final rendering: fenced code blocks with copy buttons, folding, citations. */
    private fun renderAssistantRich(ui: MessageUi, rawText: String, citations: List<String>) {
        val ctx = context ?: return
        val host = ui.contentHost ?: return
        host.removeAllViews()
        val long = rawText.length > FOLD_THRESHOLD_CHARS
        val shown = if (long && !ui.expanded) rawText.take(FOLD_PREVIEW_CHARS) else rawText
        val segments = CodeFences.split(shown)
        if (segments.isEmpty()) {
            host.addView(plainAssistantText(ctx, MarkdownLite.render(if (rawText.isBlank()) "" else "…")))
        } else {
            for (segment in segments) {
                if (segment.isCode) {
                    host.addView(buildCodeBlockView(ctx, segment.language, segment.text))
                } else {
                    host.addView(plainAssistantText(ctx, MarkdownLite.render(segment.text)))
                }
            }
            if (long && !ui.expanded) {
                host.addView(
                    plainAssistantText(
                        ctx,
                        MarkdownLite.render("…（已折叠 ${rawText.length - FOLD_PREVIEW_CHARS} 字）"),
                    ),
                )
            }
        }
        if (long) {
            val toggle = messageActionChip(ctx, if (ui.expanded) "收起" else "展开全文") {
                ui.expanded = !ui.expanded
                renderAssistantRich(ui, rawText, citations)
            }
            host.addView(
                toggle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(4) },
            )
        }
        if (citations.isNotEmpty()) {
            val citeBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(10), ctx.dp(7), ctx.dp(10), ctx.dp(7))
                background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(6) }
            }
            citeBox.addView(ctx.label("引用来源", 10.5f, COLOR_PRIMARY_DARK, bold = true))
            citations.forEachIndexed { index, citation ->
                citeBox.addView(
                    ctx.label("[${index + 1}] $citation", 10.5f, COLOR_MUTED).apply {
                        setPadding(0, ctx.dp(2), 0, 0)
                    },
                )
            }
            host.addView(citeBox)
        }
        val firstText = (0 until host.childCount)
            .map { host.getChildAt(it) }
            .firstOrNull { it is TextView }
        if (firstText is TextView) ui.content = firstText
    }

    private fun plainAssistantText(ctx: Context, content: CharSequence): TextView =
        TextView(ctx).apply {
            textSize = 15f
            includeFontPadding = false
            setLineSpacing(0f, 1.18f)
            setTextColor(COLOR_TEXT)
            text = content
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    private fun buildCodeBlockView(ctx: Context, language: String, code: String): LinearLayout {
        val block = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 12f, COLOR_BORDER)
            setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(4)
                bottomMargin = ctx.dp(4)
            }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ctx.monoLabel(
                language.ifBlank { "CODE" }.uppercase(Locale.US).take(16),
                9.5f,
                COLOR_MUTED,
                bold = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        header.addView(messageActionChip(ctx, "复制代码") { copyToClipboard(code) })
        block.addView(header)
        block.addView(
            TextView(ctx).apply {
                text = code
                textSize = 12.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(COLOR_TEXT)
                includeFontPadding = false
                setLineSpacing(0f, 1.12f)
                setTextIsSelectable(true)
                setPadding(0, ctx.dp(4), 0, 0)
            },
        )
        return block
    }

    private fun addToolCardView(card: ChatMessage) {
        val ctx = requireContext()
        emptyState?.let { state ->
            transcript.removeView(state)
            emptyState = null
        }
        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_BORDER)
            setPadding(ctx.dp(11), ctx.dp(8), ctx.dp(11), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(4)
                bottomMargin = ctx.dp(6)
            }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ctx.label(
                "🔧 工具 · ${card.toolName ?: "未知"}",
                11.5f,
                if (card.toolError) COLOR_ERROR else COLOR_PRIMARY_DARK,
                bold = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val toggle = ctx.label("展开", 11f, COLOR_PRIMARY, bold = true).apply {
            isClickable = true
            isFocusable = true
            setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(2), ctx.dp(2))
        }
        header.addView(toggle)
        wrapper.addView(header)
        if (!card.toolArgs.isNullOrBlank()) {
            wrapper.addView(
                ctx.label("参数：${card.toolArgs}", 10.5f, COLOR_MUTED).apply {
                    setPadding(0, ctx.dp(3), 0, 0)
                },
            )
        }
        val detail = ctx.label(
            if (card.toolError) "错误：${card.toolResult.orEmpty()}" else card.toolResult.orEmpty(),
            11f,
            if (card.toolError) COLOR_ERROR else COLOR_TEXT,
        ).apply {
            visibility = View.GONE
            setPadding(0, ctx.dp(4), 0, 0)
        }
        wrapper.addView(detail)
        toggle.setOnClickListener {
            val show = detail.visibility != View.VISIBLE
            detail.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "收起" else "展开"
        }
        transcript.addView(wrapper)
        scroll.post { if (viewAlive) scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showEditMessageDialog(index: Int, fullText: String) {
        if (!isAdded) return
        val ctx = requireContext()
        val marker = Regex("\\n\\n【附件 \\d+：")
        val editable = marker.find(fullText)?.let { fullText.substring(0, it.range.first).trimEnd() }
            ?: fullText
        val field = EditText(ctx).apply {
            setText(editable)
            textSize = 14f
            minLines = 2
            maxLines = 6
            setSelection(text?.length ?: 0)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        val remaining = (vm.messages.value.size - index - 1).coerceAtLeast(0)
        AlertDialog.Builder(ctx)
            .setTitle("编辑并重新发送")
            .setMessage(
                if (remaining > 0) "保存后将从这条消息重新发送，其后的 $remaining 条消息会被删除。"
                else "保存后将重新发送这条消息。",
            )
            .setView(field)
            .setPositiveButton("重新发送") { _, _ ->
                val text = field.text.toString().trim()
                if (text.isEmpty()) {
                    setStatus("消息内容不能为空", StatusTone.WARN)
                    return@setPositiveButton
                }
                val error = vm.editAndResend(index, text)
                if (error != null) {
                    setStatus(error, StatusTone.ERROR)
                } else {
                    pendingTool = null
                    updateQuickToolUi()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun regenerateLastMessage() {
        if (!isAdded) return
        val error = vm.regenerateLast()
        if (error != null) {
            setStatus(error, StatusTone.WARN)
            return
        }
        pendingTool = null
        updateQuickToolUi()
        status.text = "正在重新生成…"
        status.setTextColor(COLOR_PRIMARY)
    }

    private fun userDisplayText(text: String): String {
        val marker = Regex("\\n\\n【附件 \\d+：")
        val first = marker.find(text) ?: return text
        val count = marker.findAll(text).count()
        val prefix = text.substring(0, first.range.first).trimEnd()
        return (if (prefix.isEmpty()) "" else "$prefix\n") +
            "📎 已附加 $count 个文件（内容已纳入上下文）"
    }

    private fun showAttachMenu() {
        if (!isAdded) return
        val options = arrayOf("选择文件或图片", "拍照")
        AlertDialog.Builder(requireContext())
            .setTitle("添加附件")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> attachmentPicker.launch(arrayOf("*/*"))
                    1 -> takePhoto()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun takePhoto() {
        val ctx = requireContext()
        val dir = File(ctx.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
        cameraFile = file
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                file,
            )
            cameraLauncher.launch(uri)
        } catch (t: Throwable) {
            cameraFile = null
            file.delete()
            setStatus("无法启动相机：${t.message ?: t.javaClass.simpleName}", StatusTone.ERROR)
        }
    }

    private fun importAttachments(uris: List<Uri>) {
        val currentApp = app ?: return
        if (uris.isEmpty()) return
        status.text = "正在读取附件…"
        status.setTextColor(COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            for (uri in uris) {
                try {
                    val attachment = withContext(Dispatchers.IO) { currentApp.attachmentStore.import(uri) }
                    acceptAttachment(attachment)
                } catch (t: Throwable) {
                    if (!isAdded) return@launch
                    status.text = getString(
                        R.string.chat_attachment_add_failed,
                        t.message ?: t.javaClass.simpleName,
                    )
                    status.setTextColor(COLOR_ERROR)
                }
            }
        }
    }

    private fun importCameraFile(file: File) {
        val currentApp = app ?: return
        status.text = "正在处理照片…"
        status.setTextColor(COLOR_MUTED)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val attachment = withContext(Dispatchers.IO) {
                    currentApp.attachmentStore.importFromFile(file, file.name)
                }
                file.delete()
                acceptAttachment(attachment)
            } catch (t: Throwable) {
                file.delete()
                if (!isAdded) return@launch
                status.text = getString(
                    R.string.chat_attachment_add_failed,
                    t.message ?: t.javaClass.simpleName,
                )
                status.setTextColor(COLOR_ERROR)
            }
        }
    }

    private fun acceptAttachment(attachment: ChatAttachment) {
        val currentApp = app ?: return
        if (!isAdded) {
            currentApp.attachmentStore.delete(attachment)
            return
        }
        if (attachment.kind == AttachmentKind.IMAGE) {
            val selected = currentApp.modelStore.selectedId()?.let { currentApp.modelStore.find(it) }
            val mmProj = selected?.mmProjPath?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (selected == null || mmProj == null || !mmProj.isFile) {
                currentApp.attachmentStore.delete(attachment)
                status.text = getString(R.string.chat_mmproj_missing)
                status.setTextColor(COLOR_WARN)
                return
            }
            val limit = ChatBudget.maxChatImages(currentApp.deviceProfile().totalRamBytes)
            if (attachments.count { it.kind == AttachmentKind.IMAGE } >= limit) {
                currentApp.attachmentStore.delete(attachment)
                status.text = if (limit <= 1) {
                    "本机内存档位每条消息最多 1 张图片"
                } else {
                    "每条消息最多 $limit 张图片（按本机内存自动限制）"
                }
                status.setTextColor(COLOR_WARN)
                return
            }
        }
        if (attachments.size >= MAX_CHAT_ATTACHMENTS) {
            currentApp.attachmentStore.delete(attachment)
            status.text = getString(R.string.chat_max_attachments, MAX_CHAT_ATTACHMENTS)
            status.setTextColor(COLOR_WARN)
            return
        }
        attachments.add(attachment)
        renderAttachments()
        status.text = if (attachment.kind == AttachmentKind.IMAGE) {
            val selectedName = currentApp.modelStore.selectedId()
                ?.let { currentApp.modelStore.find(it)?.displayName }
                ?: attachment.name
            getString(R.string.chat_image_added, selectedName)
        } else {
            getString(R.string.chat_attachment_added, attachment.name)
        }
        status.setTextColor(COLOR_PRIMARY)
    }

    private fun renderAttachments() {
        if (!isAdded || !::attachmentsHost.isInitialized) return
        val ctx = requireContext()
        attachmentsHost.removeAllViews()
        if (attachments.isEmpty()) {
            attachmentsHost.visibility = View.GONE
            return
        }
        attachmentsHost.visibility = View.VISIBLE
        for (attachment in attachments) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_BORDER)
                setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(8), ctx.dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = ctx.dp(4) }
            }
            val summary = buildString {
                if (attachment.kind == AttachmentKind.IMAGE) append("[图片] ")
                append(attachment.name)
                append(" · ")
                append(formatAttachmentSize(attachment.sizeBytes))
            }
            val label = ctx.label(summary, 11.5f, COLOR_TEXT).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            val remove = ctx.label("移除", 11.5f, COLOR_ERROR, bold = true).apply {
                setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(4), ctx.dp(2))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    attachments.remove(attachment)
                    context.appContainer.attachmentStore.delete(attachment)
                    renderAttachments()
                }
            }
            row.addView(remove)
            attachmentsHost.addView(row)
        }
    }

    private fun formatAttachmentSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(Locale.US, bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun sendMessage() {
        if (vm.isBusy()) return
        val currentApp = app ?: return
        when (val prepared = vm.prepareSend(input.text.toString(), attachments.toList(), pendingTool)) {
            SendPreparation.Ignored -> return
            is SendPreparation.Rejected -> {
                status.text = prepared.status
                applyStatusTone(prepared.tone)
                return
            }
            is SendPreparation.Ready -> {
                val interrupted = interruptVoice()
                if (interrupted != null) currentApp.ioScope.launch { cleanupVoiceRun(interrupted) }
                input.text.clear()
                draftInput = ""
                if (attachments.isNotEmpty()) {
                    val imageIds = prepared.imageAttachments.map { it.id }.toSet()
                    attachments.forEach { attachment ->
                        if (attachment.id !in imageIds) {
                            currentApp.attachmentStore.delete(attachment)
                        }
                    }
                    attachments.clear()
                    renderAttachments()
                }
                pendingTool = null
                updateQuickToolUi()
                resetTurnUi()
                vm.startTurn(prepared)
                turnUserView = addMessageView(
                    ChatMessage.USER,
                    prepared.messageText,
                    vm.messages.value.lastIndex,
                ).container
            }
        }
    }

    private fun stopGeneration() {
        vm.stopGeneration()
    }

    private fun clearConversation() {
        val currentApp = app
        draftInput = ""
        pendingTool = null
        updateQuickToolUi()
        val interruptedVoice = interruptVoice()
        if (interruptedVoice != null && currentApp != null) {
            currentApp.ioScope.launch { cleanupVoiceRun(interruptedVoice) }
        }
        vm.clearConversation()
        resetTurnUi()
        transcript.removeAllViews()
        emptyState = null
        input.text.clear()
        if (attachments.isNotEmpty()) {
            currentApp?.let { current ->
                attachments.forEach { current.attachmentStore.delete(it) }
            }
            attachments.clear()
            renderAttachments()
        }
        status.text = "会话已清空"
        showEmptyState()
    }

    private fun stopTextOrVoice() {
        if (vm.isBusy()) {
            stopGeneration()
            return
        }
        val run = interruptVoice()
        if (run == null) {
            status.text = "当前没有正在运行的语音任务"
            return
        }
        status.text = "已停止语音回复。"
        app?.ioScope?.launch { cleanupVoiceRun(run) }
    }

    private fun speakReply(rawText: String, speakButton: TextView?) {
        if (vm.isBusy()) {
            status.text = "文本回复仍在生成，请稍候再朗读。"
            return
        }
        startReplyVoice(rawText, speakButton, automatic = false)
    }

    private fun startReplyVoice(rawText: String, speakButton: TextView?, automatic: Boolean) {
        if (!viewAlive) return
        val currentApp = app ?: return
        val issue = voiceConfigurationIssue(currentApp)
        if (issue != null) {
            refreshVoiceState(currentApp)
            status.text = if (automatic) {
                "${status.text} · 语音未启用"
            } else {
                "无法朗读：$issue"
            }
            return
        }
        val model = readyVoiceModel(currentApp) ?: return
        val speechText = SpeechText.prepare(rawText)
        if (speechText.isBlank()) {
            status.text = "这条回复没有适合朗读的文字。"
            return
        }

        val previous = interruptVoice()
        val ctx = requireContext()
        val run = VoiceRun(
            generation = ++voiceGeneration,
            epoch = vm.conversationEpoch,
            rawText = rawText,
            speakButton = speakButton,
            runtime = ZipVoiceTtsRuntime(),
            player = TtsAudioPlayer(ctx),
        )
        activeVoiceRun = run
        speakButton?.let { button ->
            button.isEnabled = false
            button.text = "正在朗读…"
        }
        status.text = if (automatic) "回复已生成，正在准备语音…" else "正在准备朗读…"
        refreshVoiceState(currentApp)

        val launched = viewLifecycleOwner.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var progressReportedAt = 0L
            try {
                previous?.let { cleanupVoiceRun(it) }
                currentCoroutineContext().ensureActive()
                if (vm.conversationEpoch != run.epoch) throw CancellationException("会话已清空")

                status.text = getString(R.string.chat_voice_releasing_text)
                vm.releaseTextSession()
                currentCoroutineContext().ensureActive()

                status.text = getString(R.string.chat_voice_loading_zipvoice)
                val load = run.runtime.load(model, CHAT_TTS_THREADS)
                currentCoroutineContext().ensureActive()
                status.text = "语音回复：正在本地合成…"
                val loadingLabel = "语音回复：正在本地合成…"
                val audio = run.runtime.synthesize(
                    ZipVoiceSynthesisRequest(
                        text = speechText,
                        referenceAudioPath = model.referenceAudioPath,
                        referenceText = model.referenceText,
                        speed = 1.0f,
                        numSteps = 4,
                    ),
                ) { generatedSamples ->
                    val now = System.currentTimeMillis()
                    if (now - progressReportedAt >= 300L) {
                        progressReportedAt = now
                        val generatedSeconds =
                            generatedSamples.toFloat() / load.sampleRate.coerceAtLeast(1)
                        activity?.runOnUiThread {
                            if (
                                viewAlive &&
                                activeVoiceRun?.generation == run.generation &&
                                vm.conversationEpoch == run.epoch
                            ) {
                                status.text = getString(
                                    R.string.chat_voice_synth_progress,
                                    loadingLabel,
                                    generatedSeconds,
                                )
                            }
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (audio.stopped || audio.samples.isEmpty()) {
                    if (activeVoiceRun === run) status.text = "语音合成已停止。"
                    return@launch
                }
                val metrics = "加载 ${audio.loadMs} ms · 合成 ${audio.synthMs} ms" +
                    " · RTF %.2f • %.1f 秒".format(
                        Locale.US,
                        audio.realTimeFactor,
                        audio.durationMs / 1000.0,
                    )
                val outcome = CompletableDeferred<TtsPlaybackOutcome>()
                run.player.play(audio.samples, audio.sampleRate) { playbackOutcome ->
                    outcome.complete(playbackOutcome)
                }
                if (activeVoiceRun === run) {
                    status.text = getString(R.string.chat_voice_playing_metrics, metrics)
                }
                when (outcome.await()) {
                    TtsPlaybackOutcome.COMPLETED ->
                        if (activeVoiceRun === run) {
                            status.text = getString(R.string.chat_voice_playback_done_metrics, metrics)
                        }
                    TtsPlaybackOutcome.STOPPED ->
                        if (activeVoiceRun === run) status.text = "语音回复播放已停止。"
                    TtsPlaybackOutcome.ERROR ->
                        if (activeVoiceRun === run) status.text = "语音播放异常；屏幕文字仍可阅读。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                if (
                    viewAlive &&
                    activeVoiceRun === run &&
                    vm.conversationEpoch == run.epoch
                ) {
                    status.text = getString(
                        R.string.chat_voice_generation_failed,
                        t.message ?: t.javaClass.simpleName,
                    )
                }
            } finally {
                if (activeVoiceRun === run) {
                    activeVoiceRun = null
                    if (viewAlive && vm.conversationEpoch == run.epoch) restoreSpeakButton(run)
                }
                run.player.release()
                run.runtime.close()
            }
        }
        run.job = launched
        launched.start()
    }

    private fun interruptVoice(): VoiceRun? {
        val run = activeVoiceRun ?: return null
        activeVoiceRun = null
        run.runtime.requestStop()
        run.player.stop()
        run.job?.cancel()
        if (isAdded && view != null) restoreSpeakButton(run)
        return run
    }

    private suspend fun cleanupVoiceRun(run: VoiceRun) {
        var cancellation: CancellationException? = null
        try {
            run.job?.join()
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
        } finally {
            run.player.release()
            run.runtime.close()
        }
        if (cancellation != null) throw cancellation
    }

    private fun restoreSpeakButton(run: VoiceRun) {
        val button = run.speakButton ?: return
        configureSpeakButton(button, run.rawText)
    }

    private fun compactSpeakButton(ctx: android.content.Context): TextView =
        TextView(ctx).apply {
            text = "▶ 朗读"
            textSize = 11.5f
            setTextColor(COLOR_PRIMARY)
            includeFontPadding = false
            setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
            background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 100f)
            isClickable = true
            isFocusable = true
            contentDescription = "朗读这条 AI 回复"
        }

    private fun configureSpeakButton(button: TextView, rawText: String) {
        button.isVisible = true
        button.isEnabled = true
        button.text = "▶ 朗读"
        button.contentDescription = "朗读这条 AI 回复"
        button.setOnClickListener { speakReply(rawText, button) }
    }

    private fun removeMessageView(view: View?) {
        if (view == null) return
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun readyVoiceModel(currentApp: AppContainer): ZipVoiceModelDescriptor? {
        val id = currentApp.ttsModelStore.selectedId() ?: return null
        return currentApp.ttsModelStore.find(id)
    }

    private fun voiceConfigurationIssue(currentApp: AppContainer): String? {
        val model = readyVoiceModel(currentApp)
            ?: return "请打开「声音设置」导入 ZipVoice 模型"
        if (
            model.referenceAudioPath.isBlank() ||
            !File(model.referenceAudioPath).isFile
        ) {
            return "请在「声音设置」导入参考 WAV"
        }
        if (model.referenceText.isBlank()) {
            return "请在「声音设置」填写参考音频原文"
        }
        return null
    }

    private fun voiceAvailabilityLabel(currentApp: AppContainer): String {
        val issue = voiceConfigurationIssue(currentApp)
        return if (issue == null) {
            val quantization = readyVoiceModel(currentApp)?.quantization.orEmpty()
            "ZipVoice $quantization 已就绪 · CPU"
        } else {
            "未配置 · 点击设置"
        }
    }

    private fun refreshVoiceState(currentApp: AppContainer) {
        if (!isAdded || view == null) return
        val issue = voiceConfigurationIssue(currentApp)
        voiceState.text = voiceAvailabilityLabel(currentApp)
        voiceState.setTextColor(if (issue == null) COLOR_PRIMARY else COLOR_WARN)
    }

    @Suppress("DEPRECATION")
    private fun handleMemoryTrim(level: Int) {
        if (app == null) return
        vm.handleMemoryTrim(level)
    }

    override fun onStart() {
        super.onStart()
        vm.onAppStart()
    }

    override fun onStop() {
        super.onStop()
        vm.onAppStop()
    }

    override fun onDestroyView() {
        if (viewAlive) draftInput = input.text.toString()
        viewAlive = false
        runCatching { requireActivity().application.unregisterComponentCallbacks(memoryCallbacks) }
        val interruptedVoice = interruptVoice()
        if (interruptedVoice != null) {
            app?.ioScope?.launch { cleanupVoiceRun(interruptedVoice) }
        }
        vm.setViewActive(false)
        vm.onViewDestroyed()
        app = null
        super.onDestroyView()
    }

    private companion object {
        const val CHAT_TTS_THREADS = 2
        const val MAX_CHAT_ATTACHMENTS = 8
        const val MESSAGE_WINDOW = 60
        const val FOLD_THRESHOLD_CHARS = 1200
        const val FOLD_PREVIEW_CHARS = 800
    }
}
