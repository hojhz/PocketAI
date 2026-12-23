package com.pocketmoe.app.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModelCatalogTest {
    @Test
    fun zipVoiceCatalogHasPinnedVerifiedFiles() {
        val model = VoiceModelCatalog.zipVoice
        assertEquals(2, model.files.size)
        assertEquals(531_957_872L, model.totalBytes)
        model.files.forEach { file ->
            assertTrue(file.url.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))
            assertEquals(64, file.sha256.length)
            assertTrue(file.sizeBytes > 0L)
            assertTrue(file.fileName.isNotBlank())
        }
        assertEquals("sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2", model.archiveFileName)
        assertEquals("vocos_24khz.onnx", model.vocoderFileName)
    }
}
