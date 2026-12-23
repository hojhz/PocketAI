package com.pocketmoe.app.core.tts

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ZipVoiceLoadResult(
    val loadMs: Long,
    val sampleRate: Int,
    val threads: Int,
)

data class ZipVoiceSynthesisRequest(
    val text: String,
    val referenceAudioPath: String,
    val referenceText: String,
    val speed: Float = 1.0f,
    val numSteps: Int = 4,
)

data class ZipVoiceAudioResult(
    val samples: FloatArray,
    val sampleRate: Int,
    val loadMs: Long,
    val synthMs: Long,
    val stopped: Boolean,
) {
    val durationMs: Long
        get() = if (sampleRate > 0) samples.size * 1000L / sampleRate else 0L

    val realTimeFactor: Float
        get() = if (durationMs > 0) synthMs.toFloat() / durationMs.toFloat() else 0f
}

/**
 * Owns one sherpa-onnx ZipVoice engine. OfflineTts is not thread-safe, so load,
 * synthesis and release are serialized behind one lock.
 */
class ZipVoiceTtsRuntime {
    private val lock = ReentrantLock()
    private val stopRequested = AtomicBoolean(false)
    private var engine: OfflineTts? = null
    private var loadedModelId: String? = null
    private var loadedThreads: Int? = null
    private var loadedInMs: Long = 0L

    val isLoaded: Boolean
        get() = lock.withLock { engine != null }

    fun requestStop() {
        stopRequested.set(true)
    }

    suspend fun load(model: ZipVoiceModelDescriptor, threads: Int = 2): ZipVoiceLoadResult {
        stopRequested.set(false)
        return withContext(Dispatchers.IO) {
            lock.withLock {
                val effectiveThreads = threads.coerceIn(1, 4)
                engine?.let {
                    if (loadedModelId == model.id && loadedThreads == effectiveThreads) {
                        return@withLock ZipVoiceLoadResult(
                            loadedInMs,
                            it.sampleRate(),
                            effectiveThreads,
                        )
                    }
                    releaseLocked()
                }
                val started = System.nanoTime()
                requireReadable(model.encoderPath, "encoder.onnx")
                requireReadable(model.decoderPath, "decoder.onnx")
                requireReadable(model.vocoderPath, "vocos_24khz.onnx")
                requireReadable(model.tokensPath, "tokens.txt")
                requireReadable(model.lexiconPath, "lexicon.txt")

                val zipvoice = OfflineTtsZipVoiceModelConfig().apply {
                    tokens = model.tokensPath
                    encoder = model.encoderPath
                    decoder = model.decoderPath
                    vocoder = model.vocoderPath
                    lexicon = model.lexiconPath
                    featScale = 0.1f
                    tShift = 0.5f
                    targetRms = 0.1f
                    guidanceScale = 1.0f
                }
                val modelConfig = OfflineTtsModelConfig().apply {
                    this.zipvoice = zipvoice
                    numThreads = effectiveThreads
                    debug = false
                    provider = "cpu"
                }
                val config = OfflineTtsConfig().apply {
                    this.model = modelConfig
                    maxNumSentences = 1
                    silenceScale = 0.2f
                }
                try {
                    val created = OfflineTts(null, config)
                    engine = created
                    loadedModelId = model.id
                    loadedThreads = effectiveThreads
                    loadedInMs = (System.nanoTime() - started) / 1_000_000
                    ZipVoiceLoadResult(
                        loadMs = loadedInMs,
                        sampleRate = created.sampleRate(),
                        threads = effectiveThreads,
                    )
                } catch (t: Throwable) {
                    releaseLocked()
                    throw IllegalStateException("ZipVoice 模型加载失败：${t.message ?: t.javaClass.simpleName}", t)
                }
            }
        }
    }

    suspend fun synthesize(
        request: ZipVoiceSynthesisRequest,
        onProgress: (generatedSamples: Int) -> Unit = {},
    ): ZipVoiceAudioResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = engine ?: throw IllegalStateException("ZipVoice 尚未加载")
            if (request.text.isBlank()) throw IllegalArgumentException("请输入要合成的文本")
            if (request.referenceText.isBlank()) {
                throw IllegalArgumentException("请填写参考音频对应的原文")
            }
            val reference = PcmWav.read(File(request.referenceAudioPath))
            val generation = GenerationConfig().apply {
                referenceAudio = reference.samples
                referenceSampleRate = reference.sampleRate
                referenceText = request.referenceText.trim()
                speed = request.speed.coerceIn(0.7f, 1.3f)
                numSteps = request.numSteps.coerceIn(2, 16)
                extra = mapOf("min_char_in_sentence" to "10")
            }
            var generatedSamples = 0
            val callback: (FloatArray) -> Int = { chunk ->
                generatedSamples += chunk.size
                onProgress(generatedSamples)
                if (stopRequested.get()) 0 else 1
            }
            val started = System.nanoTime()
            try {
                val audio = current.generateWithConfigAndCallback(request.text.trim(), generation, callback)
                val stopped = stopRequested.get()
                val samples = if (stopped) FloatArray(0) else audio.samples.copyOf()
                ZipVoiceAudioResult(
                    samples = samples,
                    sampleRate = audio.sampleRate,
                    loadMs = loadedInMs,
                    synthMs = (System.nanoTime() - started) / 1_000_000,
                    stopped = stopped,
                )
            } catch (t: Throwable) {
                releaseLocked()
                throw IllegalStateException("ZipVoice 合成失败：${t.message ?: t.javaClass.simpleName}", t)
            }
        }
    }

    suspend fun close() = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock { releaseLocked() }
    }

    private fun releaseLocked() {
        try {
            engine?.release()
        } catch (_: Throwable) {
            // Native release must not keep the hosting process from leaving the page.
        } finally {
            engine = null
            loadedModelId = null
            loadedThreads = null
            loadedInMs = 0L
        }
    }

    private fun requireReadable(path: String, label: String) {
        val file = File(path)
        if (!file.isFile || file.length() == 0L) {
            throw IllegalStateException("ZipVoice 文件缺失：$label（$path）")
        }
    }
}
