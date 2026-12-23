package com.pocketmoe.app.core.tts

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.UUID

data class TtsImportProgress(
    val copiedBytes: Long,
    val copiedFiles: Int,
)

/**
 * Owns imported ZipVoice model trees. Imported documents are copied into
 * app-private storage before any native model path is recorded.
 */
class TtsModelStore(private val context: Context) {
    private val ttsDir: File = File(context.filesDir, "tts").also { it.mkdirs() }
    private val modelsDir: File = File(ttsDir, "models").also { it.mkdirs() }
    private val registryFile: File = File(modelsDir, "registry.json")
    private val selectedFile: File = File(modelsDir, "selected.txt")

    @Synchronized
    fun list(): List<ZipVoiceModelDescriptor> = readRegistry()

    @Synchronized
    fun find(id: String): ZipVoiceModelDescriptor? = readRegistry().firstOrNull { it.id == id }

    @Synchronized
    fun selectedId(): String? = if (selectedFile.isFile) {
        selectedFile.readText().trim().ifBlank { null }
    } else {
        null
    }

    @Synchronized
    fun select(id: String) {
        if (find(id) == null) throw IllegalArgumentException("ZipVoice 模型不存在：$id")
        writeAtomically(selectedFile, "$id\n")
    }

    /**
     * Copies an OpenDocumentTree folder into a temporary directory, validates the
     * ZipVoice files, and only then publishes it to the registry.
     */
    @Synchronized
    fun importTree(
        uri: Uri,
        displayNameHint: String? = null,
        onProgress: (TtsImportProgress) -> Unit = {},
    ): ZipVoiceModelDescriptor {
        if (!DocumentsContract.isTreeUri(uri)) {
            throw IOException("请选择完整的 ZipVoice 文件夹")
        }
        val rootDocumentId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (t: Throwable) {
            throw IOException("无法读取所选文件夹：${t.message ?: t.javaClass.simpleName}", t)
        }
        val id = UUID.randomUUID().toString()
        val partDir = File(modelsDir, "$id.part")
        val finalDir = File(modelsDir, id)
        var published = false
        try {
            if (!partDir.mkdirs()) throw IOException("无法创建模型临时目录")
            val stats = CopyStats()
            copyTree(uri, rootDocumentId, partDir, stats, onProgress)

            val inspection = ZipVoiceFiles.inspect(partDir)
            val files = inspection.files ?: throw IOException(
                "ZipVoice 模型不完整，缺少：${inspection.missingCore.joinToString("、")}",
            )
            moveDirectory(partDir, finalDir)

            val rootName = queryDocumentDisplayName(uri, rootDocumentId)
                ?: displayNameHint
                ?: uri.lastPathSegment?.substringAfterLast(':')
                ?: "ZipVoice"
            val descriptor = ZipVoiceModelDescriptor(
                id = id,
                displayName = sanitizeDisplayName(rootName),
                modelDir = finalDir.absolutePath,
                encoderPath = relocatedPath(files.encoder, partDir, finalDir),
                decoderPath = relocatedPath(files.decoder, partDir, finalDir),
                vocoderPath = relocatedPath(files.vocoder, partDir, finalDir),
                tokensPath = relocatedPath(files.tokens, partDir, finalDir),
                lexiconPath = relocatedPath(files.lexicon, partDir, finalDir),
                referenceAudioPath = files.referenceAudio
                    ?.let { relocatedPath(it, partDir, finalDir) }
                    .orEmpty(),
                referenceText = files.referenceText,
                sizeBytes = stats.bytes,
                quantization = files.quantization,
                importedAtEpochMs = System.currentTimeMillis(),
            )
            val all = readRegistry().toMutableList()
            all.add(descriptor)
            val previous = all.dropLast(1)
            try {
                writeRegistry(all)
                writeAtomically(selectedFile, "${descriptor.id}\n")
            } catch (t: Throwable) {
                runCatching { writeRegistry(previous) }
                throw t
            }
            published = true
            return descriptor
        } catch (t: Throwable) {
            deleteTreeQuietly(partDir)
            if (!published) deleteTreeQuietly(finalDir)
            if (t is IOException) throw t
            throw IOException("ZipVoice 导入失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    @Synchronized
    fun delete(id: String) {
        val all = readRegistry().toMutableList()
        val target = all.firstOrNull { it.id == id } ?: return
        val modelDir = File(target.modelDir)
        ensureOwnedModelDirectory(modelDir)
        deleteTree(modelDir)
        all.remove(target)
        writeRegistry(all)
        if (selectedId() == id) selectedFile.delete()
    }

    /**
     * Publishes an already unpacked ZipVoice directory (for example the result
     * of an in-app archive download). The whole directory is moved into
     * app-private model storage only after validation.
     */
    @Synchronized
    fun importDirectory(directory: File, displayName: String): ZipVoiceModelDescriptor {
        if (!directory.isDirectory) throw IOException("ZipVoice 模型目录不存在")
        val id = UUID.randomUUID().toString()
        val staging = File(modelsDir, "$id.import")
        val finalDir = File(modelsDir, id)
        var published = false
        try {
            moveDirectory(directory, staging)
            val inspection = ZipVoiceFiles.inspect(staging)
            val files = inspection.files ?: throw IOException(
                "ZipVoice 模型不完整，缺少：${inspection.missingCore.joinToString("、")}" +
                    "（扫描到 ${inspection.scannedFiles} 个文件）",
            )
            moveDirectory(staging, finalDir)
            val descriptor = ZipVoiceModelDescriptor(
                id = id,
                displayName = sanitizeDisplayName(displayName),
                modelDir = finalDir.absolutePath,
                encoderPath = relocatedPath(files.encoder, staging, finalDir),
                decoderPath = relocatedPath(files.decoder, staging, finalDir),
                vocoderPath = relocatedPath(files.vocoder, staging, finalDir),
                tokensPath = relocatedPath(files.tokens, staging, finalDir),
                lexiconPath = relocatedPath(files.lexicon, staging, finalDir),
                referenceAudioPath = files.referenceAudio
                    ?.let { relocatedPath(it, staging, finalDir) }
                    .orEmpty(),
                referenceText = files.referenceText,
                sizeBytes = directorySize(finalDir),
                quantization = files.quantization,
                importedAtEpochMs = System.currentTimeMillis(),
            )
            val all = readRegistry().toMutableList()
            all.add(descriptor)
            val previous = all.dropLast(1)
            try {
                writeRegistry(all)
                writeAtomically(selectedFile, "${descriptor.id}\n")
            } catch (t: Throwable) {
                runCatching { writeRegistry(previous) }
                throw t
            }
            published = true
            return descriptor
        } catch (t: Throwable) {
            deleteTreeQuietly(staging)
            if (!published) deleteTreeQuietly(finalDir)
            if (t is IOException) throw t
            throw IOException("ZipVoice 导入失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    @Synchronized
    fun importReferenceAudio(uri: Uri, modelId: String): ZipVoiceModelDescriptor {
        val descriptor = find(modelId) ?: throw IllegalArgumentException("ZipVoice 模型不存在：$modelId")
        val modelDir = File(descriptor.modelDir)
        ensureOwnedModelDirectory(modelDir)
        val referencesDir = File(modelDir, "references").also { it.mkdirs() }
        val part = File(referencesDir, "reference-${UUID.randomUUID()}.wav.part")
        val finalFile = File(referencesDir, "reference-${UUID.randomUUID()}.wav")
        try {
            copyDocumentWithLimit(uri, part, MAX_REFERENCE_BYTES)
            PcmWav.read(part)
            if (!part.renameTo(finalFile)) throw IOException("无法保存参考音频")

            val updated = descriptor.copy(
                referenceAudioPath = finalFile.absolutePath,
                referenceText = "",
            )
            replaceDescriptor(updated)
            deleteOldCustomReference(descriptor.referenceAudioPath, updated.referenceAudioPath, modelDir)
            return updated
        } catch (t: Throwable) {
            part.delete()
            finalFile.delete()
            if (t is IOException) throw t
            throw IOException("参考音频导入失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    @Synchronized
    fun updateReferenceText(modelId: String, text: String): ZipVoiceModelDescriptor {
        val normalized = text.trim()
        if (normalized.isEmpty()) throw IllegalArgumentException("参考文本不能为空")
        if (normalized.length > MAX_REFERENCE_TEXT_CHARS) {
            throw IllegalArgumentException("参考文本过长")
        }
        val descriptor = find(modelId) ?: throw IllegalArgumentException("ZipVoice 模型不存在：$modelId")
        val updated = descriptor.copy(referenceText = normalized)
        replaceDescriptor(updated)
        return updated
    }

    private fun copyTree(
        treeUri: Uri,
        rootDocumentId: String,
        destination: File,
        stats: CopyStats,
        onProgress: (TtsImportProgress) -> Unit,
    ) {
        val work = ArrayDeque<DirectoryWork>()
        val visited = hashSetOf(rootDocumentId)
        work.add(DirectoryWork(rootDocumentId, destination, 0))

        while (work.isNotEmpty()) {
            val directory = work.removeFirst()
            val children = queryChildren(treeUri, directory.documentId)
            for (entry in children) {
                if (entry.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    stats.directories += 1
                    if (stats.directories > MAX_DIRECTORIES) {
                        throw IOException("模型目录过多，最多支持 $MAX_DIRECTORIES 个子目录")
                    }
                    val nextDepth = directory.depth + 1
                    if (nextDepth > MAX_TREE_DEPTH) {
                        throw IOException("模型目录层级过深，最多支持 $MAX_TREE_DEPTH 层")
                    }
                    if (!visited.add(entry.documentId)) {
                        throw IOException("所选目录中存在循环引用：${entry.displayName}")
                    }
                    val childDir = uniqueChild(directory.localDir, entry.displayName, directoryMarker = true)
                    ensureInsideDestination(childDir, destination)
                    if (!childDir.mkdirs()) throw IOException("无法创建目录：${entry.displayName}")
                    work.add(DirectoryWork(entry.documentId, childDir, nextDepth))
                } else {
                    stats.files += 1
                    if (stats.files > MAX_FILES) {
                        throw IOException("模型文件过多，最多支持 $MAX_FILES 个文件")
                    }
                    if (entry.size > MAX_TOTAL_BYTES || entry.size > MAX_SINGLE_FILE_BYTES) {
                        throw IOException("单个模型文件过大：${entry.displayName}")
                    }
                    val childFile = uniqueChild(directory.localDir, entry.displayName, directoryMarker = false)
                    ensureInsideDestination(childFile, destination)
                    val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
                    copyDocument(documentUri, childFile, stats, onProgress)
                    onProgress(TtsImportProgress(stats.bytes, stats.files))
                }
            }
        }
    }

    private fun queryChildren(treeUri: Uri, parentDocumentId: String): List<DocumentEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val result = mutableListOf<DocumentEntry>()
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) {
                    throw IOException("系统文件提供器没有返回必要的文件信息")
                }
                while (cursor.moveToNext()) {
                    val documentId = if (cursor.isNull(idIndex)) "" else cursor.getString(idIndex)
                    val displayName = if (cursor.isNull(nameIndex)) "" else cursor.getString(nameIndex)
                    val mimeType = if (cursor.isNull(mimeIndex)) "" else cursor.getString(mimeIndex)
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else -1L
                    if (documentId.isBlank()) continue
                    result.add(DocumentEntry(documentId, displayName, mimeType, size))
                }
            } ?: throw IOException("无法读取所选文件夹")
        } catch (t: IOException) {
            throw t
        } catch (t: Throwable) {
            throw IOException("读取模型文件夹失败：${t.message ?: t.javaClass.simpleName}", t)
        }
        return result
    }

    private fun copyDocument(
        documentUri: Uri,
        destination: File,
        stats: CopyStats,
        onProgress: (TtsImportProgress) -> Unit,
    ) {
        val input = context.contentResolver.openInputStream(documentUri)
            ?: throw IOException("无法打开模型文件：${destination.name}")
        input.use { source ->
            FileOutputStream(destination).use { target ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    val nextBytes = stats.bytes + read
                    if (nextBytes > MAX_TOTAL_BYTES) {
                        throw IOException("模型文件总大小超过 ${MAX_TOTAL_BYTES / 1024 / 1024} MB 限制")
                    }
                    if (destination.length() + read > MAX_SINGLE_FILE_BYTES) {
                        throw IOException("单个模型文件超过 ${MAX_SINGLE_FILE_BYTES / 1024 / 1024} MB 限制")
                    }
                    target.write(buffer, 0, read)
                    stats.bytes = nextBytes
                    onProgress(TtsImportProgress(stats.bytes, stats.files))
                }
            }
        }
    }

    private fun copyDocumentWithLimit(uri: Uri, destination: File, limitBytes: Long) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法打开参考音频")
        input.use { source ->
            FileOutputStream(destination).use { target ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limitBytes) throw IOException("参考音频过大，最大支持 32 MB")
                    target.write(buffer, 0, read)
                }
            }
        }
    }

    private fun queryDocumentDisplayName(treeUri: Uri, documentId: String): String? = try {
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        context.contentResolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            } else {
                null
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun uniqueChild(parent: File, rawName: String, directoryMarker: Boolean): File {
        val safeName = sanitizeChildName(rawName, directoryMarker)
        var candidate = File(parent, safeName)
        if (!candidate.exists()) return candidate
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val extension = if (dot > 0) safeName.substring(dot) else ""
        var suffix = 2
        while (candidate.exists() && suffix < 10_000) {
            candidate = File(parent, "$stem-$suffix$extension")
            suffix += 1
        }
        if (candidate.exists()) throw IOException("目录内重名文件过多：$safeName")
        return candidate
    }

    private fun sanitizeChildName(raw: String, directoryMarker: Boolean): String {
        val cleaned = raw
            .replace('/', '_')
            .replace('\\', '_')
            .filterNot { it.code < 0x20 || it == '\u007f' }
            .trim()
            .trimEnd('.', ' ')
            .take(MAX_FILE_NAME_CHARS)
        if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            return if (directoryMarker) "directory" else "file"
        }
        return cleaned
    }

    private fun sanitizeDisplayName(raw: String): String =
        raw.replace('/', ' ').replace('\\', ' ').trim().ifBlank { "ZipVoice" }.take(120)

    private fun ensureInsideDestination(file: File, destination: File) {
        val root = destination.canonicalFile.toPath()
        val target = file.canonicalFile.toPath()
        if (!target.startsWith(root)) throw IOException("模型包含不安全的文件路径")
    }

    private fun relocatedPath(file: File, oldRoot: File, newRoot: File): String {
        val relative = file.relativeTo(oldRoot).path
        val relocated = File(newRoot, relative)
        ensureInsideDestination(relocated, newRoot)
        return relocated.absolutePath
    }

    private fun ensureOwnedModelDirectory(modelDir: File) {
        val root = modelsDir.canonicalFile.toPath()
        val target = modelDir.canonicalFile.toPath()
        if (target == root || !target.startsWith(root) || target.parent != root) {
            throw IOException("模型目录不在 PocketMoE 私有目录内")
        }
    }

    private fun replaceDescriptor(updated: ZipVoiceModelDescriptor) {
        val all = readRegistry().toMutableList()
        val index = all.indexOfFirst { it.id == updated.id }
        if (index < 0) throw IllegalArgumentException("ZipVoice 模型不存在：${updated.id}")
        all[index] = updated
        writeRegistry(all)
    }

    private fun deleteOldCustomReference(oldPath: String, newPath: String, modelDir: File) {
        if (oldPath.isBlank() || oldPath == newPath) return
        val oldFile = File(oldPath)
        val referencesDir = File(modelDir, "references").canonicalFile.toPath()
        val oldCanonical = oldFile.canonicalFile.toPath()
        if (oldCanonical.parent == referencesDir && oldFile.name.startsWith("reference-")) {
            oldFile.delete()
        }
    }

    private fun moveDirectory(source: File, destination: File) {
        try {
            try {
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), destination.toPath())
            }
        } catch (t: Throwable) {
            throw IOException("无法提交模型目录：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    private fun directorySize(directory: File): Long {
        var total = 0L
        var files = 0
        val queue = ArrayDeque<File>()
        queue.add(directory)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    queue.add(child)
                } else if (child.isFile) {
                    files += 1
                    if (files > MAX_FILES) throw IOException("ZipVoice 模型文件过多")
                    total += child.length()
                }
            }
        }
        return total
    }

    private fun readRegistry(): List<ZipVoiceModelDescriptor> {
        if (!registryFile.isFile) return emptyList()
        return try {
            val array = JSONArray(registryFile.readText())
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id")
                    val modelDir = item.optString("modelDir")
                    if (id.isBlank() || modelDir.isBlank()) continue
                    add(
                        ZipVoiceModelDescriptor(
                            id = id,
                            displayName = item.optString("displayName", "ZipVoice"),
                            modelDir = modelDir,
                            encoderPath = item.optString("encoderPath"),
                            decoderPath = item.optString("decoderPath"),
                            vocoderPath = item.optString("vocoderPath"),
                            tokensPath = item.optString("tokensPath"),
                            lexiconPath = item.optString("lexiconPath"),
                            referenceAudioPath = item.optString("referenceAudioPath"),
                            referenceText = item.optString("referenceText"),
                            sizeBytes = item.optLong("sizeBytes"),
                            quantization = item.optString("quantization", "FP32"),
                            importedAtEpochMs = item.optLong("importedAtEpochMs"),
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeRegistry(all: List<ZipVoiceModelDescriptor>) {
        val array = JSONArray()
        for (model in all) {
            array.put(JSONObject().apply {
                put("id", model.id)
                put("displayName", model.displayName)
                put("modelDir", model.modelDir)
                put("encoderPath", model.encoderPath)
                put("decoderPath", model.decoderPath)
                put("vocoderPath", model.vocoderPath)
                put("tokensPath", model.tokensPath)
                put("lexiconPath", model.lexiconPath)
                put("referenceAudioPath", model.referenceAudioPath)
                put("referenceText", model.referenceText)
                put("sizeBytes", model.sizeBytes)
                put("quantization", model.quantization)
                put("importedAtEpochMs", model.importedAtEpochMs)
            })
        }
        writeAtomically(registryFile, array.toString())
    }

    private fun writeAtomically(destination: File, content: String) {
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        temporary.writeText(content)
        try {
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            temporary.delete()
        }
    }

    private fun deleteTree(root: File) {
        if (!root.exists()) return
        try {
            deleteTreeInternal(root.toPath())
        } catch (t: Throwable) {
            throw IOException("无法删除模型目录：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    private fun deleteTreeQuietly(root: File) {
        if (!root.exists()) return
        try {
            deleteTreeInternal(root.toPath())
        } catch (_: Throwable) {
        }
    }

    private fun deleteTreeInternal(path: Path) {
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private data class DocumentEntry(
        val documentId: String,
        val displayName: String,
        val mimeType: String,
        val size: Long,
    )

    private data class DirectoryWork(
        val documentId: String,
        val localDir: File,
        val depth: Int,
    )

    private class CopyStats {
        var files: Int = 0
        var directories: Int = 0
        var bytes: Long = 0
    }

    private companion object {
        const val MAX_TREE_DEPTH = 16
        const val MAX_FILES = 12_000
        const val MAX_DIRECTORIES = 4_000
        const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
        const val MAX_SINGLE_FILE_BYTES = 768L * 1024 * 1024
        const val MAX_REFERENCE_BYTES = 32L * 1024 * 1024
        const val MAX_REFERENCE_TEXT_CHARS = 8_000
        const val MAX_FILE_NAME_CHARS = 180
        const val COPY_BUFFER_BYTES = 1 shl 20
    }
}
