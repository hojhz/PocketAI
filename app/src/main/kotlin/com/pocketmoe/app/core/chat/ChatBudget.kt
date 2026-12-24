package com.pocketmoe.app.core.chat

import com.pocketmoe.app.core.data.ChatMessage
import com.pocketmoe.app.core.device.MemoryPressureLevel

data class PromptTrimResult(
    val history: List<ChatMessage>,
    val dropped: Int,
)

/** Pure context-budget, stop-string and memory-pressure helpers for chat. */
object ChatBudget {
    const val MIN_PROMPT_BUDGET = 256
    const val MIN_PRESSURE_CONTEXT = 1024
    const val IMAGE_TOKEN_RESERVE = 1024

    fun outputReserve(maxTokens: Int, hasImage: Boolean): Int =
        minOf(maxTokens, 512).coerceAtLeast(128) + if (hasImage) IMAGE_TOKEN_RESERVE else 0

    fun promptBudget(contextSize: Int, maxTokens: Int, hasImage: Boolean): Int =
        (contextSize - outputReserve(maxTokens, hasImage)).coerceAtLeast(MIN_PROMPT_BUDGET)

    /** Context budget when several images share one turn (each reserves image tokens). */
    fun promptBudgetForImages(contextSize: Int, maxTokens: Int, imageCount: Int): Int {
        val reserve = minOf(maxTokens, 512).coerceAtLeast(128) + IMAGE_TOKEN_RESERVE * imageCount.coerceAtLeast(0)
        return (contextSize - reserve).coerceAtLeast(MIN_PROMPT_BUDGET)
    }

    /**
     * Images allowed per message by device RAM: 2-4 on large phones, 1 on
     * small-memory devices (mirrors DeviceGovernor's 12GB/16GB tiers).
     */
    fun maxChatImages(totalRamBytes: Long): Int = when {
        totalRamBytes >= 16L * 1024 * 1024 * 1024 -> 4
        totalRamBytes >= 12L * 1024 * 1024 * 1024 -> 2
        else -> 1
    }

    fun trimHistory(
        history: List<ChatMessage>,
        budget: Int,
        tokenCount: (List<ChatMessage>) -> Int,
    ): PromptTrimResult {
        var current = history
        var dropped = 0
        var tokens = tokenCount(current)
        while (tokens > budget && current.size > 1) {
            val lastUserIndex = current.indexOfLast { it.role == ChatMessage.USER }
            if (lastUserIndex <= 0) break
            val dropCount = if (
                current.first().role == ChatMessage.USER &&
                current.getOrNull(1)?.role == ChatMessage.ASSISTANT
            ) {
                2
            } else {
                1
            }
            val safeDrop = minOf(dropCount, lastUserIndex)
            current = current.drop(safeDrop)
            dropped += safeDrop
            tokens = tokenCount(current)
        }
        return PromptTrimResult(current, dropped)
    }

    fun findStopIndex(text: String, stops: List<String>): Int? = stops
        .asSequence()
        .filter { it.isNotEmpty() }
        .map { text.indexOf(it) }
        .filter { it >= 0 }
        .minOrNull()

    fun restorePressureCap(
        currentCap: Int,
        baseContextSize: Int,
        level: MemoryPressureLevel,
    ): Int = when (level) {
        MemoryPressureLevel.NORMAL -> {
            if (currentCap >= baseContextSize) {
                currentCap
            } else {
                val restored = if (currentCap == Int.MAX_VALUE) {
                    baseContextSize
                } else {
                    (currentCap.toLong() * 2L)
                        .coerceAtMost(baseContextSize.toLong())
                        .toInt()
                        .coerceAtLeast(MIN_PRESSURE_CONTEXT)
                }
                minOf(baseContextSize, restored)
            }
        }
        MemoryPressureLevel.MODERATE -> minOf(
            currentCap,
            maxOf(MIN_PRESSURE_CONTEXT, if (currentCap == Int.MAX_VALUE) baseContextSize / 2 else currentCap),
        )
        MemoryPressureLevel.CRITICAL -> minOf(currentCap, MIN_PRESSURE_CONTEXT)
    }
}
