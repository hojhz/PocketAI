package com.pocketmoe.app.core.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 解包安全上限，默认与需求文档约定一致。 */
data class ArchiveLimits(
    val maxEntries: Int = 5000,
    val maxTotalBytes: Long = 512L * 1024 * 1024,
    val maxEntryBytes: Long = 128L * 1024 * 1024,
)

/**
 * 解包结果。
 *
 * @property manifest 备份包内校验通过的清单。
 * @property entryCount 实际解出的数据文件数（不含 `manifest.json` 与目录条目）。
 * @property totalBytes 实际解出的数据文件总字节数（不含 `manifest.json`）。
 */
data class UnpackedArchive(
    val manifest: BackupManifest,
    val entryCount: Int,
    val totalBytes: Long,
)

/**
 * 备份 ZIP 的打包与解包。
 *
 * 纯 JVM 实现（`java.util.zip` + `java.io`），不依赖任何 Android API，可在 JVM 单测中直接使用。
 * 威胁模型：ZIP 内所有条目名与内容都是不可信输入——
 * 拒绝路径穿越/绝对路径/盘符/空字节、拒绝可执行或二进制扩展名、限制条目数与解压后大小
 * （边读边计数，不信任 ZIP 头里声明的尺寸）、解包后按清单逐项校验大小与 SHA-256，
 * 并拒绝清单未列出的额外文件。任何失败都会清理 [unpack] 目标目录中已解出的内容。
 */
object BackupArchive {
    /** 清单在 ZIP 中的固定路径（根目录）。 */
    const val MANIFEST_NAME: String = "manifest.json"

    private const val BUFFER_BYTES = 64 * 1024
    private const val HEX_DIGITS = "0123456789abcdef"

    /** 禁止出现在备份包中的可执行/二进制扩展名（小写比较）。 */
    private val BLOCKED_EXTENSIONS = setOf(
        "apk", "dex", "so", "jar", "exe", "dll", "sh", "bat", "cmd", "ps1", "msi", "class",
    )

    /** Windows 盘符前缀，如 `C:`。 */
    private val DRIVE_LETTER = Regex("^[A-Za-z]:")

