package com.pocketmoe.app.core.benchmark

import com.pocketmoe.app.core.runtime.BackendPreference
import com.pocketmoe.app.core.runtime.GenerateRequest
import com.pocketmoe.app.core.runtime.GenerationEvent
import com.pocketmoe.app.core.runtime.GenerationStats
import com.pocketmoe.app.core.runtime.PromptMessage
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimeSession
import com.pocketmoe.app.core.runtime.SessionInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkRunnerTest {
    @Test
    fun generationMetricsComeDirectlyFromFinishedStats() {
        val stats = GenerationStats(
            promptTokens = 17,
            generatedTokens = 9,
            ttftMs = 123L,
            decodeMs = 1_500L,
        )
        val metrics = generationMetrics(stats)
        assertEquals(17, metrics.inputTokens)
        assertEquals(9, metrics.outputTokens)
        assertEquals(123.0, metrics.ttftMs, 0.0)
        assertEquals(stats.tokensPerSecond, metrics.decodeTokensPerSecond!!, 0.0)
    }

    @Test
    fun fewerThanTwoOutputTokensHasNullDecodeSpeed() {
        val metrics = generationMetrics(
            GenerationStats(promptTokens = 8, generatedTokens = 1, ttftMs = 50L, decodeMs = 10L),
        )
        assertEquals(1, metrics.outputTokens)
        assertEquals(null, metrics.decodeTokensPerSecond)
    }

    @Test
    fun finishedEventIsTheOnlySuccessfulTerminalEvent() = runBlocking {
        val stats = GenerationStats(promptTokens = 4, generatedTokens = 2, ttftMs = 10L, decodeMs = 20L)
        val session = FakeSession(
            listOf(
                GenerationEvent.Token("你"),
                GenerationEvent.Token("好"),
                GenerationEvent.Finished(stats),
            ),
        )
        val collected = collectBenchmarkGeneration(session, request())
        assertEquals("你好", collected.output)
        assertEquals(stats, collected.stats)
    }

    @Test
    fun missingFinishedEventIsRejected() {
        val session = FakeSession(listOf(GenerationEvent.Token("partial")))
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { collectBenchmarkGeneration(session, request()) }
        }
        assertTrue(error.message.orEmpty().contains("Finished"))
    }

    @Test
    fun emptyFlowIsRejected() {
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { collectBenchmarkGeneration(FakeSession(emptyList()), request()) }
        }
        assertTrue(error.message.orEmpty().contains("Finished"))
    }

    @Test
    fun cancelledAndErrorEventsAreRejected() {
        val stats = GenerationStats(promptTokens = 4, generatedTokens = 1, ttftMs = 10L, decodeMs = 0L)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                collectBenchmarkGeneration(
                    FakeSession(listOf(GenerationEvent.Cancelled(stats))),
                    request(),
                )
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                collectBenchmarkGeneration(
                    FakeSession(listOf(GenerationEvent.Error("boom"))),
                    request(),
                )
            }
        }
    }

    @Test
    fun thermalAccumulatorTracksHighestStateAndThrottledDuration() {
        val tracker = ThermalAccumulator()
        tracker.record(0L, 0)
        tracker.record(1_000_000_000L, 0)
        tracker.record(2_000_000_000L, 2)
        tracker.record(3_500_000_000L, 2)
        tracker.record(4_000_000_000L, 0)

        val snapshot = tracker.snapshot()
        assertEquals(2, snapshot.highestStatus)
        assertEquals("MODERATE", snapshot.statusName)
        assertEquals(2_000L, snapshot.throttledMs)
        assertFalse(snapshot.hadInvalidSample)
    }

    @Test
    fun validNoneOnlyRunReportsZeroThrottling() {
        val tracker = ThermalAccumulator()
        tracker.record(0L, 0)
        tracker.record(1_000_000_000L, 0)
        val snapshot = tracker.snapshot()
        assertEquals("NONE", snapshot.statusName)
        assertEquals(0L, snapshot.throttledMs)
        assertFalse(snapshot.hadInvalidSample)
    }

    @Test
    fun unavailableThermalSamplesNeverReportZero() {
        val tracker = ThermalAccumulator()
        tracker.record(0L, null)
        val unknown = tracker.snapshot()
        assertEquals(-1, unknown.highestStatus)
        assertEquals("UNKNOWN", unknown.statusName)
        assertEquals(-1L, unknown.throttledMs)
        assertTrue(unknown.hadInvalidSample)

        val partial = ThermalAccumulator()
        partial.record(0L, 0)
        partial.record(1_000_000_000L, null)
        val partialSnapshot = partial.snapshot()
        assertEquals("NONE", partialSnapshot.statusName)
        assertEquals(-1L, partialSnapshot.throttledMs)
        assertTrue(partialSnapshot.hadInvalidSample)
    }

    @Test
    fun maxSampleAccumulatorUsesUnknownInsteadOfZero() {
        val samples = MaxSampleAccumulator()
        samples.record(null)
        samples.record(Double.NaN)
        samples.record(-1.0)
        assertEquals(-1.0, samples.valueOrUnknown(), 0.0)

        samples.record(512.0)
        samples.record(256.0)
        samples.record(Double.POSITIVE_INFINITY)
        assertEquals(512.0, samples.valueOrUnknown(), 0.0)
    }

    @Test
    fun backendSettingsAndReportNamesMapCorrectly() {
        assertEquals(BackendPreference.AUTO, benchmarkBackendPreference("auto"))
        assertEquals(BackendPreference.HEXAGON, benchmarkBackendPreference("hexagon"))
        assertEquals(BackendPreference.OPENCL, benchmarkBackendPreference("opencl"))
        assertEquals(BackendPreference.CPU, benchmarkBackendPreference("CPU"))
        assertEquals(BackendPreference.AUTO, benchmarkBackendPreference("unknown"))
        assertEquals(BackendPreference.AUTO, benchmarkBackendPreference(null))

        assertEquals("cpu", backendReportName(RuntimeBackend.CPU))
        assertEquals("hexagon", backendReportName(RuntimeBackend.HEXAGON))
        assertEquals("opencl", backendReportName(RuntimeBackend.OPENCL))
        assertEquals("vulkan", backendReportName(RuntimeBackend.VULKAN))
    }

    private fun request() = GenerateRequest(prompt = "test", maxTokens = 2, temperature = 0f)

    private class FakeSession(
        private val events: List<GenerationEvent>,
    ) : RuntimeSession {
        override val info = SessionInfo(
            modelName = "fake",
            backend = RuntimeBackend.CPU,
            contextSize = 512,
            threads = 1,
        )

        override fun formatPrompt(messages: List<PromptMessage>, addAssistant: Boolean): String =
            messages.joinToString("\n") { "${it.role}:${it.content}" }

        override fun generate(request: GenerateRequest): Flow<GenerationEvent> =
            flowOf(*events.toTypedArray())

        override suspend fun cancel() = Unit

        override fun close() = Unit
    }
}
