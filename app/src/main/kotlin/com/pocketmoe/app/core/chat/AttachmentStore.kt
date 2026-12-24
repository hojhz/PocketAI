package com.pocketmoe.app.core.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipInputStream

enum class AttachmentKind {
    TEXT,
    DOCX,
    IMAGE,
}

data class ChatAttachment(
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String,
    val kind: AttachmentKind,
    val extractedText: String = "",
)

class AttachmentException(message: String) : Exception(message)

object AttachmentRules {
    const val MAX_FILE_BYTES: Long = 8L * 1024 * 1024
    const val MAX_IMAGE_BYTES: Long = 16L * 1024 * 1024
    const val MAX_TEXT_CHARS: Int = 20_000
    private const val MAX_DOCX_XML_BYTES = 32 * 1024 * 1024
    private const val MAX_DOCX_ENTRIES = 5_000

    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "csv", "tsv", "xml", "html", "htm", "css",
        "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "kts", "java", "c", "h", "cc",
        "cpp", "hpp", "cs", "rs", "go", "py", "rb", "php", "sh", "bash", "zsh", "ps1",
        "bat", "cmd", "yml", "yaml", "toml", "ini", "cfg", "conf", "log", "sql",
        "gradle", "properties", "srt", "vtt", "tex", "rst", "adoc",
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    fun classify(displayName: String, mimeType: String): AttachmentKind? {
        val extension = displayName.substringAfterLast('.', "").lowercase()
        if (extension in IMAGE_EXTENSIONS) return AttachmentKind.IMAGE
        if (mimeType.startsWith("image/", ignoreCase = true)) return AttachmentKind.IMAGE
        if (extension == "docx") return AttachmentKind.DOCX
        if (extension in TEXT_EXTENSIONS) return AttachmentKind.TEXT
        if (mimeType.startsWith("text/", ignoreCase = true)) return AttachmentKind.TEXT
        if (mimeType.equals("application/json", ignoreCase = true) ||
            mimeType.equals("application/xml", ignoreCase = true)
        ) {
            return AttachmentKind.TEXT
        }
        return null
    }

    fun looksBinary(text: String): Boolean {
        if (text.isEmpty()) return false
        var control = 0
        val sample = minOf(text.length, 4096)
        for (i in 0 until sample) {
            val code = text[i].code
            if (code == 0) return true
            if (code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0D) control += 1
        }
        return control * 100 > sample
    }

    fun truncate(text: String, maxChars: Int = MAX_TEXT_CHARS): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")
        return if (normalized.length <= maxChars) {
            normalized
        } else {
            normalized.take(maxChars) + "\n…（文件已截断，仅保留前 $maxChars 字符）"
        }
    }

    /** Extracts visible paragraph text from word/document.xml without external XML libraries. */
    fun extractDocx(bytes: ByteArray): String {
        var xml: ByteArray? = null
        var entries = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += 1
                if (entries > MAX_DOCX_ENTRIES) throw AttachmentException("docx 文档内部条目过多")
                if (entry.isDirectory) continue
                if (entry.name == "word/document.xml") {
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        if (output.size() + read > MAX_DOCX_XML_BYTES) {
                            throw AttachmentException("docx 文档正文过大")
                        }
                        output.write(buffer, 0, read)
                    }
                    xml = output.toByteArray()
                    break
                }
            }
        }
        val document = xml ?: throw AttachmentException("不是有效的 docx 文档（缺少 word/document.xml）")
        return stripWordXml(String(document, Charsets.UTF_8))
    }

    private fun stripWordXml(xml: String): String {
        val out = StringBuilder(xml.length / 2)
        var index = 0
        while (index < xml.length) {
            if (xml[index] == '<') {
                val end = xml.indexOf('>', index)
                if (end < 0) break
                val tag = xml.substring(index + 1, end)
                val closing = tag.startsWith("/")
                val name = tag.removePrefix("/").substringBefore(' ').substringBefore('/')
                when {
                    name == "w:p" && closing -> out.append('\n')
                    name == "w:tab" -> out.append('\t')
                    name == "w:br" || name == "w:cr" -> out.append('\n')
                    name == "w:tc" && closing -> out.append('\t')
                }
                index = end + 1
            } else {
                val next = xml.indexOf('<', index).let { if (it < 0) xml.length else it }
                out.append(unescapeXml(xml.substring(index, next)))
                index = next
            }
        }
        return out.toString()
            .replace(Regex("\n{3,}"), "\n\n")
            .replace(Regex("[ \\t]+\n"), "\n")
            .trim()
    }

    private fun unescapeXml(text: String): String {
        if ('&' !in text) return text
        val decoded = text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
        return Regex("&#(x?)([0-9A-Fa-f]+);").replace(decoded) { match ->
            val radix = if (match.groupValues[1].isEmpty()) 10 else 16
            val value = match.groupValues[2].toIntOrNull(radix)
            if (value != null && value in 0..0x10FFFF) String(Character.toChars(value)) else match.value
        }
    }
}

