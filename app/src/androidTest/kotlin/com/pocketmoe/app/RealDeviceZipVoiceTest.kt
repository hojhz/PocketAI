package com.pocketmoe.app

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pocketmoe.app.core.tts.ZipVoiceAudioResult
import com.pocketmoe.app.core.tts.ZipVoiceFiles
import com.pocketmoe.app.core.tts.ZipVoiceModelDescriptor
import com.pocketmoe.app.core.tts.ZipVoiceSynthesisRequest
import com.pocketmoe.app.core.tts.ZipVoiceTtsRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RealDeviceZipVoiceTest {
    private val tag = "PocketMoE-ZipVoice"

    @Before
    fun launchForegroundActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val command = "am start -W --activity-single-top -n " +
            "${instrumentation.targetContext.packageName}/.MainActivity"
        val output = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).use { input ->
            input.bufferedReader().readText()
        }
        Log.i(tag, "FOREGROUND_LAUNCH=${output.replace("\n", "\\n")}")
        assertTrue("Failed to launch PocketMoE in the foreground: $output", output.contains("Status: ok"))
        instrumentation.waitForIdleSync()
    }

    @Test
    fun synthesizeTwiceStopAndReload() = runBlocking {
        val descriptor = testModelDescriptor()
        val runtime = ZipVoiceTtsRuntime()
        try {
            val load = withTimeout(TEST_TIMEOUT_MS) { runtime.load(descriptor, threads = 2) }
            assertTrue("Loaded sample rate must be positive", load.sampleRate > 0)
            Log.i(tag, "LOAD loadMs=${load.loadMs} sampleRate=${load.sampleRate} threads=${load.threads}")

            val first = synthesize(runtime, descriptor, "你好，这里是 PocketMoE 本地语音测试。")
            assertValidAudio("FIRST", first)
            val second = synthesize(runtime, descriptor, "第二句话用于验证连续推理。")
            assertValidAudio("SECOND", second)

            withTimeout(TEST_TIMEOUT_MS) { runtime.close() }
            assertFalse("Runtime must report unloaded after close", runtime.isLoaded)

            val reloaded = withTimeout(TEST_TIMEOUT_MS) { runtime.load(descriptor, threads = 2) }
            assertTrue("Reloaded sample rate must be positive", reloaded.sampleRate > 0)
            Log.i(
                tag,
                "RELOAD loadMs=${reloaded.loadMs} sampleRate=${reloaded.sampleRate} threads=${reloaded.threads}",
            )
            val afterReload = synthesize(runtime, descriptor, "模型已经重新加载，并且成功完成语音合成。")
            assertValidAudio("AFTER_RELOAD", afterReload)
        } finally {
            withTimeout(TEST_TIMEOUT_MS) { runtime.close() }
            assertFalse("Runtime must release native resources", runtime.isLoaded)
        }
    }

    @Test
    fun callbackStopTerminatesSynthesisWithoutPublishingAudio() = runBlocking {
        val descriptor = testModelDescriptor()
        val runtime = ZipVoiceTtsRuntime()
        try {
            withTimeout(TEST_TIMEOUT_MS) { runtime.load(descriptor, threads = 2) }
            var requested = false
            val result = withTimeout(TEST_TIMEOUT_MS) {
                runtime.synthesize(
                    ZipVoiceSynthesisRequest(
                        text = "这是一段足够长的文本，用来验证生成过程中的回调能够及时停止语音合成。",
                        referenceAudioPath = descriptor.referenceAudioPath,
                        referenceText = descriptor.referenceText,
                        speed = 1.0f,
                        numSteps = 4,
                    ),
                ) { generatedSamples ->
                    if (generatedSamples > 0 && !requested) {
                        requested = true
                        runtime.requestStop()
                    }
                }
            }
            Log.i(
                tag,
                "STOP requested=$requested stopped=${result.stopped} samples=${result.samples.size} " +
                    "synthMs=${result.synthMs}",
            )
            assertTrue("Synthesis did not emit a callback before completion", requested)
            assertTrue("Callback stop must mark the result as stopped", result.stopped)
            assertEquals("Stopped synthesis must not publish audio", 0, result.samples.size)
        } finally {
            withTimeout(TEST_TIMEOUT_MS) { runtime.close() }
        }
    }

    private suspend fun synthesize(
        runtime: ZipVoiceTtsRuntime,
        descriptor: ZipVoiceModelDescriptor,
        text: String,
    ): ZipVoiceAudioResult = withTimeout(TEST_TIMEOUT_MS) {
        runtime.synthesize(
            ZipVoiceSynthesisRequest(
                text = text,
                referenceAudioPath = descriptor.referenceAudioPath,
                referenceText = descriptor.referenceText,
                speed = 1.0f,
                numSteps = 4,
            ),
        )
    }

    private fun assertValidAudio(label: String, audio: ZipVoiceAudioResult) {
        Log.i(
            tag,
            "$label loadMs=${audio.loadMs} synthMs=${audio.synthMs} " +
                "sampleRate=${audio.sampleRate} durationMs=${audio.durationMs} " +
                "rtf=${audio.realTimeFactor} samples=${audio.samples.size}",
        )
        assertFalse("$label unexpectedly stopped", audio.stopped)
        assertTrue("$label produced no samples", audio.samples.isNotEmpty())
        assertTrue("$label reported an invalid sample rate", audio.sampleRate > 0)
        assertTrue("$label duration is unexpectedly short: ${audio.durationMs} ms", audio.durationMs >= 100L)
        assertTrue("$label duration is unexpectedly long: ${audio.durationMs} ms", audio.durationMs <= 120_000L)
        assertTrue("$label synthesis time must be positive", audio.synthMs > 0L)
        assertTrue("$label RTF must be finite", audio.realTimeFactor.isFinite())
        assertTrue("$label RTF must be positive", audio.realTimeFactor > 0f)
    }

    private fun testModelDescriptor(): ZipVoiceModelDescriptor {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "tts/test-model")
        assertTrue("ZipVoice test model is missing at ${root.absolutePath}", root.isDirectory)
        val inspection = ZipVoiceFiles.inspect(root)
        assertTrue(
            "ZipVoice test model is incomplete: ${inspection.missingCore.joinToString()}",
            inspection.missingCore.isEmpty(),
        )
        val files = requireNotNull(inspection.files)
        val referenceAudio = requireNotNull(files.referenceAudio) {
            "ZipVoice test model has no reference WAV under test_wavs"
        }
        assertTrue("Reference prompt text is missing", files.referenceText.isNotBlank())
        return ZipVoiceModelDescriptor(
            id = "test-zipvoice",
            displayName = "ZipVoice test model",
            modelDir = root.absolutePath,
            encoderPath = files.encoder.absolutePath,
            decoderPath = files.decoder.absolutePath,
            vocoderPath = files.vocoder.absolutePath,
            tokensPath = files.tokens.absolutePath,
            lexiconPath = files.lexicon.absolutePath,
            referenceAudioPath = referenceAudio.absolutePath,
            referenceText = files.referenceText,
            sizeBytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() },
            quantization = files.quantization,
            importedAtEpochMs = 0L,
        )
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 300_000L
    }
}
