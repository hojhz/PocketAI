package com.pocketmoe.app.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class PcmWavTest {
    @Test
    fun writesAndReadsMonoPcm16RoundTrip() {
        val samples = floatArrayOf(-1f, -0.5f, 0f, 0.5f, 1f)
        val bytes = writeBytes(samples, 24_000)

        val decoded = PcmWav.read(bytes)

        assertEquals(24_000, decoded.sampleRate)
        assertEquals(samples.size, decoded.samples.size)
        val tolerance = 2f / 32_768f
        for (index in samples.indices) {
            assertEquals(samples[index], decoded.samples[index], tolerance)
        }
        assertEquals(0L, decoded.durationMs)
    }

    @Test
    fun computesDurationFromDecodedSamples() {
        val decoded = PcmWav.read(writeBytes(FloatArray(24_000), 24_000))

        assertEquals(1_000L, decoded.durationMs)
    }

    @Test
    fun rejectsNonWaveBytes() {
        assertThrows(IOException::class.java) {
            PcmWav.read("not a wave file".toByteArray())
        }
    }

    @Test
    fun rejectsNonPcmFormatsAndChannelCounts() {
        val valid = writeBytes(floatArrayOf(0f, 0f), 24_000)

        val nonPcm = valid.copyOf().apply { putUInt16(20, 3) }
        val stereo = valid.copyOf().apply { putUInt16(22, 2) }
        val eightBit = valid.copyOf().apply { putUInt16(34, 8) }

        assertThrows(IOException::class.java) { PcmWav.read(nonPcm) }
        assertThrows(IOException::class.java) { PcmWav.read(stereo) }
        assertThrows(IOException::class.java) { PcmWav.read(eightBit) }
    }

    @Test
    fun rejectsTruncatedOrOddSizedAudioData() {
        val valid = writeBytes(floatArrayOf(0f, 0f), 24_000)
        val oddDataSize = valid.copyOf().apply { putUInt32(40, 3) }

        assertThrows(IOException::class.java) { PcmWav.read(valid.copyOf(20)) }
        assertThrows(IOException::class.java) { PcmWav.read(oddDataSize) }
    }

    @Test
    fun rejectsInvalidOrUnsupportedSampleRates() {
        assertThrows(IOException::class.java) {
            PcmWav.write(ByteArrayOutputStream(), floatArrayOf(0f), 7_999)
        }
        assertThrows(IOException::class.java) {
            PcmWav.write(ByteArrayOutputStream(), floatArrayOf(0f), 96_001)
        }

        val unsupported = writeBytes(floatArrayOf(0f), 24_000).copyOf().apply {
            putUInt32(24, 4_000)
        }
        assertThrows(IOException::class.java) { PcmWav.read(unsupported) }
    }

    @Test
    fun rejectsReferenceAudioLongerThanSixtySeconds() {
        val overLimit = writeBytes(FloatArray(8_000 * 60 + 1), 8_000)

        assertThrows(IOException::class.java) {
            PcmWav.read(overLimit)
        }
    }

    private fun writeBytes(samples: FloatArray, sampleRate: Int): ByteArray =
        ByteArrayOutputStream().also { output ->
            PcmWav.write(output, samples, sampleRate)
        }.toByteArray()

    private fun ByteArray.putUInt16(offset: Int, value: Int) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun ByteArray.putUInt32(offset: Int, value: Int) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