/**
 * Copies user-selected documents into app cache and turns them into text that
 * can be prepended to a chat turn. Files never leave the device.
 */
class AttachmentStore(context: Context) {
    private val directory: File = File(context.cacheDir, "attachments").also { it.mkdirs() }
    private val resolver = context.contentResolver

    fun import(uri: Uri): ChatAttachment {
        val name = queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "attachment.txt"
        val mimeType = resolver.getType(uri).orEmpty()
        val kind = AttachmentRules.classify(name, mimeType)
            ?: throw AttachmentException(
                "暂不支持这种文件：目前支持 txt/md/json/csv/代码等文本文件、.docx 文档和常见图片",
            )
        val limit = if (kind == AttachmentKind.IMAGE) {
            AttachmentRules.MAX_IMAGE_BYTES
        } else {
            AttachmentRules.MAX_FILE_BYTES
        }
        val extension = name.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(8)
        val id = UUID.randomUUID().toString()
        val target = File(directory, if (extension.isNotEmpty()) "$id.$extension" else id)
        var total = 0L
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("无法打开所选文件")
            input.use { source ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) {
                            throw AttachmentException(
                                "文件过大，单个附件最大 ${limit / (1024 * 1024)} MB",
                            )
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (total == 0L) throw AttachmentException("文件为空")
            val copy = ChatAttachment(id, name, mimeType, total, target.absolutePath, kind)
            if (kind == AttachmentKind.IMAGE) return copy
            return copy.copy(extractedText = readContent(copy))
        } catch (t: Throwable) {
            target.delete()
            if (t is AttachmentException || t is IOException) throw t
            throw IOException("读取附件失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    fun readContent(attachment: ChatAttachment): String {
        val file = File(attachment.localPath)
        if (!file.isFile) throw AttachmentException("附件已不存在：${attachment.name}")
        return when (attachment.kind) {
            AttachmentKind.TEXT -> {
                val text = file.readText(Charsets.UTF_8)
                if (AttachmentRules.looksBinary(text)) {
                    throw AttachmentException("文件看起来是二进制内容：${attachment.name}")
                }
                AttachmentRules.truncate(text)
            }
            AttachmentKind.DOCX -> AttachmentRules.truncate(AttachmentRules.extractDocx(file.readBytes()))
            AttachmentKind.IMAGE -> ""
        }
    }

    /**
     * Imports an existing app-owned file (for example a camera capture in
     * cacheDir/camera) by copying it into the attachment directory.
     */
    fun importFromFile(file: File, name: String): ChatAttachment {
        if (!file.isFile) throw AttachmentException("文件不存在：$name")
        val size = file.length()
        if (size <= 0L) throw AttachmentException("文件为空")
        if (size > AttachmentRules.MAX_IMAGE_BYTES) throw AttachmentException("文件过大")
        val extension = name.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(8)
        val id = UUID.randomUUID().toString()
        val target = File(directory, if (extension.isNotEmpty()) "$id.$extension" else id)
        try {
            file.copyTo(target, overwrite = true)
            val kind = AttachmentRules.classify(name, "")
                ?: AttachmentKind.TEXT
            val copy = ChatAttachment(
                id = id,
                name = name,
                mimeType = if (kind == AttachmentKind.IMAGE) "image/*" else "",
                sizeBytes = size,
                localPath = target.absolutePath,
                kind = kind,
            )
            if (kind == AttachmentKind.IMAGE) return copy
            return copy.copy(extractedText = readContent(copy))
        } catch (t: Throwable) {
            target.delete()
            if (t is AttachmentException || t is IOException) throw t
            throw IOException("读取附件失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    fun promptBlock(attachments: List<ChatAttachment>): String {
        if (attachments.isEmpty()) return ""
        return attachments.mapIndexed { index, attachment ->
            if (attachment.kind == AttachmentKind.IMAGE) {
                "【附件 ${index + 1}：${attachment.name}（图片）】\n【图片：${attachment.name}】"
            } else {
                "【附件 ${index + 1}：${attachment.name}】\n${attachment.extractedText}"
            }
        }.joinToString("\n\n")
    }

    fun delete(attachment: ChatAttachment) {
        File(attachment.localPath).delete()
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            } else {
                null
            }
        }
    } catch (_: Throwable) {
        null
    }
}
