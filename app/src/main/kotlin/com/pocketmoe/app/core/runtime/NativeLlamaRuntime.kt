package com.pocketmoe.app.core.runtime

import android.util.Log
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.nativebridge.LlamaJni
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock

/**
 * llama.cpp backend bridge. Auto mode tries Hexagon NPU first, then Adreno
 * OpenCL, and finally CPU. Manual choices fail explicitly instead of silently
 * switching backends.
 */
class NativeLlamaRuntime : RuntimePort {
    override val id: String = "llama.cpp"
    override val displayName: String = "llama.cpp"

    override fun capability(): RuntimeCapability =
        if (LlamaJni.isLoaded) {
            RuntimeCapability(RuntimeBackend.CPU, true, "libpocketmoe_llama.so 已加载")
        } else {
            RuntimeCapability(RuntimeBackend.CPU, false, "libpocketmoe_llama.so 未加载")
        }

    override fun capabilities(): List<RuntimeCapability> {
        if (!LlamaJni.isLoaded) return listOf(capability())
        return listOf(RuntimeBackend.HEXAGON, RuntimeBackend.OPENCL, RuntimeBackend.CPU)
            .map { backend ->
                val nativeId = backend.nativeId
                val probe = nativeId?.let { id ->
                    runCatching { LlamaJni.nativeIsBackendAvailable(id) }
                }
                val available = probe?.getOrDefault(false) == true
                val probeError = if (probe?.isSuccess == true && !available) {
                    runCatching { LlamaJni.nativeLastError() }.getOrDefault("").trim()
                } else {
                    ""
                }
                RuntimeCapability(
                    backend = backend,
                    available = available,
                    detail = when {
                        available -> "运行时已检测到可用设备"
                        backend == RuntimeBackend.CPU -> "原生库未注册 CPU 后端"
                        probeError.isNotBlank() -> probeError
                        else -> "当前设备或安装包未提供此后端"
                    },
                )
            }
    }

    override suspend fun load(model: ModelDescriptor, config: LoadConfig): RuntimeSession {
        if (!LlamaJni.isLoaded) {
            throw RuntimeUnavailableException("原生推理库未加载：请先用含 llama.cpp 子模块的工程构建 APK。")
        }

        val failures = mutableListOf<String>()
        for (backend in config.backendPreference.candidates()) {
            if (backend in config.excludeBackends) continue
            val nativeId = backend.nativeId ?: continue
            val available = withContext(Dispatchers.IO + NonCancellable) {
                runCatching { LlamaJni.nativeIsBackendAvailable(nativeId) }.getOrDefault(false)
            }
            if (!available) {
                failures += "${backend.displayName}: 后端不可用"
                continue
            }

            // llama_model_load_from_file cannot be interrupted safely. Complete
            // the native call as one ownership handoff, then check cancellation
            // and free the handle if the caller went away.
            val handle = withContext(Dispatchers.IO + NonCancellable) {
                LlamaJni.nativeLoadModel(
                    model.filePath,
                    config.contextSize,
                    config.threads,
                    config.batchSize,
                    nativeId,
                    config.mtpEnabled,
                    config.mtpDraftMax,
                    KvCacheMode.fromKey(config.kvCacheMode).nativeCode,
                    config.prefixCacheEnabled,
                )
            }
            if (handle != 0L) {
                if (!config.mmProjPath.isNullOrBlank()) {
                    val attached = withContext(Dispatchers.IO + NonCancellable) {
                        LlamaJni.nativeSetMmproj(handle, config.mmProjPath, config.threads)
                    }
                    if (!attached) {
                        val error = withContext(Dispatchers.IO + NonCancellable) {
                            LlamaJni.nativeLastError().ifBlank { "多模态投影加载失败" }
                        }
                        withContext(Dispatchers.IO + NonCancellable) {
                            LlamaJni.nativeFree(handle)
                        }
                        failures += "${backend.displayName}: $error"
                        Log.w(TAG, "Backend ${backend.displayName} failed to attach mmproj: $error")
                        continue
                    }
                }
                try {
                    currentCoroutineContext().ensureActive()
                } catch (cancelled: CancellationException) {
                    withContext(Dispatchers.IO + NonCancellable) {
                        LlamaJni.nativeFree(handle)
                    }
                    throw cancelled
                }
                if (!config.promptCachePath.isNullOrBlank()) {
                    val cacheRestored = withContext(Dispatchers.IO) {
                        runCatching {
                            LlamaJni.nativeSetPromptCachePath(handle, config.promptCachePath)
                        }.getOrDefault(false)
                    }
                    Log.i(TAG, "Prompt cache ${if (cacheRestored) "hit" else "miss"} for ${model.displayName}")
                }
                Log.i(TAG, "Loaded ${model.displayName} with ${backend.displayName}")
                Log.i(TAG, "Load config: ctx=${config.contextSize} threads=${config.threads} batch=${config.batchSize} backend=${backend.displayName}")
                return NativeLlamaSession(handle, model, config, backend)
            }

            val error = withContext(Dispatchers.IO + NonCancellable) {
                LlamaJni.nativeLastError().ifBlank { "unknown native load error" }
            }
            failures += "${backend.displayName}: $error"
            Log.w(TAG, "Backend ${backend.displayName} failed to load: $error")
        }
        throw RuntimeUnavailableException(
            failures.joinToString("；").ifBlank { "没有可用的推理后端" },
        )
    }

