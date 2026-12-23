package com.pocketmoe.app.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AttachmentRulesTest {
    @Test
    fun classifiesTextCodeAndDocx() {
        assertEquals(AttachmentKind.TEXT, AttachmentRules.classify("notes.md", "text/markdown"))
        assertEquals(AttachmentKind.TEXT, AttachmentRules.classify("data.json", "application/json"))
        assertEquals(AttachmentKind.TEXT, AttachmentRules.classify("main.rs", "application/octet-stream"))
        assertEquals(AttachmentKind.TEXT, AttachmentRules.classify("plain", "text/plain"))
        assertEquals(AttachmentKind.DOCX, AttachmentRules.classify("report.docx", "application/octet-stream"))
        assertEquals(AttachmentKind.IMAGE, AttachmentRules.classify("photo.jpg", "image/jpeg"))
        assertEquals(AttachmentKind.IMAGE, AttachmentRules.classify("scan", "image/png"))
        assertNull(AttachmentRules.classify("archive.zip", "application/zip"))
    }

    @Test
    fun detectsBinaryContentAndTruncates() {
        assertTrue(AttachmentRules.looksBinary("abc\u0000def"))
        assertFalse(AttachmentRules.looksBinary("line1\nline2\tvalue"))

        val long = "a".repeat(50)
        val truncated = AttachmentRules.truncate(long, maxChars = 10)
        assertTrue(truncated.startsWith("a".repeat(10)))
        assertTrue(truncated.contains("已截断"))
    }

    @Test
    fun extractsTextAndEntitiesFromDocx() {
        val document = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document><w:body>
              <w:p><w:r><w:t>Hello &amp; world</w:t></w:r></w:p>
              <w:p><w:r><w:t>第二段</w:t></w:r><w:r><w:tab/><w:t>tab</w:t></w:r></w:p>
            </w:body></w:document>
        """.trimIndent()
        val bytes = zipWith("word/document.xml", document)
        val text = AttachmentRules.extractDocx(bytes)
        assertTrue(text.contains("Hello & world"))
        assertTrue(text.contains("第二段"))
        assertTrue(text.contains("\ttab"))
        assertEquals(2, text.lines().count { it.isNotBlank() })
    }

    @Test
    fun rejectsZipWithoutDocumentXml() {
        val bytes = zipWith("word/other.xml", "<x/>")
        var failed = false
        try {
            AttachmentRules.extractDocx(bytes)
        } catch (_: AttachmentException) {
            failed = true
        }
        assertTrue(failed)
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
