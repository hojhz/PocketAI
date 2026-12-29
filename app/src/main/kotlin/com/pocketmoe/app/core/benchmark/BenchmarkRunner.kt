package com.pocketmoe.app.core.benchmark

import android.content.Context
import android.os.Debug
import android.os.PowerManager
import com.pocketmoe.app.core.data.SettingsStore
import com.pocketmoe.app.core.device.DeviceDetector
import com.pocketmoe.app.core.device.DeviceGovernor
import com.pocketmoe.app.core.device.RuntimePreset
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.core.runtime.BackendPreference
import com.pocketmoe.app.core.runtime.GenerateRequest
import com.pocketmoe.app.core.runtime.GenerationEvent
import com.pocketmoe.app.core.runtime.GenerationStats
import com.pocketmoe.app.core.runtime.LoadConfig
import com.pocketmoe.app.core.runtime.PromptMessage
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimePort
import com.pocketmoe.app.core.runtime.RuntimeSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class BenchmarkRunResult(val report: BenchmarkReport, val output: String)

internal fun benchmarkBackendPreference(value: String?): BackendPreference =
    BackendPreference.entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
        ?: BackendPreference.AUTO

internal fun backendReportName(backend: RuntimeBackend): String = when (backend) {
    RuntimeBackend.CPU -> "cpu"
    RuntimeBackend.HEXAGON -> "hexagon"
    RuntimeBackend.OPENCL -> "opencl"
    RuntimeBackend.VULKAN -> "vulkan"
}

internal data class BenchmarkGenerationMetrics(
    val inputTokens: Int,
    val outputTokens: Int,
    val ttftMs: Double,
    val decodeTokensPerSecond: Double?,
)

internal fun generationMetrics(stats: GenerationStats): BenchmarkGenerationMetrics =
    BenchmarkGenerationMetrics(
        inputTokens = stats.promptTokens,
        outputTokens = stats.generatedTokens,
        ttftMs = stats.ttftMs.toDouble(),
        decodeTokensPerSecond = if (stats.generatedTokens < 2) null else stats.tokensPerSecond,
    )

internal data class CollectedGeneration(
    val output: String,
    val stats: GenerationStats,
)

internal suspend fun collectBenchmarkGeneration(
    session: RuntimeSession,
    request: GenerateRequest,
): CollectedGeneration {
    val output = StringBuilder()
    var finishedStats: GenerationStats? = null
    session.generate(request).collect { event ->
        when (event) {
            is GenerationEvent.Token -> {
                if (finishedStats != null) {
                    throw IllegalStateException("基准生成在 Finished 之后仍输出 token")
                }
                output.append(event.text)
            }
            is GenerationEvent.Finished -> {
                if (finishedStats != null) {
                    throw IllegalStateException("基准生成收到多个 Finished 终止事件")
                }
                finishedStats = event.stats
            }
            is GenerationEvent.Cancelled -> throw IllegalStateException("基准生成被取消")
            is GenerationEvent.Error -> throw IllegalStateException("基准生成失败：${event.message}")
        }
    }
    val stats = finishedStats
        ?: throw IllegalStateException("基准生成结束但未收到 Finished 终止事件")
    return CollectedGeneration(output.toString(), stats)
}

internal class MaxSampleAccumulator {
    private var maximum: Double? = null

    @Synchronized
    fun record(value: Double?) {
        if (value != null && value.isFinite() && value >= 0.0) {
            val current = maximum
            if (current == null || value > current) maximum = value
        }
    }

    @Synchronized
    fun valueOrUnknown(): Double = maximum ?: -1.0
}

internal data class ThermalSnapshot(
    val highestStatus: Int,
    val throttledMs: Long,
    val hadInvalidSample: Boolean,
) {
    val statusName: String
        get() = if (highestStatus < 0) "UNKNOWN" else DeviceGovernor.thermalStatusName(highestStatus)
}

internal class ThermalAccumulator {
    private var previousAtNanos: Long? = null
    private var previousStatus: Int? = null
    private var highestStatus: Int = -1
    private var throttledNanos: Long = 0L
    private var hasValidSample: Boolean = false
    private var hadInvalidSample: Boolean = false

