package com.pocketmoe.app.core.runtime

import com.pocketmoe.app.core.data.SettingsStore

/** Immutable per-turn sampling and prompt configuration snapshot. */
data class GenerationConfig(
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.1f,
    val minP: Float = 0.05f,
    val stopStrings: List<String> = emptyList(),
    val systemPrompt: String = "",
) {
    fun toRequest(
        prompt: String,
        imageRgb: ByteArray? = null,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
        images: List<ImageInput> = emptyList(),
    ): GenerateRequest = GenerateRequest(
        prompt = prompt,
        maxTokens = maxTokens,
        temperature = temperature,
        topP = topP,
        imageRgb = imageRgb,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        repeatPenalty = repeatPenalty,
        minP = minP,
        images = images,
    )

    companion object {
        fun from(settings: SettingsStore): GenerationConfig = GenerationConfig(
            maxTokens = settings.maxTokens,
            temperature = settings.temperature,
            topP = settings.topP,
            repeatPenalty = settings.repeatPenalty,
            minP = settings.minP,
            stopStrings = settings.stopStrings
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() },
            systemPrompt = settings.systemPrompt,
        )
    }
}
