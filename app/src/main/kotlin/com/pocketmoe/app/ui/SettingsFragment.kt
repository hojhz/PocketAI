package com.pocketmoe.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import com.pocketmoe.app.BuildConfig
import com.pocketmoe.app.MainActivity
import com.pocketmoe.app.R
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.nativebridge.LlamaJni
import com.pocketmoe.app.core.runtime.KvCacheMode
import kotlin.math.roundToInt
import java.util.Locale

class SettingsFragment : Fragment() {
    private lateinit var backendHost: LinearLayout
    private lateinit var threadsValue: TextView
    private lateinit var threadsMode: TextView
    private lateinit var contextField: EditText
    private lateinit var temperatureField: EditText
    private lateinit var repeatPenaltyField: EditText
    private lateinit var minPField: EditText
    private lateinit var stopStringsField: EditText
    private lateinit var maxTokensField: EditText
    private lateinit var promptField: EditText
    private lateinit var status: TextView
    private var selectedBackend = "auto"
    private var threadCount = 4
    private var mtpStatsLabel: TextView? = null

    private val backendKeys = listOf("auto", "hexagon", "opencl", "cpu")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val app = ctx.appContainer
        selectedBackend = app.settings.backendPreference.takeIf { it in backendKeys } ?: "auto"
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val presetThreads = preset.threads.coerceIn(1, 4)
        val memoryGb = (profile.totalRamBytes / (1024.0 * 1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
        threadCount = app.settings.threadsOverride.takeIf { it > 0 } ?: presetThreads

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
                title = "设置",
                subtitle = "推理、隐私与本机数据",
                action = ctx.pill("✓ 自动保存", PillTone.GREEN).apply {
                    setPadding(ctx.dp(11), ctx.dp(7), ctx.dp(11), ctx.dp(7))
                },
            ),
        )

        root.addView(ctx.sectionHeader("推理后端", "NPU FIRST"))
        backendHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(backendHost)
        rebuildBackendOptions()

        root.addView(ctx.sectionHeader("推理参数", "$memoryGb GB SAFE"))
        root.addView(ctx.buildParametersCard(presetThreads))

        root.addView(ctx.sectionHeader("投机解码", "MTP · 实验"))
        root.addView(ctx.buildMtpCard().also { mtpStatsLabel = it.findViewById(MTP_STATS_VIEW_ID) })
        refreshMtpStats()

        root.addView(ctx.sectionHeader("缓存与上下文", "KV · PREFIX · COMPRESS"))
        root.addView(ctx.buildMemoryCard())

        root.addView(ctx.sectionHeader("系统提示词"))
        root.addView(ctx.buildSystemPromptCard())

        root.addView(ctx.sectionHeader("工具调用", "LOCAL TOOLS"))
        root.addView(ctx.buildToolsCard())

        root.addView(ctx.sectionHeader("联网搜索", "NO API KEY"))
        root.addView(ctx.buildWebSearchCard())

        root.addView(ctx.sectionHeader("知识库、预设与备份", "LOCAL DATA"))
        root.addView(ctx.buildDataCard())

