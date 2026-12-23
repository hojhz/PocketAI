package com.pocketmoe.app.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.device.DeviceGovernor
import com.pocketmoe.app.core.device.MemoryBudget
import com.pocketmoe.app.core.device.MemoryPressureLevel
import com.pocketmoe.app.core.device.RuntimePreset
import com.pocketmoe.app.core.model.DeviceProfile
import com.pocketmoe.app.core.runtime.BackendPreference
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimeCapability
import java.util.Locale

class DeviceFragment : Fragment() {
    private lateinit var content: LinearLayout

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
        content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(24))
        }
        scroll.addView(content)
        return scroll
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refresh()
    }

    private fun refresh() {
        val ctx = requireContext()
        val app = ctx.appContainer
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val budget = DeviceGovernor.budgetFor(profile)
        val capabilities = app.runtime.capabilities()
        val preference = BackendPreference.entries.firstOrNull {
            it.name.equals(app.settings.backendPreference, ignoreCase = true)
        } ?: BackendPreference.AUTO
        val orderedCapabilities = preference.candidates().mapNotNull { backend ->
            capabilities.firstOrNull { it.backend == backend }
        }
        val selectedCapability = if (preference == BackendPreference.AUTO) {
            orderedCapabilities.firstOrNull { it.available }
        } else {
            orderedCapabilities.firstOrNull()
        }

        content.removeAllViews()
        content.addView(
            ctx.appHeader(
                kicker = "PocketMoE",
                title = "设备",
                subtitle = "运行设备 · 实时状态",
                action = compactAction(ctx, "重新检测", R.drawable.ic_refresh) { refresh() },
            ),
        )
        content.addView(buildHero(ctx, profile, selectedCapability))
        content.addView(buildFallback(ctx, capabilities, selectedCapability, preference))
        content.addView(buildOverview(ctx, profile))
        content.addView(buildPreset(ctx, profile, preset, budget))
        content.addView(buildDetails(ctx, profile, capabilities))
    }

    private fun buildHero(
        ctx: Context,
        profile: DeviceProfile,
        capability: RuntimeCapability?,
    ): LinearLayout {
        val card = ctx.card()
        val available = capability?.available == true
        card.addView(
            ctx.rowBetween(
                ctx.label("推理加速", 12.5f, COLOR_TEXT, bold = true),
                ctx.pill(
                    text = if (available) "已就绪" else "待检测",
                    tone = if (available) PillTone.GREEN else PillTone.AMBER,
                ),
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
        val backendLabel = when (capability?.backend) {
            RuntimeBackend.HEXAGON -> "HTP0"
            RuntimeBackend.OPENCL -> "GPU"
            RuntimeBackend.VULKAN -> "VK"
            RuntimeBackend.CPU -> "CPU"
            null -> "--"
        }
        val gauge = GaugeView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ctx.dp(94), ctx.dp(94))
            progress = if (capability != null) 1f else 0f
            valueText = backendLabel
            caption = when {
                capability == null -> "CHECK"
                available -> "READY"
                else -> "OFFLINE"
            }
            ringColor = if (available) COLOR_PRIMARY else COLOR_WARN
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
        val backendTitle = if (capability == null) {
            "未检测到可用后端"
        } else {
            capability.backend.displayName.substringBefore(" · ")
        }
        info.addView(
            ctx.rowBetween(
                ctx.label(backendTitle, 15f, COLOR_TEXT, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                ctx.pill(
                    backendLabel,
                    if (available) PillTone.GREEN else PillTone.AMBER,
                ),
            ),
        )
        info.addView(
            ctx.label(
                capability?.detail?.takeIf { it.isNotBlank() } ?: "点击「重新检测」刷新运行时能力",
                9.5f,
                COLOR_MUTED,
            ).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(3), 0, ctx.dp(2))
            },
        )
        val gib = 1024.0 * 1024.0 * 1024.0
        val thermal = DeviceGovernor.thermalAdvice(profile.thermalStatus).substringBefore("：")
        info.addView(
            metricRow(
                ctx,
                "内存",
                String.format(
                    Locale.US,
                    "%.1f / %.1f GB",
                    profile.availableRamBytes / gib,
                    profile.totalRamBytes / gib,
                ),
            ),
        )
        info.addView(metricRow(ctx, "热状态", thermal))
        info.addView(
            metricRow(
                ctx,
                "设备",
                "${profile.model} · ${profile.socModel.ifBlank { "SoC 未知" }}",
            ),
        )
        body.addView(info)
        card.addView(body)
        return card
    }

    private fun buildFallback(
        ctx: Context,
        capabilities: List<RuntimeCapability>,
        selected: RuntimeCapability?,
        preference: BackendPreference,
    ): LinearLayout {
        val card = ctx.card()
        val mode = if (preference == BackendPreference.AUTO) {
            "AUTO"
        } else {
            "FIXED · ${preference.name}"
        }
        card.addView(
            ctx.rowBetween(
                ctx.label("自动回退链路", 12.5f, COLOR_TEXT, bold = true),
                ctx.monoLabel(mode, 9.5f, COLOR_MUTED),
            ),
        )
        card.addView(
            ctx.label("加载失败时按顺序回退；手动模式固定单一后端。", 10.5f, COLOR_MUTED).apply {
                setPadding(0, ctx.dp(3), 0, ctx.dp(10))
            },
        )

        val chain = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chainBackends = listOf(
            RuntimeBackend.HEXAGON to "Hexagon\nHTP0",
            RuntimeBackend.OPENCL to "Adreno\nGPU",
            RuntimeBackend.CPU to "CPU\nLLAMA.CPP",
        )
        for ((index, entry) in chainBackends.withIndex()) {
            val (backend, title) = entry
            val capability = capabilities.firstOrNull { it.backend == backend }
            val isSelected = selected?.backend == backend
            chain.addView(
                fallbackNode(
                    ctx = ctx,
                    title = title,
                    status = when {
                        isSelected && capability?.available == true -> "当前"
                        capability?.available == true -> "可用"
                        else -> "不可用"
                    },
                    selected = isSelected,
                    available = capability?.available == true,
                ),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (index != chainBackends.lastIndex) {
                chain.addView(
                    ctx.label("›", 20f, COLOR_SUBTLE, bold = true).apply {
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(44))
                    },
                )
            }
        }
        card.addView(chain)
        card.addView(
            ctx.label(
                "默认按 Hexagon NPU → Adreno GPU → CPU 依次尝试。",
                9.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, ctx.dp(10), 0, 0) },
        )
        return card
    }

    private fun fallbackNode(
        ctx: Context,
        title: String,
        status: String,
        selected: Boolean,
        available: Boolean,
    ): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(6), ctx.dp(10), ctx.dp(6), ctx.dp(9))
            background = when {
                selected && available -> ctx.roundedDrawable(COLOR_PRIMARY, 14f)
                selected -> ctx.roundedDrawable(COLOR_ERROR_SOFT, 14f, COLOR_ERROR)
                available -> ctx.roundedDrawable(COLOR_SURFACE, 14f, COLOR_BORDER)
                else -> ctx.roundedDrawable(COLOR_BG, 14f, COLOR_LINE)
            }
            addView(
                ctx.label(
                    title,
                    10.5f,
                    if (selected && available) Color.WHITE else if (available) COLOR_TEXT else COLOR_SUBTLE,
                    bold = true,
                ).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setLineSpacing(0f, 1.05f)
                },
            )
            addView(
                ctx.monoLabel(
                    status,
                    8.5f,
                    when {
                        selected && available -> Color.parseColor("#D5F2E3")
                        selected -> COLOR_ERROR
                        available -> COLOR_PRIMARY
                        else -> COLOR_SUBTLE
                    },
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, ctx.dp(4), 0, 0)
                },
            )
        }

    private fun buildOverview(ctx: Context, profile: DeviceProfile): LinearLayout {
        val gib = 1024.0 * 1024.0 * 1024.0
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        section.addView(
            ctx.sectionHeader(
                "设备概览",
                "ANDROID ${profile.androidRelease} · ${profile.primaryAbi.ifBlank { "ABI ?" }.uppercase(Locale.US)}",
            ),
        )
        val card = ctx.card()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            overviewCell(
                ctx,
                "可用内存",
                String.format(Locale.US, "%.1f GB", profile.availableRamBytes / gib),
            ),
        )
        row.addView(overviewDivider(ctx))
        row.addView(overviewCell(ctx, "CPU", "${profile.cpuCores} 核"))
        row.addView(overviewDivider(ctx))
        row.addView(overviewCell(ctx, "页面大小", "${pageSizeKb()} KB"))
        row.addView(overviewDivider(ctx))
        row.addView(
            overviewCell(
                ctx,
                "ABI",
                profile.primaryAbi.ifBlank { "--" },
                compact = true,
            ),
        )
        card.addView(row)
        section.addView(card)
        return section
    }

    private fun buildPreset(
        ctx: Context,
        profile: DeviceProfile,
        preset: RuntimePreset,
        budget: MemoryBudget,
    ): LinearLayout {
        val gib = 1024.0 * 1024.0 * 1024.0
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        section.addView(
            ctx.sectionHeader(
                "资源档位",
                "${profile.totalRamBytes / DeviceGovernor.GIB} GB RAM",
            ),
        )
        val card = ctx.card().apply {
            isClickable = true
            setOnClickListener { showPresetDialog(ctx, profile) }
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "选择资源档位"
            setOnClickListener { showPresetDialog(ctx, profile) }
        }
        top.addView(ctx.iconTile(R.drawable.ic_cpu, sizeDp = 40))
        val copy = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { leftMargin = ctx.dp(11) }
        }
        copy.addView(ctx.label(preset.label, 13.5f, COLOR_TEXT, bold = true))
        copy.addView(
            ctx.monoLabel(
                "${preset.contextTokens} ctx · ${preset.threads} 线程 · 并发 ${preset.maxParallel}",
                9.5f,
                COLOR_PRIMARY,
            ).apply { setPadding(0, ctx.dp(4), 0, 0) },
        )
        top.addView(copy)
        top.addView(ctx.iconView(R.drawable.ic_chevron_right, COLOR_SUBTLE, 18))
        card.addView(top)
        card.addDivider(ctx)
        card.addView(
            metricRow(
                ctx,
                "系统保留",
                String.format(Locale.US, "%.1f GB", budget.systemReserveBytes / gib),
            ),
        )
        card.addView(
            metricRow(
                ctx,
                "应用预算",
                String.format(Locale.US, "%.1f GB", preset.appBudgetBytes / gib),
            ),
        )
        val pressure = DeviceGovernor.classifyPressure(profile)
        val pressureText = when (pressure) {
            MemoryPressureLevel.NORMAL -> "内存压力正常"
            MemoryPressureLevel.MODERATE -> "内存压力偏高，建议降低上下文"
            MemoryPressureLevel.CRITICAL -> "可用内存偏低，请先释放后台任务"
        }
        card.addView(
            ctx.pill(
                pressureText,
                if (pressure == MemoryPressureLevel.NORMAL) {
                    PillTone.GREEN
                } else {
                    PillTone.AMBER
                },
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(8) }
            },
        )
        section.addView(card)
        return section
    }

    private fun showPresetDialog(ctx: Context, profile: DeviceProfile) {
        val app = ctx.appContainer
        val autoPreset = DeviceGovernor.presetFor(profile)
        val tiers = DeviceGovernor.PRESET_TIERS
        val labels = buildList {
            add("自动（${autoPreset.label}）")
            tiers.forEach { tier ->
                val p = DeviceGovernor.presetForTier(profile, tier)
                add("${p.label} · ${p.contextTokens} ctx · ${p.threads} 线程 · ${p.appBudgetBytes / DeviceGovernor.GIB} GB 预算")
            }
        }
        val currentTier = app.settings.presetTier
        val checked = if (currentTier in tiers) tiers.indexOf(currentTier) + 1 else 0
        AlertDialog.Builder(ctx)
            .setTitle("选择资源档位")
            .setMessage("高于设备内存的档位可能导致系统回收或 OOM，仅建议调试时使用。")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                app.settings.presetTier = if (which == 0) "auto" else tiers[which - 1]
                dialog.dismiss()
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildDetails(
        ctx: Context,
        profile: DeviceProfile,
        capabilities: List<RuntimeCapability>,
    ): LinearLayout {
        val gib = 1024.0 * 1024.0 * 1024.0
        val htpCapability = capabilities.firstOrNull { it.backend == RuntimeBackend.HEXAGON }
        val openclCapability = capabilities.firstOrNull { it.backend == RuntimeBackend.OPENCL }
        fun runtimeState(capability: RuntimeCapability?): String = when {
            capability == null -> "未检测"
            capability.available -> "运行时可用"
            else -> "运行时不可用"
        }
        val section = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        section.addView(ctx.sectionHeader("后端与硬件", "LOCAL PROBE"))
        val card = ctx.card()
        card.addView(
            metricRow(
                ctx,
                "系统",
                "${profile.manufacturer} ${profile.model} · Android ${profile.androidRelease} (SDK ${profile.sdkInt})",
                multiLine = true,
            ),
        )
        card.addView(
            metricRow(
                ctx,
                "GPU",
                profile.gpuInfo.ifBlank { "系统未提供" },
                multiLine = true,
            ),
        )
        card.addView(
            metricRow(
                ctx,
                "存储",
                String.format(
                    Locale.US,
                    "%.1f GB 可用 / %.1f GB",
                    profile.freeStorageBytes / gib,
                    profile.totalStorageBytes / gib,
                ),
            ),
        )
        val battery = if (profile.batteryPercent < 0) {
            "未知"
        } else {
            "${profile.batteryPercent}% · 省电模式${if (profile.powerSaveMode) "开" else "关"}"
        }
        card.addView(metricRow(ctx, "电量", battery))
        card.addView(
            metricRow(
                ctx,
                "运行时探测",
                buildString {
                    append("HTP0=").append(runtimeState(htpCapability))
                    append(" · OpenCL=").append(runtimeState(openclCapability))
                    append(" · Vulkan=").append(if (profile.vulkanSupported) "系统支持" else "未发现")
                },
                multiLine = true,
            ),
        )
        card.addDivider(ctx)
        for (capability in capabilities) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(7) }
            }
            row.addView(
                ctx.rowBetween(
                    ctx.label(capability.backend.displayName, 10.5f, COLOR_TEXT, bold = true),
                    ctx.pill(
                        if (capability.available) "可用" else "不可用",
                        if (capability.available) PillTone.GREEN else PillTone.NEUTRAL,
                    ),
                ),
            )
            if (capability.detail.isNotBlank()) {
                row.addView(
                    ctx.label(capability.detail, 9.5f, COLOR_MUTED).apply {
                        setPadding(0, ctx.dp(4), 0, 0)
                    },
                )
            }
            card.addView(row)
        }
        card.addView(
            ctx.label(
                "HTP0 状态以实际运行时后端探测为准；未发现 QNN 系统库不等于 NPU 不可用。",
                9.5f,
                COLOR_MUTED,
            ).apply {
                setPadding(0, ctx.dp(12), 0, 0)
                setLineSpacing(0f, 1.12f)
            },
        )
        section.addView(card)
        return section
    }

    private fun metricRow(
        ctx: Context,
        label: String,
        value: String,
        multiLine: Boolean = false,
    ): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (multiLine) Gravity.TOP else Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(7) }
            addView(
                ctx.label(label, 9.5f, COLOR_MUTED, bold = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.72f),
            )
            addView(
                ctx.label(value, 10.5f, COLOR_TEXT, bold = true).apply {
                    gravity = Gravity.END
                    if (multiLine) {
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(ctx.dp(8), 0, 0, 0)
                    } else {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.75f),
            )
        }

    private fun overviewCell(
        ctx: Context,
        label: String,
        value: String,
        compact: Boolean = false,
    ): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            addView(ctx.label(label, 8.5f, COLOR_MUTED, bold = true))
            addView(
                ctx.label(value, if (compact) 9f else 11f, COLOR_TEXT, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(5), 0, 0)
                },
            )
        }

    private fun overviewDivider(ctx: Context): View =
        View(ctx).apply {
            setBackgroundColor(COLOR_LINE)
            layoutParams = LinearLayout.LayoutParams(ctx.dp(1), ctx.dp(30)).apply {
                leftMargin = ctx.dp(7)
                rightMargin = ctx.dp(7)
            }
        }

    private fun compactAction(
        ctx: Context,
        text: String,
        @DrawableRes iconRes: Int,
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

    private fun pageSizeKb(): Int = runCatching {
        (Os.sysconf(OsConstants._SC_PAGESIZE) / 1024L).toInt()
    }.getOrDefault(4)
}
