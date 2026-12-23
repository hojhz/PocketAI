package com.pocketmoe.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.MainActivity
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.data.ChatMessage
import com.pocketmoe.app.core.tts.PcmWav
import com.pocketmoe.app.core.tts.TtsAudioPlayer
import com.pocketmoe.app.core.tts.TtsImportProgress
import com.pocketmoe.app.core.tts.TtsPlaybackOutcome
import com.pocketmoe.app.core.tts.ZipVoiceAudioResult
import com.pocketmoe.app.core.tts.ZipVoiceModelDescriptor
import com.pocketmoe.app.core.tts.ZipVoiceSynthesisRequest
import com.pocketmoe.app.core.tts.ZipVoiceTtsRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TtsFragment : Fragment() {
    private var models: List<ZipVoiceModelDescriptor> = emptyList()
    private var boundModelId: String? = null
    private var lastAudio: ZipVoiceAudioResult? = null
    private var synthJob: Job? = null
    private var importing = false
    private var loading = false
    private var synthesizing = false
    private var playbackActive = false

    private val runtime = ZipVoiceTtsRuntime()
    private var player: TtsAudioPlayer? = null

    private lateinit var modelSpinner: Spinner
    private lateinit var modelSummary: TextView
    private lateinit var referenceSummary: TextView
    private lateinit var referenceText: EditText
    private lateinit var synthesisText: EditText
    private lateinit var speedLabel: TextView
    private lateinit var stepsLabel: TextView
    private lateinit var threadsField: Spinner
    private lateinit var status: TextView
    private lateinit var metrics: TextView

    private lateinit var importModelButton: Button
    private lateinit var preloadButton: Button
    private lateinit var deleteModelButton: Button
    private lateinit var saveReferenceButton: Button
    private lateinit var importReferenceButton: Button
    private lateinit var fillReplyButton: Button
    private lateinit var generateButton: Button
    private lateinit var stopButton: Button
    private lateinit var exportButton: Button
    private lateinit var speedBar: SeekBar
    private lateinit var stepsBar: SeekBar

    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) importModel(uri)
    }

    private val referencePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importReference(uri)
    }

    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        if (uri != null) exportAudio(uri)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        player = TtsAudioPlayer(ctx)
        val scroll = ScrollView(ctx).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            clipToPadding = false
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(22))
        }
        scroll.addView(root)

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(11) }
        }
        val back = ctx.iconButton(
            R.drawable.ic_arrow_back,
            description = "返回对话",
            sizeDp = 40,
        ).apply {
            setOnClickListener { navigateBackToChat() }
        }
        header.addView(back)
        val heading = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(10), 0, ctx.dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heading.addView(ctx.eyebrow("PocketMoE · 声音"))
        heading.addView(ctx.label("声音设置", 23f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(3), 0, 0)
        })
        heading.addView(ctx.label("ZipVoice 离线语音 · 对话内自动回复", 10.5f, COLOR_MUTED))
        header.addView(heading)
        header.addView(ctx.pill("CPU", PillTone.BLUE))
        root.addView(header)

        status = ctx.label("请先导入 ZipVoice 模型文件夹，或在「模型 → 在线模型」下载声音模型。", 11.5f, COLOR_MUTED).apply {
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            background = ctx.roundedDrawable(COLOR_SURFACE, 14f, COLOR_BORDER)
            maxLines = 3
            setLineSpacing(0f, 1.08f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(10) }
        }
        root.addView(status)

        val memoryNote = ctx.softCard().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            background = ctx.roundedDrawable(COLOR_PRIMARY_SOFT, 18f, COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(11) }
        }
        memoryNote.addView(ctx.iconTile(R.drawable.ic_shield, sizeDp = 34))
        val noteCopy = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        noteCopy.addView(ctx.label("12 GB 单引擎策略", 12.5f, COLOR_TEXT, bold = true))
        noteCopy.addView(ctx.label(
            "ZipVoice 使用 CPU / ONNX Runtime；进入此页会释放 Qwen 会话。回复生成后也可由对话页串行调用。",
            10.5f,
            COLOR_MUTED,
        ).apply { setLineSpacing(0f, 1.08f) })
        memoryNote.addView(noteCopy)
        root.addView(memoryNote)

        root.addView(buildModelCard(ctx))
        root.addView(buildReferenceCard(ctx))
        root.addView(buildSynthesisCard(ctx))
        return scroll
    }

    private fun navigateBackToChat() {
        parentFragmentManager.setFragmentResult(
            MainActivity.NAVIGATION_RESULT,
            Bundle().apply { putString("target", "chat") },
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refreshModels()
    }

    override fun onStop() {
        stopWorkAndRelease()
        super.onStop()
    }

    override fun onDestroyView() {
        stopWorkAndRelease()
        player?.release()
        player = null
        super.onDestroyView()
    }

    private fun buildModelCard(ctx: Context): View {
        val card = ctx.card()
        val heading = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heading.addView(ctx.eyebrow("01 · Model"))
        heading.addView(ctx.label("ZipVoice 模型", 15f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(3), 0, 0)
        })
        heading.addView(ctx.label(
            "包含 encoder、decoder、vocos、tokens、lexicon 与参考音频的完整目录。",
            11f,
            COLOR_MUTED,
        ))
        card.addView(ctx.rowBetween(heading, ctx.pill("FP32 / INT8")))
        modelSpinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, emptyList<String>())
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 12f, COLOR_BORDER)
            setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ctx.dp(48),
            ).apply { topMargin = ctx.dp(11) }
        }
        card.addView(modelSpinner)
        modelSummary = ctx.label("尚未导入模型", 11.5f, COLOR_MUTED).apply {
            setPadding(0, ctx.dp(7), 0, ctx.dp(5))
            setLineSpacing(0f, 1.1f)
        }
        card.addView(modelSummary)

        importModelButton = ctx.primaryButton("导入模型文件夹").apply {
            setOnClickListener { modelPicker.launch(null) }
        }
        preloadButton = ctx.secondaryButton("预加载").apply {
            setOnClickListener { preloadModel() }
        }
        deleteModelButton = ctx.secondaryButton("删除模型").apply {
            setTextColor(COLOR_ERROR)
            setOnClickListener { confirmDeleteModel() }
        }
        card.addView(buttonRow(ctx, importModelButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(7) }
        })
        card.addView(buttonRow(ctx, preloadButton, deleteModelButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(5) }
        })
        return card
    }

    private fun buildReferenceCard(ctx: Context): View {
        val card = ctx.card()
        card.addView(ctx.eyebrow("02 · Voice Reference"))
        card.addView(ctx.label("音色参考", 15f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(3), 0, 0)
        })
        referenceSummary = ctx.label(
            "导入模型后会自动读取 test_wavs 中的参考音频和 prompt.txt。",
            11.5f,
            COLOR_MUTED,
        ).apply {
            setPadding(0, ctx.dp(5), 0, ctx.dp(6))
            setLineSpacing(0f, 1.1f)
        }
        card.addView(referenceSummary)
        referenceText = EditText(ctx).apply {
            hint = "参考音频对应的原文"
            setHintTextColor(COLOR_SUBTLE)
            setTextColor(COLOR_TEXT)
            textSize = 13f
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 12f, COLOR_BORDER)
            setPadding(ctx.dp(11), ctx.dp(9), ctx.dp(11), ctx.dp(9))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        card.addView(referenceText)
        card.addView(ctx.label(
            "参考音频必须为单声道 16-bit PCM WAV，且原文要与音频逐字一致；更换音频后需要填写对应原文。",
            10.5f,
            COLOR_MUTED,
        ).apply {
            setPadding(0, ctx.dp(7), 0, ctx.dp(4))
            setLineSpacing(0f, 1.1f)
        })
        saveReferenceButton = ctx.secondaryButton("保存参考文本").apply {
            setOnClickListener { saveReferenceText() }
        }
        importReferenceButton = ctx.secondaryButton("导入参考 WAV").apply {
            setOnClickListener {
                referencePicker.launch(arrayOf("audio/wav", "audio/x-wav", "*/*"))
            }
        }
        card.addView(buttonRow(ctx, saveReferenceButton, importReferenceButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(5) }
        })
        return card
    }

    private fun buildSynthesisCard(ctx: Context): View {
        val card = ctx.card()
        card.addView(ctx.eyebrow("03 · Synthesis"))
        card.addView(ctx.label("生成语音", 15f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(3), 0, ctx.dp(7))
        })
        synthesisText = EditText(ctx).apply {
            hint = "输入要合成的话，例如：你好，这里是 PocketMoE 本地语音合成。"
            setHintTextColor(COLOR_SUBTLE)
            setTextColor(COLOR_TEXT)
            textSize = 14f
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_BORDER)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
        }
        card.addView(synthesisText)
        fillReplyButton = ctx.secondaryButton("填入最近一条 AI 回复").apply {
            setOnClickListener { fillLatestReply() }
        }
        card.addView(buttonRow(ctx, fillReplyButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = ctx.dp(7)
                bottomMargin = ctx.dp(5)
            }
        })

        speedLabel = ctx.label("语速  1.00×", 12f, COLOR_TEXT)
        card.addView(speedLabel.apply { setPadding(0, ctx.dp(8), 0, 0) })
        speedBar = SeekBar(ctx).apply {
            max = 60
            progress = 30
            progressTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            thumbTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_BORDER)
            setOnSeekBarChangeListener(simpleSeekBarListener {
                speedLabel.text = ctx.getString(R.string.tts_speed_label, speed())
            })
        }
        card.addView(speedBar)
        stepsLabel = ctx.label("采样步数  4", 12f, COLOR_TEXT)
        card.addView(stepsLabel)
        stepsBar = SeekBar(ctx).apply {
            max = 14
            progress = 2
            progressTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            thumbTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_BORDER)
            setOnSeekBarChangeListener(simpleSeekBarListener {
                stepsLabel.text = ctx.getString(R.string.tts_steps_label, steps())
            })
        }
        card.addView(stepsBar)
        card.addView(ctx.label("ONNX 推理线程", 12f, COLOR_TEXT))
        threadsField = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, listOf("1 线程", "2 线程（推荐）", "3 线程", "4 线程"))
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 12f, COLOR_BORDER)
            setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ctx.dp(48),
            )
            setSelection(1)
        }
        card.addView(threadsField)

        generateButton = ctx.primaryButton("生成并播放").apply {
            setOnClickListener { generateAndPlay() }
        }
        stopButton = ctx.secondaryButton("停止").apply {
            setOnClickListener { stopSynthesisOrPlayback() }
        }
        exportButton = ctx.secondaryButton("导出 WAV").apply {
            setOnClickListener { exportLastAudio() }
        }
        card.addView(buttonRow(ctx, generateButton, stopButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(8) }
        })
        card.addView(buttonRow(ctx, exportButton).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(5) }
        })

        metrics = ctx.label("加载耗时、合成耗时与实时率会显示在这里。", 11.5f, COLOR_MUTED).apply {
            setPadding(ctx.dp(11), ctx.dp(9), ctx.dp(11), ctx.dp(9))
            background = ctx.roundedDrawable(COLOR_SURFACE_SOFT, 12f)
            setLineSpacing(0f, 1.1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(8) }
        }
        card.addView(metrics)
        return card
    }

    private fun refreshModels(preferredId: String? = null) {
        if (!isAdded || view == null) return
        val app = requireContext().appContainer
        val oldSelection = preferredId ?: currentModel()?.id ?: app.ttsModelStore.selectedId()
        models = app.ttsModelStore.list()
        val labels = models.map { model ->
            "${model.displayName} · ${model.quantization} · %.0f MB".format(Locale.US, model.sizeBytes / 1e6)
        }
        modelSpinner.onItemSelectedListener = null
        modelSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            labels,
        ).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val selectedIndex = models.indexOfFirst { it.id == oldSelection }.coerceAtLeast(0)
        if (models.isNotEmpty()) modelSpinner.setSelection(selectedIndex)
        modelSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = models.getOrNull(position) ?: return
                if (app.ttsModelStore.selectedId() != selected.id) {
                    app.ttsModelStore.select(selected.id)
                    lastAudio = null
                }
                bindModel(selected)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        val selected = models.getOrNull(selectedIndex)
        bindModel(selected)
        updateControls()
    }

    private fun bindModel(model: ZipVoiceModelDescriptor?) {
        if (!isAdded || view == null) return
        if (model == null) {
            boundModelId = null
            modelSummary.text = "尚未导入模型"
            referenceSummary.text = "请先导入模型文件夹。"
            referenceText.setText("")
            metrics.text = "加载耗时、合成耗时与实时率会显示在这里。"
            return
        }
        modelSummary.text = getString(
            R.string.tts_model_summary,
            model.sizeBytes / 1e6,
            model.quantization,
            if (model.referenceAudioPath.isNotBlank() && File(model.referenceAudioPath).isFile) {
                getString(R.string.tts_reference_ready)
            } else {
                getString(R.string.tts_reference_needed)
            },
        )
        val referenceName = model.referenceAudioPath.takeIf { it.isNotBlank() }
            ?.let { File(it).name }
            ?: "未设置"
        referenceSummary.text = getString(
            R.string.tts_reference_summary,
            referenceName,
            model.referenceText.length,
        )
        if (boundModelId != model.id) {
            boundModelId = model.id
            referenceText.setText(model.referenceText)
        }
        updateControls()
    }

    private fun importModel(uri: Uri) {
        val app = requireContext().appContainer
        if (importing) return
        importing = true
        status.text = "正在读取所选文件夹…"
        updateControls()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var lastPostedAt = 0L
                val descriptor = withContext(Dispatchers.IO) {
                    app.ttsModelStore.importTree(uri, onProgress = { progress ->
                        val now = System.currentTimeMillis()
                        if (now - lastPostedAt >= 250L) {
                            lastPostedAt = now
                            postProgress(progress)
                        }
                    })
                }
                lastAudio = null
                metrics.text = "加载耗时、合成耗时与实时率会显示在这里。"
                refreshModels(descriptor.id)
                status.text = getString(
                    R.string.tts_model_imported,
                    descriptor.displayName,
                    descriptor.sizeBytes / 1e6,
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_import_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            } finally {
                importing = false
                updateControls()
            }
        }
    }

    private fun postProgress(progress: TtsImportProgress) {
        val activity = activity ?: return
        activity.runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread
            status.text = getString(
                R.string.tts_importing_progress,
                progress.copiedBytes / 1e6,
                progress.copiedFiles,
            )
        }
    }

    private fun importReference(uri: Uri) {
        val model = currentModel()
        if (model == null) {
            status.text = "请先导入并选择一个模型。"
            return
        }
        val app = requireContext().appContainer
        status.text = "正在校验并导入参考音频…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.ttsModelStore.importReferenceAudio(uri, model.id)
                }
                refreshModels(model.id)
                referenceText.setText("")
                boundModelId = model.id
                status.text = "参考音频已导入，请填写与音频逐字对应的原文。"
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.tts_reference_import_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun saveReferenceText() {
        val model = currentModel() ?: run {
            status.text = "请先导入模型。"
            return
        }
        val text = referenceText.text.toString().trim()
        if (text.isBlank()) {
            status.text = "参考文本不能为空。"
            return
        }
        val app = requireContext().appContainer
        status.text = "正在保存参考文本…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.ttsModelStore.updateReferenceText(model.id, text)
                }
                refreshModels(model.id)
                status.text = "参考文本已保存。"
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_save_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun preloadModel() {
        val model = currentModel() ?: run {
            status.text = "请先导入模型。"
            return
        }
        if (loading || synthesizing || importing) return
        loading = true
        status.text = getString(R.string.tts_loading_model, model.displayName)
        updateControls()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = runtime.load(model, threads())
                metrics.text = getString(
                    R.string.tts_model_loaded_metrics,
                    result.loadMs,
                    result.threads,
                    result.sampleRate,
                )
                status.text = "模型已加载，等待生成。"
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_load_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            } finally {
                loading = false
                updateControls()
            }
        }
    }

    private fun generateAndPlay() {
        val model = currentModel() ?: run {
            status.text = getString(R.string.tts_import_model_first)
            return
        }
        val text = synthesisText.text.toString().trim()
        if (text.isBlank()) {
            status.text = "请输入要合成的文本。"
            return
        }
        if (text.length > MAX_SYNTHESIS_CHARS) {
            status.text = getString(R.string.tts_text_too_long, MAX_SYNTHESIS_CHARS)
            return
        }
        val reference = referenceText.text.toString().trim()
        if (reference.isBlank()) {
            status.text = "请填写参考音频对应的原文。"
            return
        }
        if (model.referenceAudioPath.isBlank() || !File(model.referenceAudioPath).isFile) {
            status.text = getString(R.string.tts_reference_wav_missing)
            return
        }
        if (loading || synthesizing || importing) return

        player?.stop()
        playbackActive = false
        synthesizing = true
        lastAudio = null
        status.text = "正在加载并合成，首次加载可能需要一段时间…"
        metrics.text = getString(R.string.tts_running_engine)
        updateControls()
        val app = requireContext().appContainer
        val effectiveSpeed = speed()
        val effectiveSteps = steps()
        val effectiveThreads = threads()
        synthJob = viewLifecycleOwner.lifecycleScope.launch {
            var reportAt = 0L
            try {
                withContext(Dispatchers.IO) {
                    app.ttsModelStore.updateReferenceText(model.id, reference)
                }
                val loadResult = runtime.load(model, effectiveThreads)
                status.text = "模型已加载，开始合成…"
                val result = runtime.synthesize(
                    ZipVoiceSynthesisRequest(
                        text = text,
                        referenceAudioPath = model.referenceAudioPath,
                        referenceText = reference,
                        speed = effectiveSpeed,
                        numSteps = effectiveSteps,
                    ),
                ) { generatedSamples ->
                    val now = System.currentTimeMillis()
                    if (now - reportAt >= 250L) {
                        reportAt = now
                        val seconds = generatedSamples.toFloat() / loadResult.sampleRate.coerceAtLeast(1)
                        val activity = activity
                        activity?.runOnUiThread {
                            if (isAdded && synthesizing) {
                                status.text = getString(R.string.tts_synthesizing_progress, seconds)
                            }
                        }
                    }
                }
                if (result.stopped || result.samples.isEmpty()) {
                    lastAudio = null
                    metrics.text = getString(R.string.tts_synthesis_stopped_metrics, result.synthMs)
                    status.text = "已停止合成。"
                    return@launch
                }
                lastAudio = result
                metrics.text = buildString {
                    append("加载 ${result.loadMs} ms · 合成 ${result.synthMs} ms")
                    append(" · 音频 %.2f 秒 · %d Hz".format(
                        Locale.US,
                        result.durationMs / 1000.0,
                        result.sampleRate,
                    ))
                    append(" · RTF %.2f".format(Locale.US, result.realTimeFactor))
                }
                status.text = "合成完成，正在播放…"
                synthesizing = false
                updateControls()
                playLastAudio()
                refreshModels(model.id)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_synthesis_failed,
                    t.message ?: t.javaClass.simpleName,
                )
                metrics.text = "本次合成未完成。"
            } finally {
                synthesizing = false
                synthJob = null
                updateControls()
            }
        }
    }

    private fun playLastAudio() {
        val audio = lastAudio ?: return
        val audioPlayer = player ?: return
        if (!isAdded || view == null) return
        playbackActive = true
        updateControls()
        try {
            audioPlayer.play(audio.samples, audio.sampleRate) { outcome ->
                handlePlaybackOutcome(outcome)
            }
            status.text = getString(R.string.tts_playing_duration, audio.durationMs / 1000.0)
        } catch (t: Throwable) {
            playbackActive = false
            status.text = getString(
                R.string.tts_playback_failed,
                t.message ?: t.javaClass.simpleName,
            )
            updateControls()
        }
    }

    private fun handlePlaybackOutcome(outcome: TtsPlaybackOutcome) {
        if (!isAdded || view == null) return
        playbackActive = false
        status.text = when (outcome) {
            TtsPlaybackOutcome.COMPLETED -> "播放完成，可继续生成或导出 WAV。"
            TtsPlaybackOutcome.STOPPED -> "已停止播放。"
            TtsPlaybackOutcome.ERROR -> "播放器异常，WAV 仍可导出。"
        }
        updateControls()
    }

    private fun stopSynthesisOrPlayback() {
        if (synthesizing) {
            runtime.requestStop()
            status.text = "正在停止合成…"
        }
        if (playbackActive || player?.isPlaying == true) {
            player?.stop()
            playbackActive = false
            status.text = "已停止播放。"
            updateControls()
        }
    }

    private fun fillLatestReply() {
        val reply = requireContext().appContainer.conversationStore.load().messages
            .lastOrNull { it.role == ChatMessage.ASSISTANT && it.text.isNotBlank() }
        if (reply == null) {
            status.text = getString(R.string.tts_no_reply)
            return
        }
        synthesisText.setText(reply.text)
        synthesisText.setSelection(synthesisText.length())
        status.text = getString(R.string.tts_reply_filled)
    }

    private fun exportLastAudio() {
        val audio = lastAudio ?: run {
            status.text = "请先生成一段音频。"
            return
        }
        if (audio.samples.isEmpty()) return
        val filename = "pocketmoe-tts-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.wav"
        exportPicker.launch(filename)
    }

    private fun exportAudio(uri: Uri) {
        val audio = lastAudio ?: run {
            status.text = "没有可导出的音频。"
            return
        }
        status.text = getString(R.string.tts_exporting_wav)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = requireContext().contentResolver.openOutputStream(uri, "w")
                        ?: error("无法打开目标文件")
                    output.use { PcmWav.write(it, audio.samples, audio.sampleRate) }
                }
                status.text = getString(R.string.tts_wav_exported)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_export_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun confirmDeleteModel() {
        val model = currentModel() ?: return
        if (synthesizing || loading || importing) return
        AlertDialog.Builder(requireContext())
            .setTitle("删除 ${model.displayName}？")
            .setMessage("会删除 PocketMoE 私有目录中的模型副本，不会改动系统文件选择器中的原始文件夹。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                deleteCurrentModel(model)
            }
            .show()
    }

    private fun deleteCurrentModel(model: ZipVoiceModelDescriptor) {
        val app = requireContext().appContainer
        status.text = "正在删除模型…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                player?.stop()
                runtime.close()
                withContext(Dispatchers.IO) {
                    app.ttsModelStore.delete(model.id)
                }
                lastAudio = null
                metrics.text = "加载耗时、合成耗时与实时率会显示在这里。"
                refreshModels()
                status.text = getString(R.string.tts_model_deleted, model.displayName)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = getString(
                    R.string.error_delete_failed,
                    t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun stopWorkAndRelease() {
        val wasPlaying = playbackActive || player?.isPlaying == true
        val wasSynthesizing = synthesizing
        runtime.requestStop()
        synthJob?.cancel()
        synthJob = null
        player?.stop()
        playbackActive = false
        synthesizing = false
        loading = false
        importing = false
        if (wasPlaying || wasSynthesizing) {
            status.text = if (wasSynthesizing && !wasPlaying) {
                "合成已停止并释放模型。"
            } else {
                "已停止播放并释放模型。"
            }
        }
        updateControlsIfAlive()
        val app = context?.applicationContext?.appContainer
        app?.ioScope?.launch { runtime.close() }
    }

    private fun updateControls() {
        if (!isAdded || view == null) return
        val model = currentModel()
        val anyBlocking = importing || loading || synthesizing
        modelSpinner.isEnabled = !anyBlocking
        importModelButton.isEnabled = !anyBlocking
        preloadButton.isEnabled = model != null && !anyBlocking
        deleteModelButton.isEnabled = model != null && !anyBlocking
        saveReferenceButton.isEnabled = model != null && !anyBlocking
        importReferenceButton.isEnabled = model != null && !anyBlocking
        fillReplyButton.isEnabled = !anyBlocking
        speedBar.isEnabled = !anyBlocking
        stepsBar.isEnabled = !anyBlocking
        threadsField.isEnabled = !anyBlocking
        referenceText.isEnabled = model != null && !anyBlocking
        synthesisText.isEnabled = !anyBlocking
        generateButton.isEnabled =
            model != null &&
                model.referenceAudioPath.isNotBlank() &&
                File(model.referenceAudioPath).isFile &&
                !anyBlocking
        stopButton.isEnabled = synthesizing || playbackActive
        exportButton.isEnabled = lastAudio?.samples?.isNotEmpty() == true && !anyBlocking
    }

    private fun updateControlsIfAlive() {
        if (isAdded && view != null) updateControls()
    }

    private fun currentModel(): ZipVoiceModelDescriptor? =
        models.getOrNull(modelSpinner.selectedItemPosition)

    private fun speed(): Float = 0.7f + speedBar.progress / 100f

    private fun steps(): Int = 2 + stepsBar.progress

    private fun threads(): Int = threadsField.selectedItemPosition + 1

    private fun buttonRow(ctx: Context, vararg buttons: Button): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            for (button in buttons) {
                val height = (button.layoutParams as? LinearLayout.LayoutParams)?.height
                    ?: ctx.dp(44)
                addView(button, LinearLayout.LayoutParams(0, height, 1f).apply {
                    setMargins(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
                })
            }
        }

    private fun simpleSeekBarListener(onChanged: () -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                onChanged()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }

    private companion object {
        const val MAX_SYNTHESIS_CHARS = 1200
    }
}
