package com.pocketmoe.app.core.device

import com.pocketmoe.app.core.model.DeviceProfile

/** A runtime configuration suggested by the device, per the 12GB resource strategy. */
data class RuntimePreset(
    val label: String,
    val contextTokens: Int,
    val threads: Int,
    val maxParallel: Int,
    val appBudgetBytes: Long,
)

data class MemoryBudget(
    val systemReserveBytes: Long,
    val appBudgetBytes: Long,
)

enum class MemoryPressureLevel { NORMAL, MODERATE, CRITICAL }

object DeviceGovernor {
    const val GIB: Long = 1L shl 30
    const val DEFAULT_CONTEXT_TOKENS = 4096
    const val MAX_CONTEXT_TOKENS = 8192

    /** Initial 12GB-class budgets; calibrate against real PSS / kernel memory / temperature later. */
    fun budgetFor(profile: DeviceProfile): MemoryBudget = when {
        profile.totalRamBytes >= 16 * GIB -> MemoryBudget(4 * GIB, 10 * GIB)
        profile.totalRamBytes >= 12 * GIB -> MemoryBudget((3.5 * GIB).toLong(), 7 * GIB)
        profile.totalRamBytes >= 8 * GIB -> MemoryBudget((2.5 * GIB).toLong(), 4 * GIB)
        else -> MemoryBudget((1.5 * GIB).toLong(), 2 * GIB)
    }

    fun presetFor(profile: DeviceProfile): RuntimePreset {
        val threads = (profile.cpuCores / 2).coerceIn(2, 6)
        return when {
            profile.totalRamBytes >= 16 * GIB ->
                RuntimePreset("16GB 标准档", 8192, threads.coerceAtMost(6), 1, 10 * GIB)
            profile.totalRamBytes >= 12 * GIB ->
                RuntimePreset("12GB 安全档", DEFAULT_CONTEXT_TOKENS, threads.coerceAtMost(4), 1, 7 * GIB)
            profile.totalRamBytes >= 8 * GIB ->
                RuntimePreset("8GB 省内存档", 2048, threads.coerceAtMost(3), 1, 4 * GIB)
            else ->
                RuntimePreset("低内存保护档", 1024, 2, 1, 2 * GIB)
        }
    }

    /** Stable ids for user-selectable resource tiers (persisted in settings). */
    val PRESET_TIERS = listOf("low", "8gb", "12gb", "16gb")

    fun tierFor(profile: DeviceProfile): String = when {
        profile.totalRamBytes >= 16 * GIB -> "16gb"
        profile.totalRamBytes >= 12 * GIB -> "12gb"
        profile.totalRamBytes >= 8 * GIB -> "8gb"
        else -> "low"
    }

    fun presetForTier(profile: DeviceProfile, tier: String): RuntimePreset {
        val threads = (profile.cpuCores / 2).coerceIn(2, 6)
        return when (tier) {
            "low" -> RuntimePreset("低内存保护档", 1024, 2, 1, 2 * GIB)
            "8gb" -> RuntimePreset("8GB 省内存档", 2048, threads.coerceAtMost(3), 1, 4 * GIB)
            "12gb" -> RuntimePreset("12GB 安全档", DEFAULT_CONTEXT_TOKENS, threads.coerceAtMost(4), 1, 7 * GIB)
            "16gb" -> RuntimePreset("16GB 标准档", 8192, threads.coerceAtMost(6), 1, 10 * GIB)
            else -> presetFor(profile)
        }
    }

    /** A 12GB device may only open 8192 after the 4096 baseline is confirmed stable. */
    fun canRaiseContext(profile: DeviceProfile, current: Int): Boolean =
        profile.totalRamBytes >= 12 * GIB && current < MAX_CONTEXT_TOKENS

    fun contextAfterPressure(current: Int, level: MemoryPressureLevel): Int = when (level) {
        MemoryPressureLevel.NORMAL -> current
        MemoryPressureLevel.MODERATE -> maxOf(1024, current / 2)
        MemoryPressureLevel.CRITICAL -> 0 // 0 means: unload the session now
    }

    fun classifyPressure(profile: DeviceProfile): MemoryPressureLevel {
        val ratio = if (profile.totalRamBytes <= 0) 0.0
        else profile.availableRamBytes.toDouble() / profile.totalRamBytes.toDouble()
        return when {
            profile.lowMemory || ratio < 0.10 -> MemoryPressureLevel.CRITICAL
            ratio < 0.20 -> MemoryPressureLevel.MODERATE
            else -> MemoryPressureLevel.NORMAL
        }
    }

    fun thermalAdvice(status: Int): String = when (status) {
        0 -> "正常"
        1 -> "轻度：维持当前配置"
        2 -> "中度：降低线程数、缩短上下文"
        3 -> "重度：暂停生成，释放会话"
        4, 5, 6 -> "危急：立即卸载会话"
        else -> "未知 ($status)"
    }

    /** Canonical PowerManager thermal status names used by benchmark reports. */
    fun thermalStatusName(status: Int): String = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN"
    }

    /**
     * Rough admission check before loading: model file + KV headroom must fit
     * inside the app budget, and free storage must cover a temporary copy.
     */
    fun modelFits(profile: DeviceProfile, modelBytes: Long): Boolean {
        val budget = budgetFor(profile)
        return modelBytes > 0 && modelBytes + 512L * 1024 * 1024 <= budget.appBudgetBytes &&
            modelBytes <= profile.freeStorageBytes
    }

    fun memoryAdvice(profile: DeviceProfile, modelBytes: Long = 0): String {
        if (profile.freeStorageBytes < modelBytes) return "存储不足：请先腾出至少 ${modelBytes / (1024 * 1024)}MB"
        if (profile.availableRamBytes < profile.totalRamBytes / 10) return "可用内存偏低：请先关闭后台应用再加载模型"
        if (modelBytes > 0 && !modelFits(profile, modelBytes)) return "该模型超出本机安全预算，请换更小的量化档位"
        return "可以加载"
    }
}
