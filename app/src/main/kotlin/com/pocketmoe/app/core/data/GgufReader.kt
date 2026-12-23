package com.pocketmoe.app.core.data

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class GgufFormatException(message: String) : Exception(message)

data class GgufInfo(
    val version: Int,
    val tensorCount: Long,
    val metadataCount: Long,
    val metadata: Map<String, String>,
) {
    val architecture: String get() = metadata["general.architecture"] ?: "unknown"
    val name: String get() = metadata["general.name"] ?: ""
    val contextLength: Int
        get() = metadata.entries.firstOrNull { it.key.endsWith(".context_length") }
            ?.value?.toIntOrNull() ?: 0
    val quantization: String
        get() {
            val value = metadata["general.file_type"]?.trim() ?: return "unknown"
            return FILE_TYPE_NAMES[value.toIntOrNull()] ?: value
        }

    private companion object {
        // Values come from llama.h's llama_ftype (GGUF general.file_type).
        val FILE_TYPE_NAMES = mapOf(
            0 to "F32",
            1 to "F16",
            2 to "Q4_0",
            3 to "Q4_1",
            7 to "Q8_0",
            8 to "Q5_0",
            9 to "Q5_1",
            10 to "Q2_K",
            11 to "Q3_K_S",
            12 to "Q3_K_M",
            13 to "Q3_K_L",
            14 to "Q4_K_S",
            15 to "Q4_K_M",
            16 to "Q5_K_S",
            17 to "Q5_K_M",
            18 to "Q6_K",
            19 to "IQ2_XXS",
            20 to "IQ2_XS",
            21 to "Q2_K_S",
            22 to "IQ3_XS",
            23 to "IQ3_XXS",
            24 to "IQ1_S",
            25 to "IQ4_NL",
            26 to "IQ3_S",
            27 to "IQ3_M",
            28 to "IQ2_S",
            29 to "IQ2_M",
            30 to "IQ4_XS",
            31 to "IQ1_M",
            32 to "BF16",
            36 to "TQ1_0",
            37 to "TQ2_0",
            38 to "MXFP4_MOE",
            39 to "NVFP4",
            40 to "Q1_0",
            41 to "Q2_0",
            42 to "F8_E4M3",
            143 to "PTQ1_0",
        )
    }
}

/**
 * Minimal, defensive GGUF header reader (v1-v3). Model files are untrusted input:
 * every length is bounded before allocation.
 */
object GgufReader {
    private const val MAGIC = 0x46554747 // "GGUF" read as little-endian int
    private const val MAX_STRING_BYTES = 1 shl 20
    private const val MAX_ARRAY_ITEMS = 1_000_000

    fun readFile(file: File): GgufInfo = FileInputStream(file).use { read(it) }

    fun read(input: InputStream): GgufInfo {
        val data = DataInputStream(input)
        val magic = data.readIntLE()
        if (magic != MAGIC) throw GgufFormatException("不是 GGUF 文件：magic=$magic")
        val version = data.readIntLE()
        if (version !in 1..3) throw GgufFormatException("不支持的 GGUF 版本：$version")
        val tensorCount = data.readLongLE()
        val metadataCount = data.readLongLE()
        if (tensorCount < 0 || metadataCount < 0 || metadataCount > 1_000_000) {
            throw GgufFormatException("GGUF 头计数异常：tensor=$tensorCount meta=$metadataCount")
        }

        val metadata = LinkedHashMap<String, String>()
        for (i in 0 until metadataCount) {
            val key = readString(data)
            val type = data.readIntLE()
            metadata[key] = readValue(data, type)
        }
        return GgufInfo(version, tensorCount, metadataCount, metadata)
    }

    private fun readString(data: DataInputStream): String {
        val length = data.readLongLE()
        if (length < 0 || length > MAX_STRING_BYTES) throw GgufFormatException("GGUF 字符串长度越界：$length")
        val bytes = ByteArray(length.toInt())
        data.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun readValue(data: DataInputStream, type: Int): String = when (type) {
        0 -> data.readUnsignedByte().toString()
        1 -> data.readByte().toString()
        2 -> data.readShortLE().toString()
        3 -> data.readShortLE().toShort().toString()
        4 -> data.readIntLE().toLong().toString()
        5 -> data.readIntLE().toString()
        6 -> java.lang.Float.intBitsToFloat(data.readIntLE()).toString()
        7 -> (data.readByte() != 0.toByte()).toString()
        8 -> readString(data)
        9 -> readArray(data)
        10 -> data.readLongLE().toString()
        11 -> data.readLongLE().toString()
        12 -> java.lang.Double.longBitsToDouble(data.readLongLE()).toString()
        else -> throw GgufFormatException("未知 GGUF 元数据类型：$type")
    }

    private fun readArray(data: DataInputStream): String {
        val itemType = data.readIntLE()
        val count = data.readLongLE()
        if (count < 0 || count > MAX_ARRAY_ITEMS) throw GgufFormatException("GGUF 数组长度越界：$count")
        // Only the first few items are kept for display; the stream is still consumed in full.
        val preview = ArrayList<String>(minOf(count, 4L).toInt())
        for (i in 0 until count) {
            val v = readValue(data, itemType)
            if (i < 4) preview.add(v)
        }
        return "[${count} items: ${preview.joinToString(", ")}]"
    }

    private fun DataInputStream.readIntLE(): Int = java.lang.Integer.reverseBytes(readInt())
    private fun DataInputStream.readLongLE(): Long = java.lang.Long.reverseBytes(readLong())
    private fun DataInputStream.readShortLE(): Int = java.lang.Short.reverseBytes(readShort()).toInt()
}