    private companion object {
        const val TAG = "PocketMoE-Runtime"
    }
}

private class NativeLlamaSession(
    private val handle: Long,
    model: ModelDescriptor,
    config: LoadConfig,
    backend: RuntimeBackend,
) : RuntimeSession {
    override val info = SessionInfo(
        modelName = model.displayName,
        backend = backend,
        contextSize = config.contextSize,
        threads = config.threads,
    )

    private val closed = AtomicBoolean(false)
    private val jniLock = ReentrantLock()
    private var freed = false

    override fun formatPrompt(messages: List<PromptMessage>, addAssistant: Boolean): String =
        jniLock.withLock {
            checkOpen()
            val roles = messages.map { it.role }.toTypedArray()
            val contents = messages.map { it.content }.toTypedArray()
            LlamaJni.nativeApplyChatTemplate(handle, roles, contents, addAssistant)
                ?: throw IllegalStateException(
                    LlamaJni.nativeLastError().ifBlank { "该模型没有可用的聊天模板" },
                )
        }

    override fun generate(request: GenerateRequest): Flow<GenerationEvent> = flow {
        if (closed.get()) {
            emit(GenerationEvent.Error("会话已关闭"))
            return@flow
        }

        val started = System.nanoTime()
        val promptTokens = jniLock.withLock {
            if (closed.get()) {
                -1
            } else if (request.images.isNotEmpty()) {
                val images = request.images
                val rgbs = Array(images.size) { images[it].rgb }
                val widths = IntArray(images.size) { images[it].width }
                val heights = IntArray(images.size) { images[it].height }
                LlamaJni.nativeStartPromptWithImages(
                    handle,
                    request.prompt,
                    rgbs,
                    widths,
                    heights,
                    request.temperature,
                    request.topP,
                    request.repeatPenalty,
                    request.minP,
                )
            } else if (request.imageRgb != null) {
                LlamaJni.nativeStartPromptWithImage(
                    handle,
                    request.prompt,
                    request.imageRgb,
                    request.imageWidth,
                    request.imageHeight,
                    request.temperature,
                    request.topP,
                    request.repeatPenalty,
                    request.minP,
                )
            } else {
                LlamaJni.nativeStartPrompt(
                    handle,
                    request.prompt,
                    request.temperature,
                    request.topP,
                    request.repeatPenalty,
                    request.minP,
                )
            }
        }
        if (promptTokens < 0) {
            if (promptTokens == -5 && !closed.get()) {
                emit(
                    GenerationEvent.Cancelled(
                        GenerationStats(
                            promptTokens = 0,
                            generatedTokens = 0,
                            ttftMs = (System.nanoTime() - started) / 1_000_000,
                            decodeMs = 0,
                        ),
                    ),
                )
                return@flow
            }
            val message = if (closed.get()) "会话已停止" else LlamaJni.nativeLastError().ifBlank { "prompt 处理失败" }
            if (!closed.get()) emit(GenerationEvent.Error(message))
            return@flow
        }

        var produced = 0
        var firstTokenAt = 0L
        val decoder = IncrementalUtf8Decoder()
        var outcome = 1
        var terminalError = ""
        try {
            while (produced < request.maxTokens) {
                val status = IntArray(1)
                val bytes = jniLock.withLock {
                    if (closed.get()) {
                        status[0] = 2
                        null
                    } else {
                        LlamaJni.nativeNextToken(handle, status)
                    }
                }
                outcome = status[0]
                if (outcome == 3) {
                    terminalError = jniLock.withLock {
                        if (closed.get()) "" else LlamaJni.nativeLastError()
                    }
                }
                if (outcome != 0 || bytes == null) break
                if (produced == 0) firstTokenAt = System.nanoTime()
                val piece = decoder.decode(bytes, endOfInput = false)
                produced += 1
                if (piece.isNotEmpty()) emit(GenerationEvent.Token(piece))
            }
            val tail = decoder.decode(ByteArray(0), endOfInput = true)
            if (tail.isNotEmpty()) emit(GenerationEvent.Token(tail))
        } catch (cancelled: CancellationException) {
            LlamaJni.nativeCancel(handle)
            throw cancelled
        }
        val ended = System.nanoTime()
        val firstAt = if (firstTokenAt == 0L) ended else firstTokenAt
        val stats = GenerationStats(
            promptTokens = promptTokens,
            generatedTokens = produced,
            ttftMs = (firstAt - started) / 1_000_000,
            decodeMs = (ended - firstAt) / 1_000_000,
        )
        Log.i(
            "PocketMoE-Runtime",
            "Generate done: prompt=${stats.promptTokens} generated=${stats.generatedTokens} " +
                "ttftMs=${stats.ttftMs} decodeMs=${stats.decodeMs} " +
                "tokPerSec=%.2f backend=${info.backend.displayName}".format(stats.tokensPerSecond),
        )
        when (outcome) {
            0, 1 -> emit(GenerationEvent.Finished(stats))
            2, 4 -> if (!closed.get()) emit(GenerationEvent.Cancelled(stats))
            else -> emit(
                GenerationEvent.Error(
                    terminalError.ifBlank { "生成 token 时发生原生错误" },
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun cancel() {
        if (!closed.get()) LlamaJni.nativeCancel(handle)
    }

    override fun countTokens(text: String): Int = jniLock.withLock {
        if (closed.get() || freed) -1 else LlamaJni.nativeCountTokens(handle, text)
    }

    override fun mtpStats(): String? = jniLock.withLock {
        if (closed.get() || freed) null else LlamaJni.nativeMtpStats(handle)
    }

    override fun dropVisionProjector() {
        jniLock.withLock {
            if (!closed.get() && !freed) LlamaJni.nativeClearMmproj(handle)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            LlamaJni.nativeCancel(handle)
            jniLock.withLock {
                if (!freed) {
                    freed = true
                    runCatching { LlamaJni.nativeSavePromptCache(handle) }
                    LlamaJni.nativeFree(handle)
                }
            }
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw IllegalStateException("会话已关闭")
    }
}

private class IncrementalUtf8Decoder {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)

    fun decode(bytes: ByteArray, endOfInput: Boolean): String {
        val input = ByteBuffer.allocate(pending.size + bytes.size)
            .put(pending)
            .put(bytes)
        input.flip()
        val output = CharBuffer.allocate(input.remaining() + 4)
        decoder.decode(input, output, endOfInput)
        pending = ByteArray(input.remaining()).also { input.get(it) }
        if (endOfInput) {
            val flush = CharBuffer.allocate(8)
            decoder.flush(flush)
            flush.flip()
            output.put(flush)
        }
        output.flip()
        return output.toString()
    }
}
