package com.pocketmoe.app.core.benchmark

import java.util.Locale

data class BenchmarkDevice(
    val manufacturer: String,
    val model: String,
    val soc: String,
    val ramGb: Double,
    val androidApi: Int,
)

/**
 * The JSON report written by the in-app benchmark. Field names follow
 * docs/benchmark.md §3 and schemaVersion is a string ("1.0").
 */
data class BenchmarkReport(
    val schemaVersion: String = SCHEMA_VERSION,
    val timestamp: String,
    val device: BenchmarkDevice,
    val model: String,
    val quantization: String,
    val contextSize: Int,
    val backend: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val ttftMs: Double,
    val decodeTokensPerSecond: Double?,
    val peakPssMb: Double,
    val storageReadBytes: Long,
    val batteryTempC: Double,
    val thermalStatus: String,
    val throttledMs: Long,
    val modelSha256: String = "",
    val notes: String = "",
) {
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"schemaVersion\": \"").append(escape(schemaVersion)).append("\",\n")
        append("  \"timestamp\": \"").append(escape(timestamp)).append("\",\n")
        append("  \"device\": {\n")
        append("    \"manufacturer\": \"").append(escape(device.manufacturer)).append("\",\n")
        append("    \"model\": \"").append(escape(device.model)).append("\",\n")
        append("    \"soc\": \"").append(escape(device.soc)).append("\",\n")
        append("    \"ramGb\": ").append(String.format(Locale.US, "%.1f", device.ramGb)).append(",\n")
        append("    \"androidApi\": ").append(device.androidApi).append("\n")
        append("  },\n")
        append("  \"model\": \"").append(escape(model)).append("\",\n")
        append("  \"modelSha256\": \"").append(escape(modelSha256)).append("\",\n")
        append("  \"quantization\": \"").append(escape(quantization)).append("\",\n")
        append("  \"contextSize\": ").append(contextSize).append(",\n")
        append("  \"backend\": \"").append(escape(backend)).append("\",\n")
        append("  \"inputTokens\": ").append(inputTokens).append(",\n")
        append("  \"outputTokens\": ").append(outputTokens).append(",\n")
        append("  \"ttftMs\": ").append(String.format(Locale.US, "%.1f", ttftMs)).append(",\n")
        append("  \"decodeTokensPerSecond\": ").append(
            decodeTokensPerSecond?.let { String.format(Locale.US, "%.1f", it) } ?: "null"
        ).append(",\n")
        append("  \"peakPssMb\": ").append(String.format(Locale.US, "%.1f", peakPssMb)).append(",\n")
        append("  \"storageReadBytes\": ").append(storageReadBytes).append(",\n")
        append("  \"batteryTempC\": ").append(String.format(Locale.US, "%.1f", batteryTempC)).append(",\n")
        append("  \"thermalStatus\": \"").append(escape(thermalStatus)).append("\",\n")
        append("  \"throttledMs\": ").append(throttledMs).append(",\n")
        append("  \"notes\": \"").append(escape(notes)).append("\"\n")
        append("}\n")
    }

    companion object {
        const val SCHEMA_VERSION = "1.0"

        fun escape(value: String): String = buildString {
            for (c in value) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
        }
    }
}

