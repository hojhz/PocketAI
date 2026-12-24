package com.pocketmoe.app.core.rag

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/** 知识库文档提取/校验失败。message 为可直接展示的中文错误。 */
class KnowledgeException(message: String) : Exception(message)

/**
 * 纯 Kotlin 文档文本提取器：支持 txt/md/markdown/html/htm/docx。
 * 只依赖 JDK（java.util.zip 解析 docx），不依赖 Android API 与 org.json。
 */
object KnowledgeText {
    /** 单个文档最大字节数（32 MB）。 */
    const val MAX_FILE_BYTES = 32L * 1024 * 1024

    private const val MAX_DOCX_ENTRIES = 5_000
    private const val MAX_DOCX_XML_BYTES = 32 * 1024 * 1024

    private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown")
    private val HTML_EXTENSIONS = setOf("html", "htm")
    private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private val TEXT_MIMES = setOf("text/plain", "text/markdown", "text/x-markdown")

    private enum class Kind { TEXT, HTML, DOCX }

    private val COMMENT_REGEX = Regex("(?s)<!--.*?-->")
    private val SCRIPT_PAIRED_REGEX =
        Regex("(?is)<(script|style|noscript)\\b[^>]*>.*?</\\1\\s*>")
    private val SCRIPT_UNCLOSED_REGEX = Regex("(?is)<(script|style|noscript)\\b[^>]*>.*$")
    private val BLOCK_TAG_REGEX = Regex(
        "(?i)</?(?:p|div|br|li|h[1-6]|tr|table|thead|tbody|tfoot|ul|ol|section|article|" +
            "header|footer|blockquote|pre|hr|dl|dt|dd)\\b[^>]*>",
    )
    private val CELL_OPEN_REGEX = Regex("(?i)<(?:td|th)\\b[^>]*>")
    private val CELL_CLOSE_REGEX = Regex("(?i)</(?:td|th)\\s*>")
    private val DECLARATION_REGEX = Regex("(?is)<![^>]*>")
    private val ANY_TAG_REGEX = Regex("(?s)<[^>]*>")
    private val ENTITY_REGEX = Regex("&(#[xX][0-9a-fA-F]+|#[0-9]+|[A-Za-z][A-Za-z0-9]{0,31});")
    private val TRAILING_SPACE_REGEX = Regex("[\\t ]+\\n")
    private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

    private val NAMED_ENTITIES = mapOf(
        "lt" to "<",
        "gt" to ">",
        "amp" to "&",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "mdash" to "—",
        "ndash" to "–",
        "hellip" to "…",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "copy" to "©",
        "reg" to "®",
        "middot" to "·",
        "bull" to "•",
    )

