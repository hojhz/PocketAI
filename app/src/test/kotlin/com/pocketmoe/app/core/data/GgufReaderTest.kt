package com.pocketmoe.app.core.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GgufReaderTest {
    private fun intLe(v: Int): ByteArray = byteArrayOf(
        v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte()
    )
    private fun longLe(v: Long): ByteArray = ByteArray(8) { i -> (v ushr (8 * i)).toByte() }
    private fun str(s: String): ByteArray { val b = s.toByteArray(); return longLe(b.size.toLong()) + b }
    private fun kvString(key: String, value: String): ByteArray =
        str(key) + intLe(8) + str(value)
    private fun kvU32(key: String, value: Int): ByteArray =
        str(key) + intLe(4) + intLe(value)

    private fun sample(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GGUF".toByteArray())
        out.write(intLe(3))
        out.write(longLe(128))
        out.write(longLe(3))
        out.write(kvString("general.architecture", "llama"))
        out.write(kvU32("llama.context_length", 4096))
        out.write(kvU32("general.file_type", 15))
        return out.toByteArray()
    }

    @Test fun readsHeaderAndMetadata() {
        val info = GgufReader.read(ByteArrayInputStream(sample()))
        assertEquals(3, info.version)
        assertEquals(128L, info.tensorCount)
        assertEquals(3L, info.metadataCount)
        assertEquals("llama", info.architecture)
        assertEquals(4096, info.contextLength)
        assertEquals("Q4_K_M", info.quantization)
    }

    @Test fun rejectsNonGgufInput() {
        assertThrows(GgufFormatException::class.java) {
            GgufReader.read(ByteArrayInputStream("not a gguf".toByteArray()))
        }
    }

    @Test fun rejectsOversizedStringLength() {
        val out = ByteArrayOutputStream()
        out.write("GGUF".toByteArray())
        out.write(intLe(3))
        out.write(longLe(0))
        out.write(longLe(1))
        out.write(longLe(Long.MAX_VALUE))
        assertThrows(GgufFormatException::class.java) { GgufReader.read(ByteArrayInputStream(out.toByteArray())) }
    }
}