        status = ctx.label("", 11.5f, COLOR_MUTED).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, ctx.dp(1), 0, ctx.dp(5))
            text = "修改自动保存 · 推理参数在离开输入框时生效"
        }
        root.addView(status)
        ctx.attachAutoSave()

        root.addView(ctx.sectionHeader("对话语音"))
        root.addView(ctx.buildSpeechCard())

        root.addView(ctx.sectionHeader("隐私与权限", "OFFLINE"))
        root.addView(ctx.buildPrivacyCard())
        root.addView(
            ctx.label(
                "PocketMoE ${BuildConfig.VERSION_NAME} · Apache-2.0",
                10.5f,
                COLOR_MUTED,
                bold = true,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, ctx.dp(14), 0, 0)
                typeface = Typeface.create("monospace", Typeface.BOLD)
            },
        )
        return scroll
    }

    override fun onPause() {
        if (::contextField.isInitialized && ::promptField.isInitialized) {
            saveParameters(showErrors = false)
        }
        super.onPause()
    }

    private fun Context.attachAutoSave() {
        listOf(contextField, temperatureField, maxTokensField, promptField).forEach { field ->
            field.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) saveParameters(showErrors = true)
            }
        }
    }

    private fun rebuildBackendOptions() {
        val ctx = requireContext()
        backendHost.removeAllViews()
        val backendCard = ctx.card().apply {
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = ctx.dp(14)
        }
        backendKeys.forEachIndexed { index, key ->
            val (title, subtitle) = when (key) {
                "auto" -> "自动（推荐）" to "Hexagon HTP0 → Adreno OpenCL → CPU"
                "hexagon" -> "仅 Hexagon NPU" to "HTP0 · 失败时不自动回退"
                "opencl" -> "仅 Adreno GPU" to "OpenCL · 失败时不自动回退"
                else -> "仅 CPU" to "兼容性优先 · 速度较慢"
            }
            backendCard.addView(
                ctx.buildBackendRow(
                    title = title,
                    subtitle = subtitle,
                    selected = selectedBackend == key,
                    recommended = key == "auto",
                    onClick = {
                        selectedBackend = key
                        ctx.appContainer.settings.backendPreference = key
                        rebuildBackendOptions()
                        setStatus(
                            when (key) {
                                "auto" -> "已保存：优先 Hexagon NPU，失败自动回退"
                                "hexagon" -> "已保存：仅使用 Hexagon NPU"
                                "opencl" -> "已保存：仅使用 Adreno OpenCL"
                                else -> "已保存：仅使用 CPU"
                            },
                            COLOR_PRIMARY,
                        )
                    },
                ),
            )
            if (index != backendKeys.lastIndex) {
                backendCard.addDivider(ctx)
            }
        }
        backendHost.addView(backendCard)
    }

    private fun Context.buildBackendRow(
        title: String,
        subtitle: String,
        selected: Boolean,
        recommended: Boolean,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(11), dp(10), dp(11))
        background = roundedDrawable(
            if (selected) COLOR_PRIMARY_SOFT else Color.TRANSPARENT,
            15f,
            if (selected) Color.parseColor("#B6D9C8") else null,
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }

        addView(
            TextView(this@buildBackendRow).apply {
                text = if (selected) "✓" else ""
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                includeFontPadding = false
                background = roundedDrawable(
                    if (selected) COLOR_PRIMARY else Color.TRANSPARENT,
                    100f,
                    if (selected) null else Color.parseColor("#B6C8BE"),
                    1.5f,
                )
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    marginEnd = dp(11)
                }
            },
        )
        val copy = LinearLayout(this@buildBackendRow).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label(title, 13.5f, COLOR_TEXT, bold = true))
        copy.addView(
            label(subtitle, 10.5f, COLOR_MUTED).apply {
                setPadding(0, dp(3), 0, 0)
            },
        )
        addView(copy)
        if (recommended) {
            addView(
                pill("推荐", PillTone.GREEN).apply {
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                },
            )
        }
    }

    private fun Context.buildParametersCard(presetThreads: Int): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(
            buildParameterRow(
                title = "上下文长度",
                subtitle = "0 = 自动（当前档位 ${appContainer.preset().contextTokens}）",
                field = styledInput().also {
                    contextField = it
                    it.inputType = InputType.TYPE_CLASS_NUMBER
                    it.hint = "0"
                    it.setText(
                        this@buildParametersCard.getString(
                            R.string.settings_value_int,
                            appContainer.settings.contextSizeOverride,
                        ),
                    )
                },
            ),
        )
        addDivider(this@buildParametersCard)
        addView(buildThreadsRow(presetThreads))
        addDivider(this@buildParametersCard)
        addView(
            buildParameterRow(
                title = "Temperature",
                subtitle = "越低越稳定，越高越发散",
                field = styledInput().also {
                    temperatureField = it
                    it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    it.hint = "0.70"
                    it.setText(
                        this@buildParametersCard.getString(
                            R.string.settings_value_decimal,
                            appContainer.settings.temperature,
                        ),
                    )
                },
            ),
        )
        addDivider(this@buildParametersCard)
        addView(
            buildParameterRow(
                title = "最大输出",
                subtitle = "单次回复 token 上限",
                field = styledInput().also {
                    maxTokensField = it
                    it.inputType = InputType.TYPE_CLASS_NUMBER
                    it.hint = "512"
                    it.setText(
                        this@buildParametersCard.getString(
                            R.string.settings_value_int,
                            appContainer.settings.maxTokens,
                        ),
                    )
                },
            ),
        )
        addDivider(this@buildParametersCard)
        addView(
            buildParameterRow(
                title = "Repeat penalty",
                subtitle = ">1 惩罚重复 token（0.5–2.0）",
                field = styledInput().also {
                    repeatPenaltyField = it
                    it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    it.hint = "1.10"
                    it.setText(
                        this@buildParametersCard.getString(
                            R.string.settings_value_decimal,
                            appContainer.settings.repeatPenalty,
                        ),
                    )
                },
            ),
        )
        addDivider(this@buildParametersCard)
        addView(
            buildParameterRow(
                title = "Min-P",
                subtitle = "0 = 关闭；过滤低于阈值的长尾（0–1）",
                field = styledInput().also {
                    minPField = it
                    it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    it.hint = "0.05"
                    it.setText(
                        this@buildParametersCard.getString(
                            R.string.settings_value_decimal,
                            appContainer.settings.minP,
                        ),
                    )
                },
            ),
        )
        addDivider(this@buildParametersCard)
        addView(label("停止串", 13f, COLOR_TEXT, bold = true).apply {
            setPadding(dp(4), dp(10), 0, 0)
        })
        addView(label("每行一个；生成到这些文本时截断，不显示停止串本身", 10f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(3), 0, dp(6))
        })
        stopStringsField = EditText(this@buildParametersCard).apply {
            setText(appContainer.settings.stopStrings)
            hint = "例如：\n---\n</answer>"
            setHintTextColor(COLOR_SUBTLE)
            textSize = 12f
            setTextColor(COLOR_TEXT)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 4
            includeFontPadding = false
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_LINE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        addView(stopStringsField)
    }

    private fun Context.buildParameterRow(
        title: String,
        subtitle: String,
        field: EditText,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val copy = LinearLayout(this@buildParameterRow).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label(title, 13f, COLOR_TEXT, bold = true))
        copy.addView(
            label(subtitle, 10f, COLOR_MUTED).apply {
                setPadding(0, dp(3), dp(8), 0)
            },
        )
        addView(copy)
        addView(field)
    }

    private fun Context.buildThreadsRow(presetThreads: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val copy = LinearLayout(this@buildThreadsRow).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(label("CPU 线程", 13f, COLOR_TEXT, bold = true))
            threadsMode = label("", 10f, COLOR_MUTED).apply {
                setPadding(0, dp(3), dp(8), 0)
                isClickable = true
                setOnClickListener {
                    appContainer.settings.threadsOverride = 0
                    threadCount = presetThreads
                    updateThreadControls(presetThreads)
                    setStatus("线程已恢复为自动档位 $presetThreads", COLOR_PRIMARY)
                }
            }
            copy.addView(threadsMode)
            addView(copy)

            val stepper = LinearLayout(this@buildThreadsRow).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_LINE)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            stepper.addView(stepButton("−") {
                if (threadCount > 1) {
                    threadCount -= 1
                    appContainer.settings.threadsOverride = threadCount
                    updateThreadControls(presetThreads)
                    setStatus("已设为 $threadCount 线程，下次加载生效", COLOR_PRIMARY)
                }
            })
            threadsValue = label("", 14f, COLOR_TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(5), dp(8), dp(5))
                layoutParams = LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            stepper.addView(threadsValue)
            stepper.addView(stepButton("+") {
                if (threadCount < 4) {
                    threadCount += 1
                    appContainer.settings.threadsOverride = threadCount
                    updateThreadControls(presetThreads)
                    setStatus("已设为 $threadCount 线程，下次加载生效", COLOR_PRIMARY)
                }
            })
            addView(stepper)
            updateThreadControls(presetThreads)
        }

    private fun Context.stepButton(text: String, onClick: () -> Unit): TextView =
        label(text, 17f, COLOR_PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(1), 0, dp(3))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(32))
        }

    private fun updateThreadControls(presetThreads: Int) {
        if (!::threadsValue.isInitialized || !::threadsMode.isInitialized) return
        threadsValue.text = requireContext().getString(R.string.settings_value_int, threadCount)
        val isAutomatic = requireContext().appContainer.settings.threadsOverride == 0
        threadsMode.text =
            if (isAutomatic) "自动档位 $presetThreads · 点击恢复" else "手动 · 自动档位 $presetThreads"
    }

    private fun Context.styledInput(): EditText =
        EditText(this).apply {
            setSingleLine(true)
            textSize = 14f
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_SUBTLE)
            includeFontPadding = false
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedDrawable(COLOR_SURFACE_SOFT, 13f, COLOR_LINE)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            minWidth = dp(86)
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(42))
            setSelectAllOnFocus(true)
        }

    private fun Context.buildWebSearchCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(label("启用联网搜索（免 Key）", 13f, COLOR_TEXT, bold = true))
        addView(
            label(
                "开启后，每次发送会在本机通过 Bing CN / 百度 / DuckDuckGo 搜索，并把查询词和解读到的结果页文本发送到对应网站；关闭时完全本地。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(4), 0, dp(8)) },
        )
        addView(
            SwitchCompat(this@buildWebSearchCard).apply {
                isChecked = appContainer.settings.webSearchEnabled
                setOnCheckedChangeListener { _, checked ->
                    appContainer.settings.webSearchEnabled = checked
                    setStatus(
                        if (checked) "联网搜索已开启，下次发送生效" else "联网搜索已关闭",
                        COLOR_PRIMARY,
                    )
                }
            },
        )
    }

    private fun Context.buildToolsCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(label("受控工具（每轮最多调用 3 次）", 13f, COLOR_TEXT, bold = true))
        addView(
            label(
                "模型按受控 JSON 协议调用工具，应用执行后把结果回填再生成回答；计算在本地安全解析表达式，不执行任意代码，日期时间读取本机时区。联网搜索沿用下方单独开关（默认关闭）。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(4), 0, dp(6)) },
        )
        addView(toolSwitchRow("计算器", "支持 + − × ÷、括号、百分比与大数", appContainer.settings.calculatorToolEnabled) { checked ->
            appContainer.settings.calculatorToolEnabled = checked
            setStatus(if (checked) "计算器工具已开启" else "计算器工具已关闭", COLOR_PRIMARY)
        })
        addDivider(this@buildToolsCard)
        addView(toolSwitchRow("日期时间", "读取本机时区的当前时间", appContainer.settings.dateTimeToolEnabled) { checked ->
            appContainer.settings.dateTimeToolEnabled = checked
            setStatus(if (checked) "日期时间工具已开启" else "日期时间工具已关闭", COLOR_PRIMARY)
        })
        addDivider(this@buildToolsCard)
        addView(toolSwitchRow("知识库检索", "在对话所选知识库中检索 Top-K 片段", appContainer.settings.knowledgeToolEnabled) { checked ->
            appContainer.settings.knowledgeToolEnabled = checked
            setStatus(if (checked) "知识库检索已开启" else "知识库检索已关闭", COLOR_PRIMARY)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshMtpStats()
    }

    private fun refreshMtpStats() {
        val view = mtpStatsLabel ?: return
        if (!LlamaJni.isLoaded) {
            view.text = "MTP 统计：原生库未加载"
            return
        }
        val current = context?.appContainer?.activeSession
        if (current == null) {
            view.text = "MTP 统计：暂无（加载模型并对话后显示）"
            return
        }
        val raw = try {
            current.mtpStats()
        } catch (e: Throwable) {
            "MTP 统计：读取失败（${e.message ?: e.javaClass.simpleName}）".also { view.text = it; return }
        }
        if (raw == null) {
            view.text = "MTP 统计：暂无（需开启 MTP 并加载模型）"
            return
        }
        view.text = formatMtpStats(raw)
    }

    private fun formatMtpStats(raw: String): String {
        val map = HashMap<String, Long>()
        for (part in raw.split(',')) {
            val kv = part.trim().split('=', limit = 2)
            val key = kv.getOrNull(0)?.trim() ?: continue
            val value = kv.getOrNull(1)?.trim()?.toLongOrNull() ?: continue
            map[key] = value
        }
        val rounds = map["rounds"]
        val drafts = map["drafts"]
        val accepted = map["accepted"]
        val plain = map["plain"]
        val paused = map["paused"]
        if (rounds == null || drafts == null || accepted == null || plain == null || paused == null) {
            return "MTP 统计：数据格式异常：$raw"
        }
        val rate = if (drafts == 0L) 0.0 else accepted.toDouble() / drafts.toDouble() * 100.0
        val avg = if (rounds == 0L) 0.0 else accepted.toDouble() / rounds.toDouble()
        return "MTP 统计：草稿回合 $rounds，草拟 $drafts 个 token，接受 $accepted 个（${String.format(Locale.US, "%.1f", rate)}%），平均每轮接受 ${String.format(Locale.US, "%.2f", avg)} 个，普通解码 $plain 回合\n" +
            (if (paused == 1L) "自动回退：进行中（接受率偏低时已暂停草拟）" else "自动回退：未触发")
    }

    private fun Context.buildMtpCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(label("启用 MTP 投机解码", 13f, COLOR_TEXT, bold = true))
        addView(
            label(
                "需要模型自带 MTP 头（如 Qwen3.5-4B MTP 版 / 拼好 MTP 的 Huihui-4B）。开启后由 MTP 头一次草拟最多 N 个 token（N 为下方设置），再由主模型单批验证；关闭或模型不支持时走普通解码。当前仅文本回合生效。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(4), 0, dp(8)) },
        )
        addView(
            SwitchCompat(this@buildMtpCard).apply {
                isChecked = appContainer.settings.mtpEnabled
                contentDescription = "启用 MTP 投机解码"
                setOnCheckedChangeListener { _, checked ->
                    appContainer.settings.mtpEnabled = checked
                    setStatus(
                        if (checked) "MTP 投机解码已开启，下次加载模型生效（需模型含 MTP 头）" else "MTP 投机解码已关闭",
                        COLOR_PRIMARY,
                    )
                }
            },
        )
        addView(
            label("每轮草拟 token 数", 13f, COLOR_TEXT, bold = true).apply {
                setPadding(0, dp(10), 0, dp(2))
            },
        )
        addView(
            label(
                "数值越小越稳，越大在接受率高时越快。默认 3；手机上如果开了 MTP 反而更慢，可以先试 1 或 2。下次加载模型生效。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, 0, 0, dp(2)) },
        )
        val currentDraftMax = appContainer.settings.mtpDraftMax
        addView(
            RadioGroup(this@buildMtpCard).apply {
                orientation = LinearLayout.HORIZONTAL
                contentDescription = "每轮草拟 token 数"
                for (n in listOf(1, 2, 3)) {
                    addView(
                        RadioButton(this@buildMtpCard).apply {
                            id = View.generateViewId()
                            text = n.toString()
                            textSize = 13f
                            setTextColor(COLOR_TEXT)
                            isChecked = n == currentDraftMax
                            contentDescription = "每轮草拟 $n 个 token"
                            setOnCheckedChangeListener { _, checked ->
                                if (!checked) return@setOnCheckedChangeListener
                                appContainer.settings.mtpDraftMax = n
                                setStatus("每轮草拟 token 数：$n，下次加载模型生效", COLOR_PRIMARY)
                            }
                        },
                    )
                }
            },
        )
        addView(
            label("MTP 统计：暂无（加载模型并对话后显示）", 10f, COLOR_MUTED).apply {
                id = MTP_STATS_VIEW_ID
                setPadding(0, dp(10), 0, 0)
            },
        )
    }

    private fun Context.buildMemoryCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(label("KV Cache 量化", 13f, COLOR_TEXT, bold = true))
        addView(
            label(
                "Q8_0 将 KV Cache 从 FP16 降到 8 bit（约省一半 KV 内存/显存）；Q4_0 更省但精度损失更大。量化模式会启用 Flash Attention；若当前后端初始化失败会自动回退 F16。下次加载模型生效。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(4), 0, dp(8)) },
        )
        addView(
            RadioGroup(this@buildMemoryCard).apply {
                orientation = LinearLayout.HORIZONTAL
                contentDescription = "KV Cache 量化模式"
                val current = KvCacheMode.fromKey(appContainer.settings.kvCacheMode)
                for (mode in KvCacheMode.entries) {
                    addView(
                        RadioButton(this@buildMemoryCard).apply {
                            id = View.generateViewId()
                            text = when (mode) {
                                KvCacheMode.AUTO -> "自动"
                                KvCacheMode.F16 -> "F16"
                                KvCacheMode.Q8_0 -> "Q8_0"
                                KvCacheMode.Q4_0 -> "Q4_0"
                            }
                            textSize = 13f
                            setTextColor(COLOR_TEXT)
                            isChecked = mode == current
                            contentDescription = mode.label
                            setOnCheckedChangeListener { _, checked ->
                                if (!checked) return@setOnCheckedChangeListener
                                appContainer.settings.kvCacheMode = mode.key
                                setStatus("KV Cache 量化：${mode.label}，下次加载模型生效", COLOR_PRIMARY)
                            }
                        },
                    )
                }
            },
        )
        addView(
            label(
                "自动：CPU 用 Q8_0，Hexagon / OpenCL 保持 F16。",
                10f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(2), 0, dp(10)) },
        )
        addView(
            toolSwitchRow(
                title = "启用前缀缓存",
                subtitle = "同会话复用系统提示词/历史回复的 KV 前缀，并在释放会话时写盘，下次加载同一模型/后端/上下文/KV 类型时恢复；MTP 开启时仍禁用前缀缓存。下次加载模型生效。",
                checked = appContainer.settings.prefixCacheEnabled,
            ) { checked ->
                appContainer.settings.prefixCacheEnabled = checked
                setStatus(
                    if (checked) "前缀缓存已开启，下次加载模型生效" else "前缀缓存已关闭，下次加载模型生效",
                    COLOR_PRIMARY,
                )
            },
        )
        addDivider(this@buildMemoryCard)
        addView(
            toolSwitchRow(
                title = "启用上下文压缩",
                subtitle = "对话超出上下文预算时，把最早被挤掉的完整轮次压缩成确定性的提取式摘要（不调用模型），保留最近对话；摘要放不下时回退为原来的直接折叠。下次生成生效。",
                checked = appContainer.settings.contextCompressionEnabled,
            ) { checked ->
                appContainer.settings.contextCompressionEnabled = checked
                setStatus(if (checked) "上下文压缩已开启" else "上下文压缩已关闭", COLOR_PRIMARY)
            },
        )
    }

    private fun Context.toolSwitchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(8), dp(2), dp(8))
        val copy = LinearLayout(this@toolSwitchRow).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label(title, 13f, COLOR_TEXT, bold = true))
        copy.addView(label(subtitle, 10f, COLOR_MUTED).apply { setPadding(0, dp(2), dp(8), 0) })
        addView(copy)
        addView(
            SwitchCompat(this@toolSwitchRow).apply {
                isChecked = checked
                contentDescription = title
                setOnCheckedChangeListener { _, value -> onChanged(value) }
            },
        )
    }

    private fun Context.buildDataCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(dataNavRow(
            title = "知识库",
            subtitle = "导入 TXT / MD / DOCX / HTML，本机切块与 FTS 检索，回答带引用",
        ) { navigateTo("knowledge") })
        addDivider(this@buildDataCard)
        addView(dataNavRow(
            title = "预设助手",
            subtitle = "内置翻译、总结、润色、代码解释等模板，可自定义增删改",
        ) { navigateTo("presets") })
        addDivider(this@buildDataCard)
        addView(dataNavRow(
            title = "备份与恢复",
            subtitle = "导出 / 导入设置、会话、预设、知识库（不含模型权重）",
        ) { navigateTo("backup") })
    }

    private fun Context.dataNavRow(title: String, subtitle: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(10), dp(2), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val copy = LinearLayout(this@dataNavRow).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            copy.addView(label(title, 13.5f, COLOR_TEXT, bold = true))
            copy.addView(label(subtitle, 10f, COLOR_MUTED).apply { setPadding(0, dp(3), dp(8), 0) })
            addView(copy)
            addView(iconView(R.drawable.ic_chevron_right, COLOR_MUTED, 16))
        }

    private fun navigateTo(target: String) {
        parentFragmentManager.setFragmentResult(
            MainActivity.NAVIGATION_RESULT,
            Bundle().apply { putString("target", target) },
        )
    }

    private fun Context.buildSystemPromptCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        addView(label("可选 · 应用于后续新会话", 11f, COLOR_MUTED))
        promptField = EditText(this@buildSystemPromptCard).apply {
            setText(appContainer.settings.systemPrompt)
            hint = "例如：回答尽量简洁，并说明中文技术术语…"
            setHintTextColor(COLOR_SUBTLE)
            textSize = 13f
            setTextColor(COLOR_TEXT)
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            maxLines = 5
            includeFontPadding = false
            setPadding(dp(11), dp(10), dp(11), dp(10))
            background = roundedDrawable(COLOR_SURFACE_SOFT, 14f, COLOR_LINE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        addView(promptField)
    }

    private fun Context.buildSpeechCard(): LinearLayout = card().apply {
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(14)
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(iconTile(R.drawable.ic_voice, COLOR_PRIMARY_SOFT, COLOR_PRIMARY, 42))
        val copy = LinearLayout(this@buildSpeechCard).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        copy.addView(label("AI 回复自动朗读", 13.5f, COLOR_TEXT, bold = true))
        copy.addView(
            label(
                "ZipVoice 在 CPU 上运行；对话中可从右上角进入声音设置。",
                10.5f,
                COLOR_MUTED,
            ).apply { setPadding(0, dp(3), 0, 0) },
        )
        addView(copy)
        val switch = SwitchCompat(this@buildSpeechCard).apply {
            isChecked = appContainer.settings.ttsAutoSpeak
            contentDescription = "AI 回复自动朗读"
            setOnCheckedChangeListener { _, checked ->
                appContainer.settings.ttsAutoSpeak = checked
                setStatus(if (checked) "已开启自动语音回复" else "已关闭自动语音回复", COLOR_PRIMARY)
            }
        }
        addView(switch)
    }

    private fun Context.buildPrivacyCard(): LinearLayout = card().apply {
        addView(
            rowBetween(
                LinearLayout(this@buildPrivacyCard).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(iconTile(R.drawable.ic_shield, COLOR_PRIMARY_SOFT, COLOR_PRIMARY, 42))
                    val copy = LinearLayout(this@buildPrivacyCard).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), 0, dp(8), 0)
                    }
                    copy.addView(label("完全离线", 14f, COLOR_TEXT, bold = true))
                    copy.addView(
                        label("本地优先 · 无账号 · 无遥测", 10.5f, COLOR_MUTED).apply {
                            setPadding(0, dp(3), 0, 0)
                        },
                    )
                    addView(copy)
                },
                pill("已启用", PillTone.GREEN),
            ),
        )
        addDivider(this@buildPrivacyCard)
        addView(
            label(
                "仅声明 INTERNET 权限，且只在用户主动下载模型或手动开启联网搜索时使用。模型通过系统文件选择器导入并保存在应用私有目录；设置、对话、预设、知识库与备份默认只留在本机。诊断报告仅由你主动导出，默认不包含提示词与对话内容。",
                11.5f,
                COLOR_MUTED,
            ).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            },
        )
    }

    private fun saveParameters(showErrors: Boolean = true): Boolean {
        val ctx = requireContext()
        val app = ctx.appContainer
        val contextSize = contextField.text.toString().trim().toIntOrNull() ?: 0
        val temperature = temperatureField.text.toString().trim().replace(',', '.').toFloatOrNull()
        val repeatPenalty = repeatPenaltyField.text.toString().trim().replace(',', '.').toFloatOrNull()
        val minP = minPField.text.toString().trim().replace(',', '.').toFloatOrNull()
        val maxTokens = maxTokensField.text.toString().trim().toIntOrNull()
        if (contextSize !in 0..8192) {
            if (showErrors) {
                setStatus("上下文长度需在 0–8192 之间", COLOR_ERROR)
            }
            return false
        }
        if (temperature == null || temperature !in 0f..2f) {
            if (showErrors) {
                setStatus("Temperature 需在 0–2 之间", COLOR_ERROR)
            }
            return false
        }
        if (maxTokens == null || maxTokens !in 1..4096) {
            if (showErrors) {
                setStatus("最大输出需在 1–4096 之间", COLOR_ERROR)
            }
            return false
        }
        if (repeatPenalty == null || repeatPenalty !in 0.5f..2f) {
            if (showErrors) {
                setStatus("Repeat penalty 需在 0.5–2.0 之间", COLOR_ERROR)
            }
            return false
        }
        if (minP == null || minP !in 0f..1f) {
            if (showErrors) {
                setStatus("Min-P 需在 0–1 之间", COLOR_ERROR)
            }
            return false
        }
        app.settings.contextSizeOverride = contextSize
        app.settings.temperature = temperature
        app.settings.repeatPenalty = repeatPenalty
        app.settings.minP = minP
        app.settings.stopStrings = stopStringsField.text.toString()
            .split('\n')
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        app.settings.maxTokens = maxTokens
        app.settings.systemPrompt = promptField.text.toString().trim()
        app.settings.backendPreference = selectedBackend
        setStatus("已保存 · 下一次加载推理会话时生效", COLOR_PRIMARY)
        return true
    }

    private fun setStatus(message: String, color: Int) {
        if (::status.isInitialized) {
            status.text = message
            status.setTextColor(color)
        }
    }

    private companion object {
        private val MTP_STATS_VIEW_ID = View.generateViewId()
    }
}
