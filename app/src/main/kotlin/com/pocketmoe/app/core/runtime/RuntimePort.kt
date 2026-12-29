package com.pocketmoe.app.core.runtime

import com.pocketmoe.app.core.model.ModelDescriptor
import kotlinx.coroutines.flow.Flow

enum class RuntimeBackend(
    val displayName: String,
    val nativeId: Int?,
) {
    CPU("CPU · llama.cpp", 0),
    HEXAGON("Hexagon NPU · HTP0", 1),
    OPENCL("Adreno GPU · OpenCL", 2),
    VULKAN("Vulkan", null),
}

enum class BackendPreference {
    AUTO,
    HEXAGON,
    OPENCL,
    CPU;

    fun candidates(): List<RuntimeBackend> = when (this) {
        AUTO -> listOf(RuntimeBackend.HEXAGON, RuntimeBackend.OPENCL, RuntimeBackend.CPU)
        HEXAGON -> listOf(RuntimeBackend.HEXAGON)
        OPENCL -> listOf(RuntimeBackend.OPENCL)
        CPU -> listOf(RuntimeBackend.CPU)
    }
}

data class RuntimeCapability(
    val backend: RuntimeBackend,
    val available: Boolean,
    val detail: String = "",
)

data class LoadConfig(
    val contextSize: Int,
    val threads: Int,
    val batchSize: Int = 512,
    val maxParallel: Int = 1,
    val backendPreference: BackendPreference = BackendPreference.AUTO,
    val mmProjPath: String? = null,
    val promptCachePath: String? = null,
    val excludeBackends: Set<RuntimeBackend> = emptySet(),
    /** Enable experimental MTP speculative decoding when the model has nextn layers. */
    val mtpEnabled: Boolean = false,
    /** Max draft tokens per MTP round, clamped to 1..3 by the native layer. */
    val mtpDraftMax: Int = 3,
    /** KV Cache quantization mode: auto / f16 / q8_0 / q4_0 (see [KvCacheMode]). */
    val kvCacheMode: String = KvCacheMode.AUTO.key,
    /** Reuse the KV prefix in memory and load/save per-conversation prompt cache files. */
    val prefixCacheEnabled: Boolean = true,
)

/** One packed RGB888 image (3 bytes per pixel, row-major) to send with a prompt. */
data class ImageInput(
    val rgb: ByteArray,
    val width: Int,
    val height: Int,
)

data class GenerateRequest(
    val prompt: String,
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val imageRgb: ByteArray? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val repeatPenalty: Float = 1.1f,
    val minP: Float = 0.05f,
    /** Multi-image input; when non-empty it takes precedence over [imageRgb]. */
    val images: List<ImageInput> = emptyList(),
)

data class PromptMessage(
    val role: String,
    val content: String,
)

data class GenerationStats(
    val promptTokens: Int,
    val generatedTokens: Int,
    val ttftMs: Long,
    val decodeMs: Long,
) {
    val tokensPerSecond: Double
        get() = if (decodeMs <= 0L) 0.0 else generatedTokens * 1000.0 / decodeMs
}

sealed interface GenerationEvent {
    data class Token(val text: String) : GenerationEvent
    data class Finished(val stats: GenerationStats) : GenerationEvent
    data class Cancelled(val stats: GenerationStats) : GenerationEvent
    data class Error(val message: String) : GenerationEvent
}

data class SessionInfo(
    val modelName: String,
    val backend: RuntimeBackend,
    val contextSize: Int,
    val threads: Int,
)

/**
 * The only boundary the business layer is allowed to depend on.
 * No caller outside this package should touch JNI directly.
 */
interface RuntimePort {
    val id: String
    val displayName: String

    fun capability(): RuntimeCapability

    fun capabilities(): List<RuntimeCapability> = listOf(capability())

    suspend fun load(model: ModelDescriptor, config: LoadConfig): RuntimeSession
}

interface RuntimeSession : AutoCloseable {
    val info: SessionInfo

    fun formatPrompt(messages: List<PromptMessage>, addAssistant: Boolean = true): String

    fun generate(request: GenerateRequest): Flow<GenerationEvent>

    /** Token count for a formatted prompt; negative means unavailable. */
    fun countTokens(text: String): Int = -1

    /** MTP speculative-decoding counters of the loaded engine; null when unsupported or not loaded. */
    fun mtpStats(): String? = null

    /** Drops the vision projector while keeping the loaded text session. */
    fun dropVisionProjector() {}

    suspend fun cancel()

    override fun close()
}

class RuntimeUnavailableException(message: String) : Exception(message)
