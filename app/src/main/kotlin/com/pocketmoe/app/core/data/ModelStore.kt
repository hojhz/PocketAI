package com.pocketmoe.app.core.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.pocketmoe.app.core.model.ModelDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * SAF-based model store. A model is copied into app-private storage while
 * SHA-256 is computed; no storage permission is requested anywhere.
 */
class ModelStore(private val context: Context) {
    private val modelsDir: File = File(context.filesDir, "models").also { it.mkdirs() }
    private val registryFile: File = File(modelsDir, "registry.json")
    private val selectedFile: File = File(modelsDir, "selected.txt")

    @Synchronized
    fun list(): List<ModelDescriptor> = readRegistry()

    @Synchronized
    fun find(id: String): ModelDescriptor? = readRegistry().firstOrNull { it.id == id }

    fun selectedId(): String? = if (selectedFile.exists()) selectedFile.readText().trim().ifBlank { null } else null

    @Synchronized
    fun select(id: String) {
        selectedFile.writeText(id)
    }

    /**
     * Copy a content URI to app-private storage, computing SHA-256 in the same pass.
     * Call from Dispatchers.IO. Throws IOException on cancel/read failure and cleans up.
     */
    @Synchronized
    fun importFromUri(
        uri: Uri,
        displayNameHint: String? = null,
        onProgress: (Long) -> Unit = {},
    ): ModelDescriptor {
        val displayName = displayNameHint?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "model.gguf"

        val id = UUID.randomUUID().toString()
        val part = File(modelsDir, "$id.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法打开所选文件")
            input.use { src ->
                FileOutputStream(part).use { dst ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val read = src.read(buf)
                        if (read < 0) break
                        dst.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        total += read
                        onProgress(total)
                    }
                }
            }
            val info = GgufReader.readFile(part)
            val finalFile = File(modelsDir, "$id.gguf")
            if (!part.renameTo(finalFile)) throw IOException("无法保存模型文件")
            val descriptor = ModelDescriptor(
                id = id,
                displayName = displayName.substringAfterLast('/'),
                filePath = finalFile.absolutePath,
                sizeBytes = total,
                sha256 = digest.digest().joinToString("") { "%02x".format(it) },
                importedAtEpochMs = System.currentTimeMillis(),
                architecture = info.architecture,
                contextLength = info.contextLength.takeIf { it > 0 } ?: 4096,
                quantization = info.quantization,
                tensorCount = info.tensorCount,
            )
            val all = readRegistry().toMutableList()
            all.add(descriptor)
            writeRegistry(all)
            select(descriptor.id)
            return descriptor
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    @Synchronized
    fun delete(id: String) {
        val all = readRegistry().toMutableList()
        val target = all.firstOrNull { it.id == id }
        if (target != null) {
            File(target.filePath).delete()
            target.mmProjPath?.takeIf { it.isNotBlank() }?.let { File(it).delete() }
            all.remove(target)
            writeRegistry(all)
            if (selectedId() == id) selectedFile.delete()
        }
    }

