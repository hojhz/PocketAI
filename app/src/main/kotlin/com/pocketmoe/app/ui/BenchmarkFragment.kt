package com.pocketmoe.app.ui

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.benchmark.BenchmarkDevice
import com.pocketmoe.app.core.benchmark.BenchmarkReport
import com.pocketmoe.app.core.benchmark.BenchmarkRunner
import com.pocketmoe.app.core.device.DeviceGovernor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class BenchmarkFragment : Fragment() {
    private data class RecentRun(val report: BenchmarkReport, val rawJson: String)

    private lateinit var gauge: GaugeView
    private lateinit var heroModel: TextView
    private lateinit var heroBackend: TextView
    private lateinit var heroOutput: TextView
    private lateinit var heroTtft: TextView
    private lateinit var heroPss: TextView
    private lateinit var heroThermal: TextView
    private lateinit var configSummary: TextView
    private lateinit var sparkline: SparklineView
    private lateinit var stabilitySummary: TextView
    private lateinit var stabilityDelta: TextView
    private lateinit var statOutput: TextView
    private lateinit var statInput: TextView
    private lateinit var statSamples: TextView
    private lateinit var runButton: Button
    private lateinit var status: TextView
    private lateinit var recentHost: LinearLayout

    private val recentRuns = mutableListOf<RecentRun>()
    private var lastJson: String? = null
    private var running = false
    private var historyLoaded = false

    private val exporter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        val json = lastJson
        if (uri != null && json != null) {
            try {
                val output = requireContext().contentResolver.openOutputStream(uri)
                    ?: error("无法打开目标文件")
                output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                if (::status.isInitialized) status.text = "报告已导出"
            } catch (t: Throwable) {
                if (::status.isInitialized) {
                    status.text = requireContext().getString(
                        R.string.error_export_failed,
                        t.message ?: t.javaClass.simpleName,
                    )
                }
            }
        }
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
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(24))
        }
        page.addView(
            ctx.appHeader(
                kicker = "PocketMoE",
                title = "基准",
                subtitle = "性能基准 · 本地报告",
                action = compactAction(ctx, "导出", R.drawable.ic_export) { exportReport() },
            ),
        )
        page.addView(buildHero(ctx))
        page.addView(buildStability(ctx))
        page.addView(buildStats(ctx))
        runButton = ctx.primaryButton("开始基准测试").apply {
            setOnClickListener {
                if (!running) {
                    viewLifecycleOwner.lifecycleScope.launch { runOnce() }
                }
            }
        }
        page.addView(runButton)
        status = ctx.label("未运行 · 点击开始基准测试", 10.5f, COLOR_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, ctx.dp(8), 0, ctx.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(10) }
        }
        page.addView(status)
        page.addView(
            ctx.sectionHeader("最近记录", "LOCAL ONLY").apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = ctx.dp(4)
                    bottomMargin = ctx.dp(8)
                }
            },
        )
        recentHost = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        page.addView(recentHost)
        page.addView(
            ctx.label(
                "仅保留本机最近 5 条记录；完整条件和环境信息可导出为 JSON。",
                9.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, ctx.dp(3), 0, 0) },
        )
        scroll.addView(page)
        return scroll
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (!historyLoaded) {
            loadHistory()
            historyLoaded = true
        }
        refreshUi()
        status.text = if (recentRuns.isEmpty()) {
            "未运行 · 点击开始基准测试"
        } else {
            "已载入本机最近一次基准报告"
        }
    }

    private fun buildHero(ctx: Context): LinearLayout {
        val card = ctx.card()
        card.addView(
            ctx.rowBetween(
                ctx.label("最近一次测试", 12.5f, COLOR_TEXT, bold = true),
                ctx.monoLabel("TOKEN SPEED", 9.5f, COLOR_MUTED),
            ),
        )
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(12) }
        }
        gauge = GaugeView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ctx.dp(96), ctx.dp(96))
            progress = 0f
            valueText = "--"
            caption = "tok/s"
            ringColor = COLOR_BORDER
        }
        body.addView(gauge)

        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { leftMargin = ctx.dp(14) }
        }
        heroModel = ctx.label("尚未选择模型", 14f, COLOR_TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        heroBackend = ctx.pill("AUTO", PillTone.NEUTRAL)
        info.addView(ctx.rowBetween(heroModel, heroBackend))
        heroOutput = metricRow(ctx, info, "输出")
        heroTtft = metricRow(ctx, info, "TTFT")
        heroPss = metricRow(ctx, info, "峰值 PSS")
        heroThermal = metricRow(ctx, info, "热状态")
        body.addView(info)
        card.addView(body)
        card.addDivider(ctx)
        configSummary = ctx.label("", 10f, COLOR_MUTED).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(configSummary)
        return card
    }

    private fun buildStability(ctx: Context): LinearLayout {
        val card = ctx.card()
        card.addView(
            ctx.rowBetween(
                ctx.label("最近 5 轮稳定性", 12.5f, COLOR_TEXT, bold = true),
                ctx.monoLabel("tok/s", 9.5f, COLOR_MUTED),
            ),
        )
        sparkline = SparklineView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                ctx.dp(78),
            ).apply { topMargin = ctx.dp(8) }
        }
        card.addView(sparkline)
        stabilitySummary = ctx.label("尚无有效 tok/s 样本", 11f, COLOR_TEXT, bold = true).apply {
            setPadding(0, ctx.dp(5), 0, 0)
        }
        card.addView(stabilitySummary)
        stabilityDelta = ctx.label("先运行一次基准测试", 9.5f, COLOR_MUTED).apply {
            setPadding(0, ctx.dp(4), 0, 0)
        }
        card.addView(stabilityDelta)
        return card
    }

    private fun buildStats(ctx: Context): LinearLayout {
        val card = ctx.card()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statOutput = ctx.label("--", 13f, COLOR_TEXT, bold = true)
        statInput = ctx.label("--", 13f, COLOR_TEXT, bold = true)
        statSamples = ctx.label("0 / 5", 13f, COLOR_TEXT, bold = true)
        row.addView(statCell(ctx, "本轮输出", statOutput))
        row.addView(statDivider(ctx))
        row.addView(statCell(ctx, "输入令牌", statInput))
        row.addView(statDivider(ctx))
        row.addView(statCell(ctx, "稳定性样本", statSamples))
        card.addView(row)
        return card
    }

    private fun statCell(ctx: Context, label: String, value: TextView): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            addView(ctx.label(label, 9f, COLOR_MUTED, bold = true))
            addView(value.apply { setPadding(0, ctx.dp(5), 0, 0) })
        }

    private fun statDivider(ctx: Context): View =
        View(ctx).apply {
            setBackgroundColor(COLOR_LINE)
            layoutParams = LinearLayout.LayoutParams(ctx.dp(1), ctx.dp(28)).apply {
                leftMargin = ctx.dp(8)
                rightMargin = ctx.dp(8)
            }
        }

    private fun metricRow(
        ctx: Context,
        parent: LinearLayout,
        label: String,
    ): TextView {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(6) }
        }
        row.addView(
            ctx.label(label, 9.5f, COLOR_MUTED, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.72f),
        )
        val value = ctx.label("--", 10.5f, COLOR_TEXT, bold = true).apply {
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(
            value,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.75f),
        )
        parent.addView(row)
        return value
    }

    private fun refreshUi() {
        val ctx = context ?: return
        val app = ctx.appContainer
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val currentContext = (
            app.settings.contextSizeOverride.takeIf { it > 0 } ?: preset.contextTokens
            ).coerceAtMost(DeviceGovernor.MAX_CONTEXT_TOKENS)
        val currentThreads = app.settings.threadsOverride
            .takeIf { it > 0 }
            ?.coerceIn(1, 4)
            ?: preset.threads
        val latest = recentRuns.firstOrNull()
        val report = latest?.report
        val tabs = app.modelStore.selectedId()?.let { app.modelStore.find(it) }

        val validSamples = recentRuns.take(5).mapNotNull { it.report.decodeTokensPerSecond }
        sparkline.setValues(validSamples.reversed().map { it.toFloat() })
        val latestSpeed = report?.decodeTokensPerSecond
        gauge.valueText = latestSpeed?.let { String.format(Locale.US, "%.1f", it) } ?: "--"
        gauge.progress = if (latestSpeed != null) 1f else 0f
        gauge.ringColor = if (latestSpeed != null) COLOR_PRIMARY else COLOR_BORDER

        heroModel.text = if (report != null) {
            "${report.model} · ${report.quantization}"
        } else if (tabs != null) {
            "${tabs.displayName} · ${tabs.quantization}"
        } else {
            "尚未选择模型"
        }
        heroBackend.text = if (report != null) {
            backendDisplay(report.backend)
        } else {
            when (app.settings.backendPreference.lowercase(Locale.US)) {
                "hexagon" -> "Hexagon HTP0"
                "opencl" -> "Adreno GPU"
                "cpu" -> "CPU"
                else -> "AUTO"
            }
        }
        heroBackend.background = ctx.roundedDrawable(
            if (report != null) COLOR_PRIMARY_SOFT else Color.TRANSPARENT,
            100f,
        )
        heroBackend.setTextColor(if (report != null) COLOR_PRIMARY else COLOR_MUTED)
        heroOutput.text = report?.let { "${it.outputTokens} tokens" } ?: "--"
        heroTtft.text = report?.let { String.format(Locale.US, "%.1f ms", it.ttftMs) } ?: "--"
        heroPss.text = report?.let {
            if (it.peakPssMb >= 0.0) String.format(Locale.US, "%.1f MB", it.peakPssMb)
            else "不可用"
        } ?: "--"
        heroThermal.text = if (report != null) {
            thermalDisplay(report)
        } else {
            DeviceGovernor.thermalAdvice(profile.thermalStatus).substringBefore("：")
        }
        configSummary.text = if (report != null) {
            String.format(
                Locale.US,
                "测试条件 · %s · %d ctx · %s",
                backendDisplay(report.backend),
                report.contextSize,
                report.thermalStatus,
            )
        } else {
            "当前配置 · ${preset.label} · $currentContext ctx · $currentThreads 线程"
        }

        val samples = validSamples.reversed()
        val sampleCount = samples.size
        if (sampleCount == 0) {
            stabilitySummary.text = ctx.getString(R.string.benchmark_stability_no_samples)
            stabilityDelta.text = if (report != null) {
                "最近一次输出不足 2 token，无法计算解码速度"
            } else {
                "先运行一次基准测试"
            }
        } else {
            val average = samples.average()
            stabilitySummary.text = String.format(
                Locale.US,
                "最近 %d 轮平均 %.1f tok/s",
                sampleCount,
                average,
            )
            stabilityDelta.text = if (sampleCount < 2) {
                "已完成 1 轮，再运行 ${5 - sampleCount} 轮可查看波动"
            } else {
                val spread = samples.max() - samples.min()
                val percent = if (average > 0.0) spread / average * 100.0 else 0.0
                String.format(
                    Locale.US,
                    "高低差 %.1f tok/s · %.1f%% · 仅统计已完成的真实测试",
                    spread,
                    percent,
                )
            }
        }
        statOutput.text = report?.outputTokens?.toString() ?: "--"
        statInput.text = report?.inputTokens?.toString() ?: "--"
        statSamples.text = ctx.getString(R.string.benchmark_samples_count, sampleCount)

        runButton.isEnabled = !running
        runButton.alpha = if (running) 0.62f else 1f
        runButton.text = if (running) "基准运行中…" else "开始基准测试"
        renderRecent(ctx)
    }

    private fun renderRecent(ctx: Context) {
        recentHost.removeAllViews()
        if (recentRuns.isEmpty()) {
            recentHost.addView(
                ctx.softCard().apply {
                    addView(ctx.label("还没有基准记录", 12f, COLOR_TEXT, bold = true))
                    addView(
                        ctx.label(
                            "完成一次测试后，耗时、速度、内存和热状态会显示在这里。",
                            10.5f,
                            COLOR_MUTED,
                        ).apply { setPadding(0, ctx.dp(4), 0, 0) },
                    )
                },
            )
            return
        }
        for (run in recentRuns.take(5)) {
            val report = run.report
            val card = ctx.card().apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = ctx.dp(8)
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val copy = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
            copy.addView(
                ctx.label(
                    "${formatTimestamp(report.timestamp)} · ${backendDisplay(report.backend)}",
                    10f,
                    COLOR_MUTED,
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            copy.addView(
                ctx.label(
                    "${report.model} · ${report.quantization}",
                    11.5f,
                    COLOR_TEXT,
                    bold = true,
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(4), 0, 0)
                },
            )
            row.addView(copy)
            val speed = report.decodeTokensPerSecond
            row.addView(
                ctx.label(
                    speed?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "-- tok/s",
                    11.5f,
                    if (speed != null) COLOR_PRIMARY else COLOR_MUTED,
                    bold = true,
                ),
            )
            card.addView(row)
            recentHost.addView(card)
        }
    }

    private suspend fun runOnce() {
        if (running) return
        val ctx = requireContext()
        val app = ctx.appContainer
        val model = app.modelStore.selectedId()?.let { app.modelStore.find(it) }
        if (model == null) {
            status.text = ctx.getString(R.string.benchmark_select_model_first)
            return
        }
        running = true
        refreshUi()
        status.text = "正在加载模型并采样，请保持应用在前台…"
        try {
            val result = BenchmarkRunner(ctx).run(app.runtime, model, app.preset())
            running = false
            val report = result.report
            val rawJson = report.toJson()
            recentRuns.add(0, RecentRun(report, rawJson))
            while (recentRuns.size > MAX_RECENT) recentRuns.removeAt(recentRuns.lastIndex)
            lastJson = rawJson
            saveHistory()
            refreshUi()
            status.text = String.format(
                Locale.US,
                "完成：%.2f tok/s · TTFT %.1f ms · 峰值 PSS %.1f MB",
                report.decodeTokensPerSecond ?: 0.0,
                report.ttftMs,
                report.peakPssMb,
            )
        } catch (cancelled: CancellationException) {
            running = false
            throw cancelled
        } catch (t: Throwable) {
            running = false
            refreshUi()
            status.text = ctx.getString(R.string.benchmark_failed, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun exportReport() {
        if (lastJson == null) {
            status.text = "先运行一次基准"
        } else {
            exporter.launch("pocketmoe-benchmark.json")
        }
    }

    private fun loadHistory() {
        recentRuns.clear()
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_HISTORY, null) ?: return
        runCatching {
            val array = JSONArray(stored)
            for (index in 0 until array.length().coerceAtMost(MAX_RECENT)) {
                val objectValue = array.getJSONObject(index)
                recentRuns.add(RecentRun(decodeReport(objectValue), objectValue.toString()))
            }
            lastJson = recentRuns.firstOrNull()?.rawJson
        }.onFailure {
            recentRuns.clear()
            lastJson = null
            prefs.edit().remove(KEY_HISTORY).apply()
        }
    }

    private fun saveHistory() {
        val array = JSONArray()
        for (run in recentRuns.take(MAX_RECENT)) {
            runCatching { array.put(JSONObject(run.rawJson)) }
        }
        requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, array.toString())
            .apply()
    }

    private fun decodeReport(value: JSONObject): BenchmarkReport {
        val device = value.optJSONObject("device") ?: JSONObject()
        val decodeSpeed = if (value.isNull("decodeTokensPerSecond")) {
            null
        } else {
            value.optDouble("decodeTokensPerSecond").takeIf { it.isFinite() }
        }
        return BenchmarkReport(
            schemaVersion = value.optString("schemaVersion", BenchmarkReport.SCHEMA_VERSION),
            timestamp = value.optString("timestamp", ""),
            device = BenchmarkDevice(
                manufacturer = device.optString("manufacturer", ""),
                model = device.optString("model", ""),
                soc = device.optString("soc", ""),
                ramGb = device.optDouble("ramGb", 0.0),
                androidApi = device.optInt("androidApi", 0),
            ),
            model = value.optString("model", ""),
            quantization = value.optString("quantization", ""),
            contextSize = value.optInt("contextSize", 0),
            backend = value.optString("backend", "unknown"),
            inputTokens = value.optInt("inputTokens", 0),
            outputTokens = value.optInt("outputTokens", 0),
            ttftMs = value.optDouble("ttftMs", 0.0),
            decodeTokensPerSecond = decodeSpeed,
            peakPssMb = value.optDouble("peakPssMb", -1.0),
            storageReadBytes = value.optLong("storageReadBytes", -1L),
            batteryTempC = value.optDouble("batteryTempC", -1.0),
            thermalStatus = value.optString("thermalStatus", "UNKNOWN"),
            throttledMs = value.optLong("throttledMs", -1L),
            modelSha256 = value.optString("modelSha256", ""),
            notes = value.optString("notes", ""),
        )
    }

    private fun backendDisplay(raw: String): String = when (raw.lowercase(Locale.US)) {
        "hexagon" -> "Hexagon HTP0"
        "opencl" -> "Adreno GPU"
        "cpu" -> "CPU"
        "vulkan" -> "Vulkan"
        else -> raw.ifBlank { "未知后端" }
    }

    private fun thermalDisplay(report: BenchmarkReport): String {
        val thermal = when (report.thermalStatus.uppercase(Locale.US)) {
            "NONE" -> "正常"
            "LIGHT" -> "轻度"
            "MODERATE" -> "中度"
            "SEVERE" -> "重度"
            "CRITICAL" -> "危急"
            "EMERGENCY" -> "紧急"
            "SHUTDOWN" -> "关断"
            else -> report.thermalStatus.ifBlank { "未知" }
        }
        return if (report.batteryTempC >= 0.0) {
            String.format(Locale.US, "%s · %.1f°C", thermal, report.batteryTempC)
        } else {
            "$thermal · 温度不可用"
        }
    }

    private fun formatTimestamp(raw: String): String {
        val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val value = runCatching { parser.parse(raw) }.getOrNull()
            ?: return raw.ifBlank { "时间未知" }
        val formatter = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        return formatter.format(value)
    }

    private fun compactAction(
        ctx: Context,
        text: String,
        iconRes: Int,
        onClick: () -> Unit,
    ): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(8))
            background = ctx.roundedDrawable(COLOR_SURFACE, 14f, COLOR_BORDER)
            isClickable = true
            isFocusable = true
            addView(
                ctx.iconView(iconRes, COLOR_PRIMARY, 14),
                LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(14)).apply {
                    rightMargin = ctx.dp(5)
                },
            )
            addView(ctx.label(text, 10.5f, COLOR_PRIMARY, bold = true))
            setOnClickListener { onClick() }
        }

    private companion object {
        const val MAX_RECENT = 5
        const val PREFS_NAME = "pocketmoe_benchmark_history"
        const val KEY_HISTORY = "recent_reports"
    }
}
