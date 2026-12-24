package com.pocketmoe.app.core.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KnowledgeTextTest {
    @Test
    fun extractsTxtWithBomNulAndBlankLines() {
        val raw = "\uFEFF第一行\r\n第二行\r\n\r\n\r\n\r\n第二段\u0000 end"
        val text = KnowledgeText.extract("notes.txt", "text/plain", raw.toByteArray(Charsets.UTF_8))
        assertEquals("第一行\n第二行\n\n第二段 end", text)
    }

    @Test
    fun extractsMarkdownByExtensionOrMime() {
        val markdown = "# 标题\n\n正文 **加粗**"
        assertEquals(
            markdown,
            KnowledgeText.extract(
                "readme.MD",
                "application/octet-stream",
                markdown.toByteArray(Charsets.UTF_8),
            ),
        )
        assertEquals(
            "no extension body",
            KnowledgeText.extract(
                "README",
                "text/markdown; charset=utf-8",
                "no extension body".toByteArray(Charsets.UTF_8),
            ),
        )
    }

    @Test
    fun extractsHtmlWithoutScriptsStylesAndDecodesEntities() {
        val html = """
            <html><head><style>body{color:red}</style><script>alert('x')</script></head>
            <body><h1>标题&amp;副标题</h1><p>第一段<br>第二行</p>
            <p>包含 &lt;标签&gt; 和 &#39;引号&#39; 以及 &#x4E2D; 和 &nbsp;空格</p>
            <table><tr><td>甲</td><td>乙</td></tr></table>
            <noscript>请开启 JS</noscript></body></html>
        """.trimIndent()
        val text = KnowledgeText.extract("page.html", "text/html", html.toByteArray(Charsets.UTF_8))

        assertFalse(text.contains("alert"))
        assertFalse(text.contains("color:red"))
        assertFalse(text.contains("请开启"))
        assertTrue(text.contains("标题&副标题"))
        assertTrue(text.contains("第一段\n第二行"))
        assertTrue(text.contains("<标签>"))
        assertTrue(text.contains("'引号'"))
        assertTrue(text.contains("中"))
        assertTrue(text.contains("甲\t乙"))
        assertFalse(text.contains("&lt;"))
        assertFalse(text.contains("&nbsp;"))
    }

    @Test
    fun decodesDecimalAndHexEntitiesAndUnclosedScript() {
        val html = "<p>&#20013;&#x6587;</p><script>var hidden = 1;"
        val text = KnowledgeText.extract("a.htm", "application/octet-stream", html.toByteArray(Charsets.UTF_8))
        assertEquals("中文", text)
    }

    @Test
    fun rejectsUnsupportedTypes() {
        assertFalse(KnowledgeText.isSupported("photo.png", "image/png"))
        assertFalse(KnowledgeText.isSupported("report.pdf", "application/pdf"))
        assertTrue(KnowledgeText.isSupported("a.TXT", ""))
        assertTrue(KnowledgeText.isSupported("noext", "text/plain"))
        assertTrue(KnowledgeText.isSupported("x.docx", "application/octet-stream"))
        assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("photo.png", "image/png", byteArrayOf(1, 2, 3))
        }
        assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("archive.zip", "application/zip", "not a zip".toByteArray())
        }
    }

    @Test
    fun rejectsEmptyTextAndBinaryText() {
        val empty = assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("empty.txt", "text/plain", ByteArray(0))
        }
        assertEquals("文档没有可提取的文本", empty.message)

        val blank = assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("blank.md", "text/markdown", "  \n\n\t  ".toByteArray(Charsets.UTF_8))
        }
        assertEquals("文档没有可提取的文本", blank.message)

        val binary = ByteArray(2048) { 0x01 }
        assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("binary.txt", "text/plain", binary)
        }
    }

    @Test
    fun extractsChineseParagraphsFromMinimalDocx() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>第一段：本地知识库</w:t></w:r></w:p>
                <w:p><w:r><w:t>第二段 &amp; 内容</w:t></w:r><w:r><w:tab/><w:t>制表</w:t></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>单元格</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val bytes = zipWith("word/document.xml", xml)
        val text = KnowledgeText.extract("报告.DOCX", "application/octet-stream", bytes)

        assertTrue(text.contains("第一段：本地知识库"))
        assertTrue(text.contains("第二段 & 内容"))
        assertTrue(text.contains("\t制表"))
        assertTrue(text.contains("单元格"))
        assertEquals(3, text.lines().count { it.isNotBlank() })
    }

    @Test
    fun rejectsDocxWithoutDocumentXml() {
        val bytes = zipWith("word/other.xml", "<x/>")
        assertThrows(KnowledgeException::class.java) {
            KnowledgeText.extract("bad.docx", "application/octet-stream", bytes)
        }
    }

    @Test
    fun normalizesExtension() {
        assertEquals("txt", KnowledgeText.normalizeExtension("A.TXT"))
        assertEquals("md", KnowledgeText.normalizeExtension("docs/readme.Md"))
        assertEquals("docx", KnowledgeText.normalizeExtension("C:\\tmp\\report.DOCX"))
        assertEquals("", KnowledgeText.normalizeExtension("noext"))
        assertEquals("", KnowledgeText.normalizeExtension(""))
    }

    private fun zipWith(name: String, content: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return output.toByteArray()
    }
}