    @Synchronized
    fun record(atNanos: Long, status: Int?) {
        if (status == null || status !in 0..6) {
            hadInvalidSample = true
            previousAtNanos = null
            previousStatus = null
            return
        }
        hasValidSample = true
        if (status > highestStatus) highestStatus = status
        val priorAt = previousAtNanos
        val priorStatus = previousStatus
        if (priorAt != null && priorStatus != null && priorStatus != 0 && atNanos > priorAt) {
            throttledNanos += atNanos - priorAt
        }
        previousAtNanos = atNanos
        previousStatus = status
    }

    @Synchronized
    fun snapshot(): ThermalSnapshot {
        val throttledMs = when {
            !hasValidSample -> -1L
            hadInvalidSample && throttledNanos == 0L -> -1L
            else -> throttledNanos / 1_000_000L
        }
        return ThermalSnapshot(
            highestStatus = highestStatus,
            throttledMs = throttledMs,
            hadInvalidSample = hadInvalidSample,
        )
    }
}

/**
 * Built-in short benchmark. Measures TTFT, decode speed, peak PSS and device state.
 * Any number shown to users must carry these conditions (see docs/benchmark.md).
 */
class BenchmarkRunner(private val context: Context) {
    suspend fun run(
        runtime: RuntimePort,
        model: ModelDescriptor,
        preset: RuntimePreset,
        prompt: String = "请用三句话介绍你自己。",
        maxTokens: Int = 64,
    ): BenchmarkRunResult = withContext(Dispatchers.IO) {
        val profile = DeviceDetector.snapshot(context)
        val startedAt = utcNow()
        val settings = SettingsStore(context.applicationContext)
        val preference = benchmarkBackendPreference(settings.backendPreference)
        val effectiveContextSize = (
            settings.contextSizeOverride.takeIf { it > 0 } ?: preset.contextTokens
            ).coerceAtMost(DeviceGovernor.MAX_CONTEXT_TOKENS)
        val effectiveThreads = settings.threadsOverride
            .takeIf { it > 0 }
            ?.coerceIn(1, 4)
            ?: preset.threads
        val powerManager = runCatching {
            context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()

        val pssTracker = MaxSampleAccumulator()
        val temperatureTracker = MaxSampleAccumulator()
        val thermalAccumulator = ThermalAccumulator()
        val recordPss = { pssTracker.record(currentPssMb()) }
        val recordEnvironment = { atNanos: Long ->
            val temperature = DeviceDetector.batteryTemperatureC(context)
            temperatureTracker.record(if (temperature.isNaN()) null else temperature.toDouble())
            val thermalStatus = try {
                powerManager?.currentThermalStatus
            } catch (_: Throwable) {
                null
            }
            thermalAccumulator.record(atNanos, thermalStatus)
        }

        val readBefore = procReadBytes()
        recordPss()
        recordEnvironment(System.nanoTime())

        coroutineScope {
            val pssSampler = launch(Dispatchers.Default) {
                while (isActive) {
                    delay(PSS_SAMPLE_INTERVAL_MS)
                    recordPss()
                }
            }
            val environmentSampler = launch(Dispatchers.Default) {
                while (isActive) {
                    delay(ENV_SAMPLE_INTERVAL_MS)
                    recordEnvironment(System.nanoTime())
                }
            }

            var session: RuntimeSession? = null
            try {
                val loaded = runtime.load(
                    model,
                    LoadConfig(
                        contextSize = effectiveContextSize,
                        threads = effectiveThreads,
                        batchSize = 512,
                        maxParallel = preset.maxParallel,
                        backendPreference = preference,
                        mtpEnabled = settings.mtpEnabled,
                        mtpDraftMax = settings.mtpDraftMax,
                        kvCacheMode = settings.kvCacheMode,
                        prefixCacheEnabled = settings.prefixCacheEnabled,
                    ),
                )
                session = loaded
                val formattedPrompt = loaded.formatPrompt(listOf(PromptMessage("user", prompt)))
                val collected = collectBenchmarkGeneration(
                    loaded,
                    GenerateRequest(prompt = formattedPrompt, maxTokens = maxTokens, temperature = 0f),
                )
                val readAfter = procReadBytes()

                withContext(NonCancellable) {
                    pssSampler.cancelAndJoin()
                    environmentSampler.cancelAndJoin()
                }
                recordPss()
                recordEnvironment(System.nanoTime())

                val metrics = generationMetrics(collected.stats)
                val peakPssMb = pssTracker.valueOrUnknown()
                val batteryTempC = temperatureTracker.valueOrUnknown()
                val thermal = thermalAccumulator.snapshot()
                val storageReadBytes =
                    if (readBefore >= 0L && readAfter >= 0L) {
                        (readAfter - readBefore).coerceAtLeast(0L)
                    } else {
                        -1L
                    }
                val notes = buildBenchmarkNotes(
                    peakPssMb = peakPssMb,
                    batteryTempC = batteryTempC,
                    storageReadBytes = storageReadBytes,
                    metrics = metrics,
                    thermal = thermal,
                    mtpEnabled = settings.mtpEnabled,
                    mtpDraftMax = settings.mtpDraftMax,
                )
                val report = BenchmarkReport(
                    timestamp = startedAt,
                    device = BenchmarkDevice(
                        manufacturer = profile.manufacturer,
                        model = profile.model,
                        soc = profile.socModel,
                        ramGb = profile.totalRamBytes / (1024.0 * 1024.0 * 1024.0),
                        androidApi = profile.sdkInt,
                    ),
                    model = model.displayName,
                    quantization = model.quantization,
                    contextSize = loaded.info.contextSize,
                    backend = backendReportName(loaded.info.backend),
                    inputTokens = metrics.inputTokens,
                    outputTokens = metrics.outputTokens,
                    ttftMs = metrics.ttftMs,
                    decodeTokensPerSecond = metrics.decodeTokensPerSecond,
                    peakPssMb = peakPssMb,
                    storageReadBytes = storageReadBytes,
                    batteryTempC = batteryTempC,
                    thermalStatus = thermal.statusName,
                    throttledMs = thermal.throttledMs,
                    modelSha256 = model.sha256,
                    notes = notes,
                )
                BenchmarkRunResult(report, collected.output)
            } finally {
                withContext(NonCancellable) {
                    pssSampler.cancelAndJoin()
                    environmentSampler.cancelAndJoin()
                    session?.close()
                }
            }
        }
    }

    private fun buildBenchmarkNotes(
        peakPssMb: Double,
        batteryTempC: Double,
        storageReadBytes: Long,
        metrics: BenchmarkGenerationMetrics,
        thermal: ThermalSnapshot,
        mtpEnabled: Boolean = false,
        mtpDraftMax: Int = 3,
    ): String = buildList {
        add("单次短测，非正式对比数据；正式结果需按 docs/benchmark.md 做 10 轮。")
        add(if (mtpEnabled) "MTP 投机解码：已开启（草稿长度 $mtpDraftMax）。" else "MTP 投机解码：未开启。")
        if (peakPssMb < 0.0) add("PSS 采样不可用，peakPssMb 记为 -1。")
        if (batteryTempC < 0.0) add("电池温度不可用，batteryTempC 记为 -1。")
        if (storageReadBytes < 0L) add("/proc/self/io read_bytes 不可用，storageReadBytes 记为 -1。")
        when {
            thermal.highestStatus < 0 ->
                add("热状态采样不可用，thermalStatus 记为 UNKNOWN、throttledMs 记为 -1。")
            thermal.throttledMs < 0L ->
                add("热状态采样不完整，无法确认全程 NONE，throttledMs 记为 -1。")
            thermal.hadInvalidSample ->
                add("热状态采样存在缺口，throttledMs 仅累计已采到的时间区间。")
        }
        if (metrics.outputTokens < 2) {
            add("输出不足 2 token，decodeTokensPerSecond 记为 null。")
        }
    }.joinToString(" ")

    private fun currentPssMb(): Double? = try {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        info.totalPss / 1024.0
    } catch (_: Throwable) {
        null
    }

    private fun procReadBytes(): Long = try {
        File("/proc/self/io").readLines().firstOrNull { it.startsWith("read_bytes:") }
            ?.substringAfter(':')?.trim()?.toLongOrNull() ?: -1L
    } catch (_: Throwable) {
        -1L
    }

    private fun utcNow(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    private companion object {
        const val PSS_SAMPLE_INTERVAL_MS = 250L
        const val ENV_SAMPLE_INTERVAL_MS = 1_000L
    }
}
