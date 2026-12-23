package com.pocketmoe.app.core.tts

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Safely extracts the pinned ZipVoice tar.bz2. Archive members are untrusted:
 * links, special files, absolute paths and `..` traversal are rejected, and
 * both entry count and unpacked size are bounded.
 */
object ZipVoiceArchive {
    private const val MAX_ENTRIES = 50_000
    private const val MAX_ENTRY_BYTES = 1024L * 1024 * 1024
    private const val MAX_UNPACKED_BYTES = 2L * 1024 * 1024 * 1024
    private const val BUFFER_BYTES = 1 shl 20

    fun extract(archive: File, destination: File) {
        if (!archive.isFile) throw IOException("声音模型压缩包不存在")
        if (!destination.exists() && !destination.mkdirs()) {
            throw IOException("无法创建声音模型解压目录")
        }
        val root = destination.canonicalFile.toPath()
        var entries = 0
        var totalBytes = 0L
        try {
            BZip2CompressorInputStream(BufferedInputStream(archive.inputStream()), true).use { bzip ->
                TarArchiveInputStream(bzip).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        entries += 1
                        if (entries > MAX_ENTRIES) throw IOException("声音模型压缩包文件数超过限制")
                        val name = entry.name
                        if (name.isBlank() || name.startsWith("/") || name.contains('\\')) {
                            throw IOException("声音模型压缩包包含不安全路径")
                        }
                        val target = File(destination, name)
                        val canonical = target.canonicalFile
                        if (!canonical.toPath().startsWith(root) || canonical == destination.canonicalFile) {
                            throw IOException("声音模型压缩包包含不安全路径：$name")
                        }
                        if (entry.isDirectory) {
                            if (!canonical.exists() && !canonical.mkdirs()) {
                                throw IOException("无法创建声音模型目录：$name")
                            }
                            continue
                        }
                        if (
                            entry.isSymbolicLink || entry.isLink ||
                            entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO
                        ) {
                            throw IOException("声音模型压缩包不允许链接或特殊文件：$name")
                        }
                        if (entry.size > MAX_ENTRY_BYTES) {
                            throw IOException("声音模型压缩包内单个文件过大：$name")
                        }
                        val parent = canonical.parentFile ?: throw IOException("声音模型路径无效：$name")
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw IOException("无法创建声音模型子目录：$name")
                        }
                        var entryBytes = 0L
                        FileOutputStream(canonical).use { output ->
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                val read = tar.read(buffer)
                                if (read < 0) break
                                entryBytes += read
                                totalBytes += read
                                if (entryBytes > MAX_ENTRY_BYTES) {
                                    throw IOException("声音模型压缩包内单个文件超过解压限制：$name")
                                }
                                if (totalBytes > MAX_UNPACKED_BYTES) {
                                    throw IOException("声音模型压缩包解压后总体积超过限制")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        } catch (t: IOException) {
            throw t
        } catch (t: Throwable) {
            throw IOException("声音模型压缩包解压失败：${t.message ?: t.javaClass.simpleName}", t)
        }
        if (entries == 0) throw IOException("声音模型压缩包为空")
    }
}
