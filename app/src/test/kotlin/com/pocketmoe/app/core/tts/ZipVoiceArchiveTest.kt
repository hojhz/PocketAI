package com.pocketmoe.app.core.tts

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class ZipVoiceArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun extractsRegularFilesFromTarBz2() {
        val archive = temporaryFolder.newFile("model.tar.bz2")
        writeArchive(
            archive,
            "zipvoice/encoder.onnx" to "encoder",
            "zipvoice/test_wavs/prompt.txt" to "news-female.wav 你好",
        )
        val destination = temporaryFolder.newFolder("out")

        ZipVoiceArchive.extract(archive, destination)

        assertEquals("encoder", File(destination, "zipvoice/encoder.onnx").readText())
        assertTrue(File(destination, "zipvoice/test_wavs/prompt.txt").isFile)
    }

    @Test
    fun rejectsPathTraversalMembers() {
        val archive = temporaryFolder.newFile("evil.tar.bz2")
        writeArchive(archive, "../evil.txt" to "nope")
        val destination = temporaryFolder.newFolder("out")
        var failed = false
        try {
            ZipVoiceArchive.extract(archive, destination)
        } catch (_: IOException) {
            failed = true
        }
        assertTrue(failed)
    }

    private fun writeArchive(archive: File, vararg entries: Pair<String, String>) {
        BZip2CompressorOutputStream(FileOutputStream(archive)).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                for ((name, content) in entries) {
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    val entry = TarArchiveEntry(name).apply {
                        size = bytes.size.toLong()
                        mode = 0b110_100_100
                    }
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
    }
}
