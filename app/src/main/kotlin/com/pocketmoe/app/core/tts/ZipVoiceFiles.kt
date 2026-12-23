package com.pocketmoe.app.core.tts

import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque

data class ResolvedZipVoiceFiles(
    val encoder: File,
    val decoder: File,
    val vocoder: File,
    val tokens: File,
    val lexicon: File,
    val referenceAudio: File?,
    val referenceText: String,
) {
    val quantization: String
        get() = if (
            listOf(encoder, decoder, vocoder).any { it.name.contains("int8", ignoreCase = true) }
        ) {
            "INT8"
        } else {
            "FP32"
        }
}

data class ZipVoiceInspection(
    val files: ResolvedZipVoiceFiles?,
    val missingCore: List<String>,
    val scannedFiles: Int,
)

object ZipVoiceFiles {
    private const val MAX_DEPTH = 14
    private const val MAX_FILES = 12_000

    fun inspect(root: File): ZipVoiceInspection {
        val allFiles = collectFiles(root)
        val encoder = choose(
            allFiles,
            exactNames = listOf("encoder.onnx", "encoder.int8.onnx", "text_encoder.onnx", "text_encoder_int8.onnx"),
            keyword = "encoder",
        )
        val decoder = choose(
            allFiles,
            exactNames = listOf("decoder.onnx", "decoder.int8.onnx", "fm_decoder.onnx", "fm_decoder_int8.onnx"),
            keyword = "decoder",
        )
        val vocoder = choose(
            allFiles,
            exactNames = listOf("vocos_24khz.onnx", "vocos_24khz.int8.onnx"),
            keyword = "vocos",
        )
        val tokens = allFiles.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) }
        val lexicon = allFiles.firstOrNull { it.name.equals("lexicon.txt", ignoreCase = true) }

        val missing = buildList {
            if (encoder == null) add("encoder.onnx")
            if (decoder == null) add("decoder.onnx")
            if (vocoder == null) add("vocos_24khz.onnx")
            if (tokens == null) add("tokens.txt")
            if (lexicon == null) add("lexicon.txt")
        }
        if (missing.isNotEmpty()) {
            return ZipVoiceInspection(files = null, missingCore = missing, scannedFiles = allFiles.size)
        }

        val prompts = allFiles
            .filter { it.name.equals("prompt.txt", ignoreCase = true) }
            .fold(linkedMapOf<String, String>()) { result, promptFile ->
                result.putAll(parsePromptFile(promptFile))
                result
            }
        val wavs = allFiles
            .filter { it.extension.equals("wav", ignoreCase = true) }
            .sortedWith(
                compareBy<File> {
                    when {
                        it.name.equals("news-female.wav", ignoreCase = true) -> 0
                        it.name.equals("leijun-1.wav", ignoreCase = true) -> 1
                        prompts.containsKey(it.name) -> 2
                        else -> 3
                    }
                }.thenBy { it.absolutePath.lowercase() },
            )
        val referenceAudio = wavs.firstOrNull()
        val referenceText = referenceAudio?.let { prompts[it.name].orEmpty() }.orEmpty()

        return ZipVoiceInspection(
            files = ResolvedZipVoiceFiles(
                encoder = requireNotNull(encoder),
                decoder = requireNotNull(decoder),
                vocoder = requireNotNull(vocoder),
                tokens = requireNotNull(tokens),
                lexicon = requireNotNull(lexicon),
                referenceAudio = referenceAudio,
                referenceText = referenceText,
            ),
            missingCore = emptyList(),
            scannedFiles = allFiles.size,
        )
    }

    fun parsePromptFile(file: File): Map<String, String> {
        if (!file.isFile || file.length() > 2L * 1024 * 1024) return emptyMap()
        val result = linkedMapOf<String, String>()
        file.forEachLine { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachLine
            val separator = line.indexOfFirst { it.isWhitespace() }
            if (separator <= 0) return@forEachLine
            val name = line.substring(0, separator).substringAfterLast('/')
            val text = line.substring(separator).trim()
            if (name.isNotEmpty() && text.isNotEmpty()) result[name] = text
        }
        return result
    }

    private fun choose(files: List<File>, exactNames: List<String>, keyword: String): File? {
        for (name in exactNames) {
            files.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
        }
        return files
            .filter {
                it.extension.equals("onnx", ignoreCase = true) &&
                    it.name.contains(keyword, ignoreCase = true)
            }
            .minWithOrNull(
                compareBy<File> {
                    if (it.name.contains("int8", ignoreCase = true)) 1 else 0
                }.thenBy { it.absolutePath.length },
            )
    }

    private fun collectFiles(root: File): List<File> {
        if (!root.isDirectory) return emptyList()
        val result = mutableListOf<File>()
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty() && result.size < MAX_FILES) {
            val (dir, depth) = queue.removeFirst()
            val children = dir.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty()
            for (child in children) {
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH && !child.isSymlink()) queue.add(child to depth + 1)
                } else if (child.isFile && !child.isSymlink()) {
                    result.add(child)
                    if (result.size >= MAX_FILES) break
                }
            }
        }
        return result
    }

    private fun File.isSymlink(): Boolean = try {
        // Check the entry itself; canonicalFile may differ from absoluteFile
        // when an ancestor (e.g. Android /data/user/0) is a symlink, which
        // would otherwise hide every file in the imported model directory.
        Files.isSymbolicLink(toPath())
    } catch (_: Throwable) {
        true
    }
}