    /**
     * 校验 ZIP 条目路径是否安全。
     *
     * 规则：
     * - 空路径、包含 NUL 字符 → 拒绝；
     * - 绝对路径（以 `/`、`\` 开头或盘符开头）→ 拒绝；
     * - 反斜杠一律视作 `/` 后再检查，包含 `..` 或 `.` 段、空路径段 → 拒绝；
     * - 扩展名（小写）命中 apk/dex/so/jar/exe/dll/sh/bat/cmd/ps1/msi/class → 拒绝；
     * - 中文文件名与普通文件名允许。
     *
     * @return 中文错误信息；路径安全时返回 `null`。
     */
    fun validateEntryPath(path: String): String? {
        if (path.isEmpty()) return "备份包条目路径为空"
        if (path.indexOf('\u0000') >= 0) return "备份包条目路径包含非法字符"
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith("/")) return "备份包条目路径不能是绝对路径：$path"
        if (DRIVE_LETTER.containsMatchIn(normalized)) return "备份包条目路径不能包含盘符：$path"
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return "备份包条目路径包含上级目录穿越：$path"
        if (segments.any { it == "." }) return "备份包条目路径包含当前目录段：$path"
        if (segments.any { it.isEmpty() }) return "备份包条目路径包含空路径段：$path"
        if (segments.any { ':' in it }) return "备份包条目路径包含非法字符：$path"
        val fileName = segments.last()
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension in BLOCKED_EXTENSIONS) {
            return "备份包不允许包含可执行或二进制程序文件：$path"
        }
        return null
    }

    /**
     * 把 [stagingDir] 下所有普通文件打包为 ZIP，并在最后写入 `manifest.json`。
     *
     * - ZIP 条目名统一使用 `/`，不以 `/` 开头，按路径排序保证输出稳定；
     * - 根目录下已存在的 `manifest.json` 会被忽略，清单条目由实际文件重新生成；
     * - 返回的清单是传入 [manifest] 的副本，`entries` 替换为实际打包的文件条目；
     * - 不关闭调用方传入的 [output]（只 `finish` 并 `flush`）。
     *
     * @throws BackupFormatException 目录不存在或文件路径不安全（如可执行扩展名）。
     */
    fun pack(stagingDir: File, output: OutputStream, manifest: BackupManifest): BackupManifest {
        if (!stagingDir.isDirectory) throw BackupFormatException("待打包目录不存在：${stagingDir.path}")
        val root = stagingDir.absoluteFile
        val files = root.walkTopDown()
            .filter { it.isFile }
            .map { file -> file.relativeTo(root).invariantSeparatorsPath to file }
            .filter { (relative, _) -> relative != MANIFEST_NAME }
            .sortedBy { it.first }
            .toList()

        // 先校验全部路径，避免写出半个损坏的 ZIP。
        for ((relative, _) in files) {
            validateEntryPath(relative)?.let { throw BackupFormatException("待打包文件路径不安全：$it") }
        }

        val entries = ArrayList<BackupEntry>(files.size)
        val zip = ZipOutputStream(output)
        for ((relative, file) in files) {
            val size = file.length()
            val sha256 = sha256Hex(file)
            zip.putNextEntry(ZipEntry(relative))
            FileInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    zip.write(buffer, 0, read)
                }
            }
            zip.closeEntry()
            entries.add(BackupEntry(path = relative, sha256 = sha256, size = size))
        }
        val finalManifest = manifest.copy(entries = entries)
        val manifestBytes = BackupManifestCodec.encode(finalManifest).toByteArray(Charsets.UTF_8)
        zip.putNextEntry(ZipEntry(MANIFEST_NAME))
        zip.write(manifestBytes)
        zip.closeEntry()
        zip.finish()
        zip.flush()
        return finalManifest
    }

    /**
     * 把 ZIP 解包到 [targetDir] 并完整校验。
     *
     * 校验内容：条目数上限、单条目与总解压字节上限（边解压边统计）、路径安全、
     * 不允许可执行/二进制文件、必须包含合法的 `manifest.json`（可出现在 ZIP 任意顺序位置，
     * 路径必须为根目录的 `manifest.json`，不会被写到磁盘）、清单列出的每个文件必须存在且
     * 大小与 SHA-256 一致、不允许清单未列出的额外文件。支持 stored/deflate。
     *
     * 失败时删除 [targetDir] 中已解出的全部内容（保留 [targetDir] 本身），并抛出
     * [BackupFormatException]；不关闭调用方传入的 [input]。
     */
    fun unpack(
        input: InputStream,
        targetDir: File,
        limits: ArchiveLimits = ArchiveLimits(),
    ): UnpackedArchive {
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            throw BackupFormatException("无法创建解压目录：${targetDir.path}")
        }
        val rootPath = targetDir.canonicalFile.toPath()
        val buffer = ByteArray(BUFFER_BYTES)
        var seenEntries = 0
        var fileEntries = 0
        var dataBytes = 0L
        var totalBytes = 0L
        var manifest: BackupManifest? = null
        val extracted = LinkedHashMap<String, File>()
        try {
            val zip = ZipInputStream(input)
            while (true) {
                val entry = zip.nextEntry ?: break
                seenEntries += 1
                if (seenEntries > limits.maxEntries) {
                    throw BackupFormatException("备份包条目数超过限制（最多 ${limits.maxEntries} 个）")
                }
                val rawName = entry.name
                if (rawName.isNullOrEmpty()) throw BackupFormatException("备份包包含空路径条目")
                val normalized = rawName.replace('\\', '/')
                val isDirectory = entry.isDirectory || normalized.endsWith("/")
                val name = if (isDirectory) normalized.trimEnd('/') else normalized
                if (name.isEmpty()) throw BackupFormatException("备份包包含空路径条目")
                validateEntryPath(name)?.let { throw BackupFormatException(it) }
                if (isDirectory) {
                    zip.closeEntry()
                    continue
                }
                if (normalized == MANIFEST_NAME) {
                    if (manifest != null) throw BackupFormatException("备份包包含重复的 $MANIFEST_NAME")
                    val bytes = readEntryBytes(zip, rawName, buffer, limits, totalBytes)
                    totalBytes += bytes.size.toLong()
                    if (totalBytes > limits.maxTotalBytes) {
                        throw BackupFormatException("备份包解压后总体积超过限制")
                    }
                    manifest = BackupManifestCodec.decode(String(bytes, Charsets.UTF_8))
                    zip.closeEntry()
                    continue
                }
                if (extracted.containsKey(normalized)) {
                    throw BackupFormatException("备份包包含重复条目：$normalized")
                }
                val target = File(targetDir, normalized).canonicalFile
                if (target == rootPath.toFile() || !target.toPath().startsWith(rootPath)) {
                    throw BackupFormatException("备份包条目路径越界：$rawName")
                }
                val parent = target.parentFile ?: throw BackupFormatException("备份包条目路径无效：$rawName")
                if (!parent.exists() && !parent.mkdirs()) {
                    throw BackupFormatException("无法创建解压目录：${parent.path}")
                }
                var entryBytes = 0L
                FileOutputStream(target).use { output ->
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        entryBytes += read
                        if (entryBytes > limits.maxEntryBytes) {
                            throw BackupFormatException("备份包内单个文件超过解压限制：$normalized")
                        }
                        totalBytes += read
                        if (totalBytes > limits.maxTotalBytes) {
                            throw BackupFormatException("备份包解压后总体积超过限制")
                        }
                        output.write(buffer, 0, read)
                    }
                }
                zip.closeEntry()
                extracted[normalized] = target
                fileEntries += 1
                dataBytes += entryBytes
            }

            val decoded = manifest ?: throw BackupFormatException("备份包缺少 $MANIFEST_NAME，无法确认备份内容")
            verifyContents(decoded, extracted)
            return UnpackedArchive(manifest = decoded, entryCount = fileEntries, totalBytes = dataBytes)
        } catch (t: Exception) {
            cleanDirectory(targetDir)
            throw wrapFailure(t)
        }
    }

    /** 计算字节数组的 SHA-256 十六进制摘要（小写）。 */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return hex(digest)
    }

    /** 计算文件的 SHA-256 十六进制摘要（小写）。 */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
        }
        return builder.toString()
    }

    private fun readEntryBytes(
        zip: ZipInputStream,
        name: String,
        buffer: ByteArray,
        limits: ArchiveLimits,
        alreadyTotal: Long,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            entryBytes += read
            if (entryBytes > limits.maxEntryBytes) {
                throw BackupFormatException("备份包内单个文件超过解压限制：$name")
            }
            if (alreadyTotal + entryBytes > limits.maxTotalBytes) {
                throw BackupFormatException("备份包解压后总体积超过限制")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun verifyContents(manifest: BackupManifest, extracted: Map<String, File>) {
        val expected = LinkedHashMap<String, BackupEntry>()
        for (entry in manifest.entries) {
            val normalized = entry.path.replace('\\', '/')
            validateEntryPath(normalized)?.let {
                throw BackupFormatException("备份清单条目路径不合法：$it")
            }
            if (normalized == MANIFEST_NAME) {
                throw BackupFormatException("备份清单不应把 $MANIFEST_NAME 列为条目")
            }
            if (expected.put(normalized, entry) != null) {
                throw BackupFormatException("备份清单包含重复条目：$normalized")
            }
        }
        for ((path, entry) in expected) {
            val file = extracted[path]
                ?: throw BackupFormatException("备份包缺少清单列出的文件：$path")
            if (file.length() != entry.size) {
                throw BackupFormatException("文件大小校验失败：$path")
            }
            val actual = sha256Hex(file)
            if (!actual.equals(entry.sha256, ignoreCase = true)) {
                throw BackupFormatException("文件内容校验失败（SHA-256 不匹配）：$path")
            }
        }
        val extra = extracted.keys.filter { it !in expected }
        if (extra.isNotEmpty()) {
            val shown = extra.sorted().take(5).joinToString("、")
            val suffix = if (extra.size > 5) " 等共 ${extra.size} 个文件" else ""
            throw BackupFormatException("备份包包含清单未列出的文件：$shown$suffix")
        }
    }

    private fun wrapFailure(t: Exception): BackupFormatException = when (t) {
        is BackupFormatException -> t
        is IOException -> BackupFormatException("备份包已损坏或无法读取：${t.message ?: t.javaClass.simpleName}")
        is IllegalArgumentException -> BackupFormatException("备份包内容不合法：${t.message ?: t.javaClass.simpleName}")
        else -> BackupFormatException("解析备份包失败：${t.message ?: t.javaClass.simpleName}")
    }

    /** 删除目录下的全部内容，但保留目录本身。 */
    private fun cleanDirectory(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) child.deleteRecursively()
    }
}
