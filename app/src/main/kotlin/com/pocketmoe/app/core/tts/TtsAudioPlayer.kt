package com.pocketmoe.app.core.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.roundToInt

enum class TtsPlaybackOutcome {
    COMPLETED,
    STOPPED,
    ERROR,
}

data class TtsPlaybackInfo(
    val durationMs: Long,
    val sampleRate: Int,
    val frameCount: Int,
)

/**
 * Plays a generated mono FloatArray without writing an intermediate file.
 * Static AudioTrack keeps the decoded PCM in one buffer; the returned sample
 * rate is always used so models other than 24 kHz also play correctly.
 */
class TtsAudioPlayer(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var audioTrack: AudioTrack? = null
    private var monitorThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null
    private var activeOutcomeCallback: ((TtsPlaybackOutcome) -> Unit)? = null
    private var generation = 0L

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (
            change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        ) {
            cancelActive(notifyOutcome = TtsPlaybackOutcome.STOPPED)
        }
    }

    val isPlaying: Boolean
        get() = synchronized(lock) {
            val track = audioTrack ?: return false
            try {
                track.playState == AudioTrack.PLAYSTATE_PLAYING
            } catch (_: Throwable) {
                false
            }
        }

    fun play(
        samples: FloatArray,
        sampleRate: Int,
        onOutcome: (TtsPlaybackOutcome) -> Unit = {},
    ): TtsPlaybackInfo {
        if (samples.isEmpty()) throw IOException("没有可播放的音频")
        if (sampleRate !in 8_000..96_000) throw IOException("不支持的采样率：$sampleRate")
        if (samples.size.toLong() > sampleRate.toLong() * MAX_DURATION_SECONDS) {
            throw IOException("音频过长，超过 $MAX_DURATION_SECONDS 秒")
        }

        cancelActive(notifyOutcome = null)
        val pcm = ShortArray(samples.size) { index ->
            (samples[index].coerceIn(-1f, 1f) * 32767f)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val request = audioFocusRequest(attributes)
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw IOException("无法获取音频焦点，请稍后重试")
        }

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * Short.SIZE_BYTES)
                .build()
        } catch (t: Throwable) {
            audioManager.abandonAudioFocusRequest(request)
            throw IOException("无法创建音频播放器：${t.message ?: t.javaClass.simpleName}", t)
        }
        var activeGeneration: Long? = null
        try {
            var written = 0
            while (written < pcm.size) {
                val count = track.write(pcm, written, pcm.size - written, AudioTrack.WRITE_BLOCKING)
                if (count <= 0) throw IOException("音频播放器写入失败：$count")
                written += count
            }
            val currentGeneration = synchronized(lock) {
                generation += 1
                audioTrack = track
                focusRequest = request
                activeOutcomeCallback = onOutcome
                generation
            }.also { activeGeneration = it }
            track.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(track: AudioTrack) {
                        finish(currentGeneration, TtsPlaybackOutcome.COMPLETED, onOutcome)
                    }

                    override fun onPeriodicNotification(track: AudioTrack) = Unit
                },
                mainHandler,
            )
            track.setNotificationMarkerPosition(pcm.size)
            track.play()
            startMonitor(track, currentGeneration, onOutcome)
        } catch (t: Throwable) {
            synchronized(lock) {
                if (activeGeneration != null && generation == activeGeneration) {
                    generation += 1
                    audioTrack = null
                    focusRequest = null
                    activeOutcomeCallback = null
                    monitorThread = null
                }
            }
            try {
                track.release()
            } catch (_: Throwable) {
                // Best effort cleanup after a failed AudioTrack write.
            }
            audioManager.abandonAudioFocusRequest(request)
            throw if (t is IOException) t else {
                IOException("无法开始播放音频：${t.message ?: t.javaClass.simpleName}", t)
            }
        }

        return TtsPlaybackInfo(
            durationMs = samples.size * 1000L / sampleRate,
            sampleRate = sampleRate,
            frameCount = samples.size,
        )
    }

    fun stop() {
        cancelActive(notifyOutcome = null)
    }

    fun release() {
        cancelActive(notifyOutcome = null)
    }

    private fun startMonitor(
        track: AudioTrack,
        activeGeneration: Long,
        onOutcome: (TtsPlaybackOutcome) -> Unit,
    ) {
        val monitor = thread(
            start = true,
            isDaemon = true,
            name = "pocketmoe-tts-playback",
        ) {
            var outcome = TtsPlaybackOutcome.COMPLETED
            while (true) {
                val current = synchronized(lock) {
                    if (generation != activeGeneration || audioTrack !== track) return@thread
                    true
                }
                if (current) {
                    val finished = try {
                        val state = track.playState
                        val head = track.playbackHeadPosition
                        head >= track.bufferSizeInFrames ||
                            state == AudioTrack.PLAYSTATE_STOPPED ||
                            state == AudioTrack.PLAYSTATE_PAUSED
                    } catch (_: Throwable) {
                        outcome = TtsPlaybackOutcome.ERROR
                        true
                    }
                    if (finished) break
                }
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
            finish(activeGeneration, outcome, onOutcome)
        }
        synchronized(lock) {
            if (generation == activeGeneration && audioTrack === track) {
                monitorThread = monitor
            }
        }
    }

    private fun finish(
        activeGeneration: Long,
        outcome: TtsPlaybackOutcome,
        onOutcome: (TtsPlaybackOutcome) -> Unit,
    ) {
        val resources = synchronized(lock) {
            if (generation != activeGeneration) return
            generation += 1
            val resources = audioTrack to focusRequest
            audioTrack = null
            focusRequest = null
            activeOutcomeCallback = null
            monitorThread = null
            resources
        }
        releaseResources(resources.first, resources.second)
        mainHandler.post { onOutcome(outcome) }
    }

    private fun cancelActive(
        notifyOutcome: TtsPlaybackOutcome?,
    ) {
        val state = synchronized(lock) {
            generation += 1
            val state = Triple(audioTrack, focusRequest, activeOutcomeCallback)
            audioTrack = null
            focusRequest = null
            activeOutcomeCallback = null
            monitorThread = null
            state
        }
        releaseResources(state.first, state.second)
        if (notifyOutcome != null) {
            state.third?.let { callback ->
                mainHandler.post { callback(notifyOutcome) }
            }
        }
    }

    private fun releaseResources(track: AudioTrack?, request: AudioFocusRequest?) {
        if (track != null) {
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: Throwable) {
                // The track may already have completed or failed.
            }
            try {
                track.release()
            } catch (_: Throwable) {
                // Best effort native resource cleanup.
            }
        }
        if (request != null) {
            try {
                audioManager.abandonAudioFocusRequest(request)
            } catch (_: Throwable) {
                // Best effort audio focus cleanup.
            }
        }
    }

    private fun audioFocusRequest(attributes: AudioAttributes): AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

    private companion object {
        const val MAX_DURATION_SECONDS = 300L
    }
}
