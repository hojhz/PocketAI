package com.pocketmoe.app.core.benchmark

import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkReportTest {
    private fun sample() = BenchmarkReport(
        timestamp = "2026-12-22T09:00:00Z",
        device = BenchmarkDevice("Xiaomi", "Redmi K100 Pro Max", "Snapdragon 8 Elite Gen 5", 12.0, 35),
        model = "Qwen3.5-4B",
        quantization = "Q4_K_M",
        contextSize = 4096,
        backend = "cpu",
        inputTokens = 12,
        outputTokens = 64,
        ttftMs = 321.0,
        decodeTokensPerSecond = 12.34,
        peakPssMb = 4000.0,
        storageReadBytes = 3000000000L,
        batteryTempC = 31.5,
        thermalStatus = "NONE",
        throttledMs = 0,
        modelSha256 = "abc",
    )

    @Test fun jsonContainsAllRequiredFields() {
        val json = sample().toJson()
        for (key in listOf(
            "schemaVersion", "timestamp", "device", "manufacturer", "model", "soc", "ramGb", "androidApi",
            "quantization", "contextSize", "backend", "inputTokens", "outputTokens", "ttftMs",
            "decodeTokensPerSecond", "peakPssMb", "storageReadBytes", "batteryTempC", "thermalStatus",
            "throttledMs",
        )) {
            assertTrue("missing $key", json.contains("\"$key\""))
        }
        assertTrue(json.contains("\"schemaVersion\": \"1.0\""))
    }

    @Test fun escapesQuotesAndNewlines() {
        val escaped = BenchmarkReport.escape("a\"b\nc")
        assertTrue(escaped.contains("\\\"") && escaped.contains("\\n"))
    }
}

