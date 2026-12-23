package com.pocketmoe.app.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ZipVoiceFilesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun resolvesNestedFp32FilesAndPreferredReference() {
        val root = temporaryFolder.newFolder("model")
        root.writeFixture("enc/encoder.onnx")
        root.writeFixture("dec/decoder.onnx")
        root.writeFixture("vocoder/vocos_24khz.onnx")
        root.writeFixture("config/tokens.txt")
        root.writeFixture("config/lexicon.txt")
        root.writeFixture("test_wavs/other.wav")
        root.writeFixture("test_wavs/leijun-1.wav")
        root.writeFixture("test_wavs/news-female.wav")
        root.writeFixture(
            "test_wavs/prompt.txt",
            """
                # reference prompts
                news-female.wav 各位村民，大家新年好！
                leijun-1.wav 那还是三十六年前。
            """.trimIndent(),
        )

        val inspection = ZipVoiceFiles.inspect(root)

        assertTrue(inspection.missingCore.isEmpty())
        assertEquals(9, inspection.scannedFiles)
        val files = requireNotNull(inspection.files)
        assertEquals("encoder.onnx", files.encoder.name)
        assertEquals("decoder.onnx", files.decoder.name)
        assertEquals("vocos_24khz.onnx", files.vocoder.name)
        assertEquals("tokens.txt", files.tokens.name)
        assertEquals("lexicon.txt", files.lexicon.name)
        assertEquals("FP32", files.quantization)
        assertEquals("news-female.wav", files.referenceAudio?.name)
        assertEquals("各位村民，大家新年好！", files.referenceText)
    }

    @Test
    fun resolvesInt8VariantsAndKeywordFallback() {
        val root = temporaryFolder.newFolder("int8")
        root.writeFixture("weights/text_encoder_int8.onnx")
        root.writeFixture("weights/fm_decoder_int8.onnx")
        root.writeFixture("weights/vocos_24khz.int8.onnx")
        root.writeFixture("tokens.txt")
        root.writeFixture("lexicon.txt")

        val files = requireNotNull(ZipVoiceFiles.inspect(root).files)

        assertEquals("text_encoder_int8.onnx", files.encoder.name)
        assertEquals("fm_decoder_int8.onnx", files.decoder.name)
        assertEquals("vocos_24khz.int8.onnx", files.vocoder.name)
        assertEquals("INT8", files.quantization)
        assertNull(files.referenceAudio)
        assertEquals("", files.referenceText)
    }

    @Test
    fun prefersFp32WhenBothVariantsExist() {
        val root = temporaryFolder.newFolder("mixed")
        root.writeFixture("encoder.onnx")
        root.writeFixture("encoder.int8.onnx")
        root.writeFixture("decoder.onnx")
        root.writeFixture("decoder.int8.onnx")
        root.writeFixture("vocos_24khz.onnx")
        root.writeFixture("vocos_24khz.int8.onnx")
        root.writeFixture("tokens.txt")
        root.writeFixture("lexicon.txt")

        val files = requireNotNull(ZipVoiceFiles.inspect(root).files)

        assertEquals("encoder.onnx", files.encoder.name)
        assertEquals("decoder.onnx", files.decoder.name)
        assertEquals("vocos_24khz.onnx", files.vocoder.name)
        assertEquals("FP32", files.quantization)
    }

    @Test
    fun reportsEveryMissingCoreFile() {
        val root = temporaryFolder.newFolder("incomplete")
        root.writeFixture("encoder.onnx")

        val inspection = ZipVoiceFiles.inspect(root)

        assertNull(inspection.files)
        assertEquals(
            listOf("decoder.onnx", "vocos_24khz.onnx", "tokens.txt", "lexicon.txt"),
            inspection.missingCore,
        )
        assertEquals(1, inspection.scannedFiles)
    }

    @Test
    fun parsesPromptFilesWithPathsWhitespaceAndComments() {
        val prompt = temporaryFolder.newFile("prompt.txt")
        prompt.writeText(
            """
                # comment
                fems/news-female.wav	各位村民，大家新年好！
                leijun-1.wav 那还是三十六年前。
                invalid-line-without-text
            """.trimIndent(),
        )

        val parsed = ZipVoiceFiles.parsePromptFile(prompt)

        assertEquals(
            mapOf(
                "news-female.wav" to "各位村民，大家新年好！",
                "leijun-1.wav" to "那还是三十六年前。",
            ),
            parsed,
        )
    }

    @Test
    fun missingDirectoryLooksLikeAnEmptyIncompleteModel() {
        val inspection = ZipVoiceFiles.inspect(File(temporaryFolder.root, "does-not-exist"))

        assertNull(inspection.files)
        assertEquals(0, inspection.scannedFiles)
        assertEquals(5, inspection.missingCore.size)
    }

    private fun File.writeFixture(relativePath: String, content: String = "x") {
        val file = File(this, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}
