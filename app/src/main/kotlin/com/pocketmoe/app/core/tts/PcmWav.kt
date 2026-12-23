package com.pocketmoe.app.core.tts

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.math.roundToInt

data class WavAudio(
    val samples: FloatArray,
    val sampleRate: Int,
) {
    val durationMs: Long
        get() = if (sampleRate > 0) samples.size * 1000L / sampleRate else 0L
}

object PcmWav {
    private const val MAX_REFERENCE_BYTES = 32L * 1024 * 1024
    private const val MAX_REFERENCE_SECONDS = 60

    fun read(file: File): WavAudio {
        if (!file.isFile) throw IOException("参考音频不存在：${file.absolutePath}")
        if (file.length() > MAX_REFERENCE_BYTES) {
            throw IOException("参考音频过大，最大支持 32 MB")
        }
        return read(file.readBytes())
    }

    fun read(bytes: ByteArray): WavAudio {
        if (bytes.size < 12 || ascii(bytes, 0, 4) != "RIFF" || ascii(bytes, 8, 4) != "WAVE") {
            throw IOException("参考音频必须是 RIFF/WAVE 文件")
        }
        var pos = 12
        var format: Int? = null
        var channels: Int? = null
        var sampleRate: Int? = null
        var bitsPerSample: Int? = null
        var dataOffset = -1
        var dataSize = -1
        while (pos + 8 <= bytes.size) {
            val chunkId = ascii(bytes, pos, 4)
            val chunkSize = int32(bytes, pos + 4)
            val body = pos + 8
            if (chunkSize < 0 || body + chunkSize > bytes.size) {
                throw IOException("WAV 分块长度无效")
            }
            when (chunkId) {
                "fmt " -> {
                    if (chunkSize < 16) throw IOException("WAV fmt 分块过短")
                    format = uint16(bytes, body)
                    channels = uint16(bytes, body + 2)
                    sampleRate = int32(bytes, body + 4)
                    bitsPerSample = uint16(bytes, body + 14)
                }
                "data" -> {
                    dataOffset = body
                    dataSize = chunkSize
                }
            }
            pos = body + chunkSize + (chunkSize and 1)
        }
        if (format != 1 || channels != 1 || bitsPerSample != 16) {
            throw IOException("参考音频必须是单声道 16-bit PCM WAV")
        }
        val rate = sampleRate ?: throw IOException("WAV 缺少采样率")
        if (rate !in 8_000..96_000) throw IOException("WAV 采样率超出范围：$rate")
        if (dataOffset < 0 || dataSize < 0 || dataSize % 2 != 0) {
            throw IOException("WAV 缺少有效的音频数据")
        }
        val frameCount = dataSize / 2
        if (frameCount == 0) throw IOException("参考音频为空")
        if (frameCount.toLong() > rate.toLong() * MAX_REFERENCE_SECONDS) {
            throw IOException("参考音频不能超过 $MAX_REFERENCE_SECONDS 秒")
        }
        val samples = FloatArray(frameCount)
        for (i in samples.indices) {
            val pcm = int16(bytes, dataOffset + i * 2)
            samples[i] = pcm / 32768.0f
        }
        return WavAudio(samples = samples, sampleRate = rate)
    }

    fun write(file: File, samples: FloatArray, sampleRate: Int) {
        BufferedOutputStream(FileOutputStream(file)).use { output ->
            write(output, samples, sampleRate)
        }
    }

    fun write(output: OutputStream, samples: FloatArray, sampleRate: Int) {
        if (sampleRate !in 8_000..96_000) throw IOException("无效采样率：$sampleRate")
        val dataBytes = samples.size.toLong() * 2L
        if (dataBytes > 0xFFFF_FFF0L) throw IOException("音频过长，无法导出为 WAV")
        val header = ByteArray(44)
        writeAscii(header, 0, "RIFF")
        putInt32(header, 4, (36L + dataBytes).toInt())
        writeAscii(header, 8, "WAVE")
        writeAscii(header, 12, "fmt ")
        putInt32(header, 16, 16)
        putInt16(header, 20, 1)
        putInt16(header, 22, 1)
        putInt32(header, 24, sampleRate)
        putInt32(header, 28, sampleRate * 2)
        putInt16(header, 32, 2)
        putInt16(header, 34, 16)
        writeAscii(header, 36, "data")
        putInt32(header, 40, dataBytes.toInt())
        output.write(header)

        val buffer = ByteArray(16 * 1024)
        var bufferPos = 0
        for (sample in samples) {
            val value = ((sample.coerceIn(-1f, 1f) * 32767f).roundToInt())
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer[bufferPos++] = (value and 0xFF).toByte()
            buffer[bufferPos++] = ((value ushr 8) and 0xFF).toByte()
            if (bufferPos == buffer.size) {
                output.write(buffer)
                bufferPos = 0
            }
        }
        if (bufferPos > 0) output.write(buffer, 0, bufferPos)
        output.flush()
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)

    private fun uint16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun int16(bytes: ByteArray, offset: Int): Int {
        val raw = uint16(bytes, offset)
        return if (raw and 0x8000 != 0) raw - 0x10000 else raw
    }

    private fun int32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun putInt32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun putInt16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeAscii(bytes: ByteArray, offset: Int, value: String) {
        value.toByteArray(Charsets.US_ASCII).copyInto(bytes, offset)
    }
}