    /**
     * Register a fully downloaded GGUF file that already lives in app-private
     * storage. SHA-256 is computed by the downloader while streaming; the file
     * is validated and moved to its final name in one step.
     */
    @Synchronized
    fun importDownloadedFile(
        file: File,
        displayName: String,
        sha256: String,
        mmProjFile: File? = null,
        mmProjSha256: String? = null,
    ): ModelDescriptor {
        if (mmProjFile != null) {
            val expectedMmprojSha = mmProjSha256?.trim().orEmpty()
            if (expectedMmprojSha.length != 64) {
                file.delete()
                mmProjFile.delete()
                throw IOException("视觉投影 SHA-256 缺失或无效")
            }
            try {
                GgufReader.readFile(mmProjFile)
            } catch (t: Throwable) {
                file.delete()
                mmProjFile.delete()
                throw t
            }
        }
        val info = try {
            GgufReader.readFile(file)
        } catch (t: Throwable) {
            file.delete()
            mmProjFile?.delete()
            throw t
        }
        readRegistry().firstOrNull {
            it.sha256.equals(sha256, ignoreCase = true) && File(it.filePath).isFile
        }?.let { existing ->
            file.delete()
            if (mmProjFile != null) {
                val existingProjector = existing.mmProjPath?.takeIf { File(it).isFile }
                if (existingProjector == null) {
                    val target = File(modelsDir, "${existing.id}.mmproj.gguf")
                    if (!mmProjFile.renameTo(target)) {
                        try {
                            mmProjFile.copyTo(target, overwrite = true)
                        } catch (t: Throwable) {
                            target.delete()
                            mmProjFile.delete()
                            throw IOException("无法保存视觉投影文件", t)
                        }
                        mmProjFile.delete()
                    }
                    val updated = existing.copy(mmProjPath = target.absolutePath)
                    val all = readRegistry().toMutableList()
                    val index = all.indexOfFirst { it.id == existing.id }
                    if (index >= 0) {
                        all[index] = updated
                        writeRegistry(all)
                    }
                    select(existing.id)
                    return updated
                }
                mmProjFile.delete()
            }
            select(existing.id)
            return existing
        }
        val id = UUID.randomUUID().toString()
        val finalFile = File(modelsDir, "$id.gguf")
        val finalMmproj = mmProjFile?.let { File(modelsDir, "$id.mmproj.gguf") }
        if (!file.renameTo(finalFile)) {
            try {
                file.copyTo(finalFile, overwrite = true)
            } catch (t: Throwable) {
                finalFile.delete()
                mmProjFile?.delete()
                throw IOException("无法保存模型文件", t)
            }
            file.delete()
        }
        if (mmProjFile != null && finalMmproj != null) {
            if (!mmProjFile.renameTo(finalMmproj)) {
                try {
                    mmProjFile.copyTo(finalMmproj, overwrite = true)
                } catch (t: Throwable) {
                    finalFile.delete()
                    finalMmproj.delete()
                    mmProjFile.delete()
                    throw IOException("无法保存视觉投影文件", t)
                }
                mmProjFile.delete()
            }
        }
        val descriptor = ModelDescriptor(
            id = id,
            displayName = displayName.ifBlank { "model.gguf" },
            filePath = finalFile.absolutePath,
            sizeBytes = finalFile.length(),
            sha256 = sha256,
            importedAtEpochMs = System.currentTimeMillis(),
            architecture = info.architecture,
            contextLength = info.contextLength.takeIf { it > 0 } ?: 4096,
            quantization = info.quantization,
            tensorCount = info.tensorCount,
            mmProjPath = finalMmproj?.absolutePath,
        )
        val all = readRegistry().toMutableList()
        all.add(descriptor)
        writeRegistry(all)
        select(descriptor.id)
        return descriptor
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun readRegistry(): List<ModelDescriptor> {
        if (!registryFile.exists()) return emptyList()
        return try {
            val array = JSONArray(registryFile.readText())
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                ModelDescriptor(
                    id = o.optString("id"),
                    displayName = o.optString("displayName"),
                    filePath = o.optString("filePath"),
                    sizeBytes = o.optLong("sizeBytes"),
                    sha256 = o.optString("sha256"),
                    importedAtEpochMs = o.optLong("importedAtEpochMs"),
                    architecture = o.optString("architecture", "unknown"),
                    contextLength = o.optInt("contextLength", 4096),
                    quantization = o.optString("quantization", "unknown"),
                    tensorCount = o.optLong("tensorCount", 0),
                    mmProjPath = o.optString("mmProjPath").takeIf { it.isNotBlank() },
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeRegistry(all: List<ModelDescriptor>) {
        val array = JSONArray()
        for (m in all) {
            array.put(JSONObject().apply {
                put("id", m.id)
                put("displayName", m.displayName)
                put("filePath", m.filePath)
                put("sizeBytes", m.sizeBytes)
                put("sha256", m.sha256)
                put("importedAtEpochMs", m.importedAtEpochMs)
                put("architecture", m.architecture)
                put("contextLength", m.contextLength)
                put("quantization", m.quantization)
                put("tensorCount", m.tensorCount)
                put("mmProjPath", m.mmProjPath ?: "")
            })
        }
        val temp = File(modelsDir, "registry.json.tmp")
        FileOutputStream(temp).use { output ->
            output.write(array.toString().toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        try {
            try {
                Files.move(
                    temp.toPath(),
                    registryFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    registryFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            temp.copyTo(registryFile, overwrite = true)
            temp.delete()
        }
    }
}
