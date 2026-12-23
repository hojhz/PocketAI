package com.pocketmoe.app

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.core.runtime.GenerateRequest
import com.pocketmoe.app.core.runtime.GenerationEvent
import com.pocketmoe.app.core.runtime.LoadConfig
import com.pocketmoe.app.core.runtime.NativeLlamaRuntime
import com.pocketmoe.app.core.runtime.PromptMessage
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimeSession
import com.pocketmoe.app.nativebridge.LlamaJni
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RealDeviceInferenceTest {
    private val tag = "PocketMoE-RealDevice"
    private val qwen35AssistantSuffix =
        "<|im_start|>assistant\n<think>\n\n</think>\n\n"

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
    fun smokeAndSecondTurn() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "models/test-qwen35-08b.gguf")
        assertTrue("Test model is missing at ${modelFile.absolutePath}", modelFile.isFile)

        val descriptor = ModelDescriptor(
            id = "test-qwen35-08b",
            displayName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            filePath = modelFile.absolutePath,
            sizeBytes = modelFile.length(),
            sha256 = "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
            importedAtEpochMs = 0L,
            architecture = "qwen35",
            contextLength = 262144,
            quantization = "Q4_K_M",
            tensorCount = 0L,
        )
        val runtime = NativeLlamaRuntime()
        assertTrue("Native library did not load", LlamaJni.isLoaded)
        Log.i(tag, "JNI_VERSION=${LlamaJni.nativeVersion()}")

        val loadStarted = System.nanoTime()
        val session = runtime.load(
            descriptor,
            LoadConfig(contextSize = 4096, threads = 4, batchSize = 512, maxParallel = 1),
        )
        val loadMs = (System.nanoTime() - loadStarted) / 1_000_000
        assertExpectedBackend("FIRST", session)
        Log.i(tag, "LOAD_MS=$loadMs")

        try {
            val firstPrompt = session.formatPrompt(
                listOf(PromptMessage("user", "请只用“2”这个数字回答：1+1等于几？")),
            )
            assertTrue(
                "First prompt does not end with the Qwen3.5 assistant suffix",
                firstPrompt.endsWith(qwen35AssistantSuffix),
            )
            val first = generateAndLog("FIRST", session, firstPrompt, 64)
            assertTrue("No tokens were generated on the first turn", first.hasTokens)
            assertFalse("The model emitted raw chat-template markers", first.text.contains("<|im_start|>"))
            assertFalse("First turn unexpectedly failed: ${first.errorMessage}", first.error)
            assertSingleFinished("FIRST", first)

            val secondPrompt = session.formatPrompt(
                listOf(
                    PromptMessage("user", "请只用“2”这个数字回答：1+1等于几？"),
                    PromptMessage("assistant", first.text),
                    PromptMessage("user", "请只用“4”这个数字回答：2+2等于几？"),
                ),
            )
            assertTrue(
                "Second prompt does not end with the Qwen3.5 assistant suffix",
                secondPrompt.endsWith(qwen35AssistantSuffix),
            )
            val second = generateAndLog("SECOND", session, secondPrompt, 64)
            assertTrue("The model did not generate on the second turn", second.hasTokens)
            assertFalse("Second turn unexpectedly failed: ${second.errorMessage}", second.error)
            assertSingleFinished("SECOND", second)
        } finally {
            session.close()
        }
    }

    @Test
    fun longPromptIsChunked() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "models/test-qwen35-08b.gguf")
        assertTrue("Test model is missing at ${modelFile.absolutePath}", modelFile.isFile)
        val descriptor = ModelDescriptor(
            id = "test-qwen35-08b",
            displayName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            filePath = modelFile.absolutePath,
            sizeBytes = modelFile.length(),
            sha256 = "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
            importedAtEpochMs = 0L,
            architecture = "qwen35",
            contextLength = 262144,
            quantization = "Q4_K_M",
            tensorCount = 0L,
        )
        val session = NativeLlamaRuntime().load(
            descriptor,
            LoadConfig(contextSize = 4096, threads = 4, batchSize = 512, maxParallel = 1),
        )
        assertExpectedBackend("LONG", session)
        try {
            val prompt = session.formatPrompt(
                listOf(PromptMessage("user", "这是一段用于验证长提示词分块处理的测试文本。".repeat(160))),
            )
            assertTrue(
                "Long prompt does not end with the Qwen3.5 assistant suffix",
                prompt.endsWith(qwen35AssistantSuffix),
            )
            val result = generateAndLog("LONG", session, prompt, 1)
            Log.i(tag, "LONG_PROMPT_TOKENS=${result.promptTokens}")
            assertTrue("Expected a prompt larger than one 512-token batch", result.promptTokens > 512)
            assertFalse("Chunked prompt unexpectedly failed: ${result.errorMessage}", result.error)
            assertSingleFinished("LONG", result)
        } finally {
            session.close()
        }
    }

    @Test
    fun smoke4B() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "models/test-qwen35-4b.gguf")
        assertTrue("Test model is missing at ${modelFile.absolutePath}", modelFile.isFile)
        val descriptor = ModelDescriptor(
            id = "test-qwen35-4b",
            displayName = "Qwen3.5-4B-Q4_K_M.gguf",
            filePath = modelFile.absolutePath,
            sizeBytes = modelFile.length(),
            sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
            importedAtEpochMs = 0L,
            architecture = "qwen35",
            contextLength = 262144,
            quantization = "Q4_K_M",
            tensorCount = 0L,
        )
        val loadStarted = System.nanoTime()
        val session = NativeLlamaRuntime().load(
            descriptor,
            LoadConfig(contextSize = 4096, threads = 4, batchSize = 512, maxParallel = 1),
        )
        assertExpectedBackend("FOUR_B", session)
        Log.i(tag, "FOUR_B_LOAD_MS=${(System.nanoTime() - loadStarted) / 1_000_000}")
        try {
            val prompt = session.formatPrompt(
                listOf(PromptMessage("user", "请只用“2”这个数字回答：1+1等于几？")),
            )
            assertTrue(
                "4B prompt does not end with the Qwen3.5 assistant suffix",
                prompt.endsWith(qwen35AssistantSuffix),
            )
            val result = generateAndLog("FOUR_B", session, prompt, 32)
            assertTrue("No tokens were generated with the 4B model", result.hasTokens)
            assertFalse("The 4B generation reported an error: ${result.errorMessage}", result.error)
            assertSingleFinished("FOUR_B", result)
        } finally {
            session.close()
        }
    }

    @Test
    fun cancelStopsGenerationCleanly() = runBlocking {
        val session = loadModel("test-qwen35-4b.gguf", "test-qwen35-4b", 4.0)
        try {
            val prompt = session.formatPrompt(
                listOf(PromptMessage("user", "请从一数到一百，只输出数字。")),
            )
            val firstToken = CompletableDeferred<Unit>()
            var finishedCount = 0
            var cancelledCount = 0
            var errorCount = 0
            var errorMessage = ""
            val generation = async(Dispatchers.Default) {
                session.generate(
                    GenerateRequest(prompt, maxTokens = 128, temperature = 0f, topP = 1f),
                ).collect { event ->
                    when (event) {
                        is GenerationEvent.Token -> firstToken.complete(Unit)
                        is GenerationEvent.Cancelled -> cancelledCount += 1
                        is GenerationEvent.Error -> {
                            errorCount += 1
                            errorMessage = event.message
                        }
                        is GenerationEvent.Finished -> finishedCount += 1
                    }
                }
            }
            withTimeout(30_000) { firstToken.await() }
            delay(150)
            session.cancel()
            withTimeout(10_000) { generation.await() }
            assertEquals(
                "Cancellation emitted an unexpected number of terminal events",
                1,
                finishedCount + cancelledCount + errorCount,
            )
            assertEquals("Cancellation must emit one Cancelled event", 1, cancelledCount)
            assertEquals("Cancellation must not emit Finished", 0, finishedCount)
            assertEquals("Cancellation was surfaced as an error: $errorMessage", 0, errorCount)
        } finally {
            session.close()
        }
    }

    @Test
    fun closeDuringGenerationDoesNotCrash() = runBlocking {
        val session = loadModel("test-qwen35-4b.gguf", "test-qwen35-4b", 4.0)
        val prompt = session.formatPrompt(
            listOf(PromptMessage("user", "请从一数到一百，只输出数字。")),
        )
        val firstToken = CompletableDeferred<Unit>()
        var tokens = 0
        var finishedCount = 0
        var cancelledCount = 0
        var errorCount = 0
        val generation = async(Dispatchers.Default) {
            session.generate(
                GenerateRequest(prompt, maxTokens = 128, temperature = 0f, topP = 1f),
            ).collect { event ->
                when (event) {
                    is GenerationEvent.Token -> {
                        tokens += 1
                        firstToken.complete(Unit)
                    }
                    is GenerationEvent.Cancelled -> cancelledCount += 1
                    is GenerationEvent.Error -> errorCount += 1
                    is GenerationEvent.Finished -> finishedCount += 1
                }
            }
        }
        try {
            withTimeout(30_000) { firstToken.await() }
            delay(150)
            withTimeout(10_000) {
                withContext(Dispatchers.IO) { session.close() }
            }
            withTimeout(10_000) { generation.await() }
            assertTrue("No tokens were emitted before close", tokens > 0)
            assertEquals("Generation finished despite being closed", 0, finishedCount)
            assertTrue(
                "Close during generation emitted multiple terminal events",
                finishedCount + cancelledCount + errorCount <= 1,
            )
            Log.i(
                tag,
                "CLOSE_DURING_GENERATION tokens=$tokens finished=$finishedCount " +
                    "cancelled=$cancelledCount error=$errorCount",
            )
        } finally {
            session.close()
        }

        session.close()
        var postCloseTokens = 0
        var postCloseFinished = 0
        var postCloseCancelled = 0
        var postCloseError = 0
        var postCloseErrorMessage = ""
        session.generate(
            GenerateRequest(prompt, maxTokens = 8, temperature = 0f, topP = 1f),
        ).collect { event ->
            when (event) {
                is GenerationEvent.Token -> postCloseTokens += 1
                is GenerationEvent.Cancelled -> postCloseCancelled += 1
                is GenerationEvent.Error -> {
                    postCloseError += 1
                    postCloseErrorMessage = event.message
                }
                is GenerationEvent.Finished -> postCloseFinished += 1
            }
        }
        assertEquals(
            "Closed session must emit exactly one terminal event",
            1,
            postCloseFinished + postCloseCancelled + postCloseError,
        )
        assertEquals(
            "Closed session must terminate with Error: $postCloseErrorMessage",
            1,
            postCloseError,
        )
        assertEquals("Closed session must not finish", 0, postCloseFinished)
        assertEquals("Closed session must not cancel", 0, postCloseCancelled)
        assertEquals("Closed session must not emit tokens", 0, postCloseTokens)
        assertTrue(
            "Closed session error should mention closure, got: $postCloseErrorMessage",
            postCloseErrorMessage.contains("关闭"),
        )
    }

    private suspend fun loadModel(
        fileName: String,
        id: String,
        sizeGb: Double,
    ): com.pocketmoe.app.core.runtime.RuntimeSession {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "models/$fileName")
        assertTrue("Test model is missing at ${modelFile.absolutePath}", modelFile.isFile)
        return NativeLlamaRuntime().load(
            ModelDescriptor(
                id = id,
                displayName = fileName,
                filePath = modelFile.absolutePath,
                sizeBytes = modelFile.length(),
                sha256 = "",
                importedAtEpochMs = 0L,
                architecture = "qwen35",
                contextLength = 262144,
                quantization = "Q4_K_M",
                tensorCount = 0L,
            ),
            LoadConfig(contextSize = 4096, threads = 4, batchSize = 512, maxParallel = 1),
        ).also {
            assertExpectedBackend("LOADED", it)
            Log.i(
                tag,
                "LOADED $fileName sizeGb=$sizeGb backend=${it.info.backend.displayName}",
            )
        }
    }

    private fun assertExpectedBackend(label: String, session: RuntimeSession) {
        Log.i(tag, "${label}_BACKEND=${session.info.backend.displayName}")
        if (BuildConfig.POCKETMOE_HEXAGON_BUILD) {
            assertEquals(
                "NPU flavor should select Hexagon on the target device",
                RuntimeBackend.HEXAGON.displayName,
                session.info.backend.displayName,
            )
        }
    }

    private suspend fun generateAndLog(
        label: String,
        session: com.pocketmoe.app.core.runtime.RuntimeSession,
        prompt: String,
        maxTokens: Int,
    ): TurnResult {
        val output = StringBuilder()
        var hasTokens = false
        var finishedCount = 0
        var cancelledCount = 0
        var errorCount = 0
        var errorMessage = ""
        var promptTokens = 0
        var generatedTokens = 0
        val started = System.nanoTime()
        session.generate(
            GenerateRequest(
                prompt = prompt,
                maxTokens = maxTokens,
                temperature = 0.0f,
                topP = 1.0f,
            ),
        ).collect { event ->
            when (event) {
                is GenerationEvent.Token -> {
                    hasTokens = true
                    output.append(event.text)
                    Log.i(tag, "${label}_TOKEN=${event.text.replace("\n", "\\n")}")
                }
                is GenerationEvent.Finished -> {
                    finishedCount += 1
                    promptTokens = event.stats.promptTokens
                    generatedTokens = event.stats.generatedTokens
                    Log.i(
                        tag,
                        "${label}_DONE promptTokens=${event.stats.promptTokens} " +
                            "generatedTokens=${event.stats.generatedTokens} " +
                            "ttftMs=${event.stats.ttftMs} decodeMs=${event.stats.decodeMs} " +
                            "tps=${event.stats.tokensPerSecond}",
                    )
                }
                is GenerationEvent.Cancelled -> {
                    cancelledCount += 1
                    promptTokens = event.stats.promptTokens
                    generatedTokens = event.stats.generatedTokens
                    Log.i(tag, "${label}_CANCELLED")
                }
                is GenerationEvent.Error -> {
                    errorCount += 1
                    errorMessage = event.message
                    Log.e(tag, "${label}_ERROR=${event.message}")
                }
            }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        Log.i(tag, "${label}_TEXT=${output.toString().replace("\n", "\\n")}")
        Log.i(tag, "${label}_ELAPSED_MS=$elapsedMs")
        return TurnResult(
            text = output.toString(),
            hasTokens = hasTokens,
            finishedCount = finishedCount,
            cancelledCount = cancelledCount,
            errorCount = errorCount,
            errorMessage = errorMessage,
            promptTokens = promptTokens,
            generatedTokens = generatedTokens,
        )
    }

    private fun assertSingleFinished(label: String, result: TurnResult) {
        assertEquals(
            "$label emitted an unexpected number of terminal events",
            1,
            result.terminalEventCount,
        )
        assertEquals("$label did not terminate with Finished", 1, result.finishedCount)
        assertEquals("$label unexpectedly cancelled", 0, result.cancelledCount)
        assertEquals("$label unexpectedly errored: ${result.errorMessage}", 0, result.errorCount)
    }

    private data class TurnResult(
        val text: String,
        val hasTokens: Boolean,
        val finishedCount: Int,
        val cancelledCount: Int,
        val errorCount: Int,
        val errorMessage: String,
        val promptTokens: Int,
        val generatedTokens: Int,
    ) {
        val error: Boolean get() = errorCount > 0
        val terminalEventCount: Int get() = finishedCount + cancelledCount + errorCount
    }
}