    /** 小写扩展名（不含点）；无扩展名返回空串。 */
    fun normalizeExtension(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot < 0) return ""
        return base.substring(dot + 1).lowercase(Locale.ROOT)
    }

    /** 扩展名或 MIME 任一命中支持列表即返回 true（忽略大小写）。 */
    fun isSupported(name: String, mimeType: String): Boolean = kindOf(name, mimeType) != null

    /**
     * 提取纯文本。
     *
     * @throws KnowledgeException 文件超限、类型不支持、内容为二进制、解析失败或没有可提取文本。
     */
    fun extract(name: String, mimeType: String, bytes: ByteArray): String {
        if (bytes.size.toLong() > MAX_FILE_BYTES) {
            throw KnowledgeException("文件过大，单个文档最大 ${MAX_FILE_BYTES / (1024 * 1024)} MB")
        }
        val kind = kindOf(name, mimeType)
            ?: throw KnowledgeException("暂不支持这种文件：目前支持 TXT、Markdown、DOCX、HTML")
        val raw = try {
            when (kind) {
                Kind.TEXT -> extractPlain(bytes)
                Kind.HTML -> extractHtml(bytes)
                Kind.DOCX -> extractDocx(bytes)
            }
        } catch (e: KnowledgeException) {
            throw e
        } catch (t: Throwable) {
            throw KnowledgeException("解析文档失败：${t.message ?: t.javaClass.simpleName}")
        }
        val text = normalizeText(raw)
        if (text.isBlank()) throw KnowledgeException("文档没有可提取的文本")
        return text
    }

    private fun kindOf(name: String, mimeType: String): Kind? {
        val extension = normalizeExtension(name)
        when {
            extension in TEXT_EXTENSIONS -> return Kind.TEXT
            extension in HTML_EXTENSIONS -> return Kind.HTML
            extension == "docx" -> return Kind.DOCX
        }
        val mime = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            mime in TEXT_MIMES -> Kind.TEXT
            mime == "text/html" -> Kind.HTML
            mime == DOCX_MIME -> Kind.DOCX
            else -> null
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        var text = String(bytes, Charsets.UTF_8)
        if (text.startsWith("\uFEFF")) text = text.substring(1)
        text = text.replace("\u0000", "")
        return text.replace("\r\n", "\n").replace('\r', '\n')
    }

    private fun extractPlain(bytes: ByteArray): String {
        val text = decodeUtf8(bytes)
        if (looksBinary(text)) {
            throw KnowledgeException("文件看起来是二进制内容，无法作为文本读取")
        }
        return text
    }

    /** 采样前 4096 字符，控制字符占比超过 1% 视为二进制。 */
    private fun looksBinary(text: String): Boolean {
        if (text.isEmpty()) return false
        val sample = minOf(text.length, 4096)
        var control = 0
        for (i in 0 until sample) {
            val code = text[i].code
            if (code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0D) control += 1
        }
        return control * 100 > sample
    }

    private fun extractHtml(bytes: ByteArray): String {
        var html = decodeUtf8(bytes)
        html = COMMENT_REGEX.replace(html, " ")
        // 去掉 script/style/noscript 内容（含未闭合的情况）
        html = SCRIPT_PAIRED_REGEX.replace(html, " ")
        html = SCRIPT_UNCLOSED_REGEX.replace(html, " ")
        // 块级标签换行，表格单元格用制表符
        html = BLOCK_TAG_REGEX.replace(html, "\n")
        html = CELL_OPEN_REGEX.replace(html, "\t")
        html = CELL_CLOSE_REGEX.replace(html, "")
        // 注释/doctype/CDATA 与剩余行内标签
        html = DECLARATION_REGEX.replace(html, " ")
        html = ANY_TAG_REGEX.replace(html, "")
        return decodeEntities(html)
    }

    private fun decodeEntities(text: String): String {
        if ('&' !in text) return text
        return ENTITY_REGEX.replace(text) { match ->
            val body = match.groupValues[1]
            when {
                body.startsWith("#x") || body.startsWith("#X") -> {
                    val value = body.substring(2).toIntOrNull(16)
                    codePointToString(value) ?: match.value
                }
                body.startsWith("#") -> {
                    val value = body.substring(1).toIntOrNull(10)
                    codePointToString(value) ?: match.value
                }
                else -> NAMED_ENTITIES[body.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    private fun codePointToString(value: Int?): String? {
        if (value == null || value <= 0 || value > 0x10FFFF) return null
        if (value in 0xD800..0xDFFF) return null
        return String(Character.toChars(value))
    }

    private fun extractDocx(bytes: ByteArray): String {
        var xml: ByteArray? = null
        var entries = 0
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries += 1
                    if (entries > MAX_DOCX_ENTRIES) throw KnowledgeException("docx 文档内部条目过多")
                    if (entry.isDirectory) continue
                    if (entry.name == "word/document.xml") {
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            if (output.size() + read > MAX_DOCX_XML_BYTES) {
                                throw KnowledgeException("docx 文档正文过大")
                            }
                            output.write(buffer, 0, read)
                        }
                        xml = output.toByteArray()
                        break
                    }
                }
            }
        } catch (e: KnowledgeException) {
            throw e
        } catch (t: Throwable) {
            throw KnowledgeException(
                "不是有效的 docx 文档：${t.message ?: t.javaClass.simpleName}",
            )
        }
        val document = xml
            ?: throw KnowledgeException("不是有效的 docx 文档（缺少 word/document.xml）")
        return stripWordXml(String(document, Charsets.UTF_8))
    }

    /** 从 word/document.xml 中提取文本节点，并按段落/制表符/换行/单元格重建纯文本。 */
    private fun stripWordXml(xml: String): String {
        val out = StringBuilder(xml.length / 2)
        var index = 0
        while (index < xml.length) {
            if (xml[index] == '<') {
                val end = xml.indexOf('>', index)
                if (end < 0) break
                val tag = xml.substring(index + 1, end)
                val closing = tag.startsWith("/")
                val name = tag.removePrefix("/")
                    .substringBefore(' ')
                    .substringBefore('/')
                    .substringBefore('\t')
                    .substringBefore('\n')
                    .substringBefore('\r')
                when {
                    name == "w:p" && closing -> out.append('\n')
                    name == "w:tab" -> out.append('\t')
                    name == "w:br" || name == "w:cr" -> out.append('\n')
                    name == "w:tc" && closing -> out.append('\t')
                }
                index = end + 1
            } else {
                val next = xml.indexOf('<', index).let { if (it < 0) xml.length else it }
                out.append(decodeEntities(xml.substring(index, next)))
                index = next
            }
        }
        return out.toString()
    }

    /** 统一换行、去行尾空白与 NBSP、合并多余空行并 trim。 */
    private fun normalizeText(raw: String): String {
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')
        text = text.replace('\u00A0', ' ')
        text = TRAILING_SPACE_REGEX.replace(text, "\n")
        text = MULTI_NEWLINE_REGEX.replace(text, "\n\n")
        return text.trim()
    }
}
