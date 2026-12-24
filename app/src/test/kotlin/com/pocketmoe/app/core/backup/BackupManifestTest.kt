package com.pocketmoe.app.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupManifestTest {

    private fun assertFormatError(text: String, hint: String) {
        try {
            BackupManifestCodec.decode(text)
        } catch (e: BackupFormatException) {
            assertTrue("错误信息应为中文：${e.message}", e.message.orEmpty().isNotEmpty())
            return
        }
        fail("应抛出 BackupFormatException：$hint")
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val manifest = BackupManifest(
            schemaVersion = BackupManifestCodec.SUPPORTED_SCHEMA,
            appVersion = "0.1.1",
            createdAt = 1_700_000_000_000L,
            entries = listOf(
                BackupEntry(
                    path = "data/settings.json",
                    sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    size = 3L,
                ),
                BackupEntry(
                    path = "data/knowledge/files/附件 说明.md",
                    sha256 = "0".repeat(64),
                    size = 0L,
                ),
            ),
            includeKnowledgeOriginals = false,
            includeAttachments = true,
        )

        val text = BackupManifestCodec.encode(manifest)
        assertTrue(text.contains("\"schemaVersion\""))
        assertTrue(text.contains("\"entries\""))
        assertTrue(text.contains("\"sha256\""))

        val decoded = BackupManifestCodec.decode(text)
        assertEquals(manifest, decoded)
        assertEquals(2, decoded.entries.size)
        assertEquals("data/settings.json", decoded.entries[0].path)
        assertEquals(3L, decoded.entries[0].size)
        assertEquals(false, decoded.includeKnowledgeOriginals)
        assertEquals(true, decoded.includeAttachments)
    }

    @Test
    fun encodeEmptyEntriesRoundTrip() {
        val manifest = BackupManifest(
            appVersion = "0.1.1",
            createdAt = 1L,
            entries = emptyList(),
        )
        val decoded = BackupManifestCodec.decode(BackupManifestCodec.encode(manifest))
        assertEquals(manifest, decoded)
        assertTrue(decoded.entries.isEmpty())
        assertEquals(BackupManifestCodec.SUPPORTED_SCHEMA, decoded.schemaVersion)
    }

    @Test
    fun decodeRejectsInvalidJson() {
        assertFormatError("", "空字符串")
        assertFormatError("不是 JSON", "普通文本")
        assertFormatError("{not json", "不完整的 JSON 对象")
        assertFormatError("[]", "根节点是数组")
        assertFormatError("\"text\"", "根节点是字符串")
        assertFormatError("null", "根节点是 null")
    }

    @Test
    fun decodeRejectsMissingFields() {
        assertFormatError(
            """{"appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "缺少 schemaVersion",
        )
        assertFormatError(
            """{"schemaVersion":1,"createdAt":1,"entries":[]}""",
            "缺少 appVersion",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","entries":[]}""",
            "缺少 createdAt",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1}""",
            "缺少 entries",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"sha256":"ab","size":1}]}""",
            "条目缺少 path",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","size":1}]}""",
            "条目缺少 sha256",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","sha256":"ab"}]}""",
            "条目缺少 size",
        )
    }

    @Test
    fun decodeRejectsUnsupportedSchemaVersion() {
        assertFormatError(
            """{"schemaVersion":2,"appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "schemaVersion=2",
        )
        assertFormatError(
            """{"schemaVersion":0,"appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "schemaVersion=0",
        )
        assertFormatError(
            """{"schemaVersion":-1,"appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "schemaVersion=-1",
        )
        assertFormatError(
            """{"schemaVersion":"1","appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "schemaVersion 是字符串",
        )
    }

    @Test
    fun decodeRejectsInvalidEntryValues() {
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":"oops"}""",
            "entries 不是数组",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":["oops"]}""",
            "条目不是对象",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"","sha256":"ab","size":1}]}""",
            "path 为空",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","sha256":"","size":1}]}""",
            "sha256 为空",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","sha256":"ab","size":-1}]}""",
            "size 为负数",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","sha256":"ab","size":1.5}]}""",
            "size 不是整数",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":123,"sha256":"ab","size":1}]}""",
            "path 不是字符串",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":111,"createdAt":1,"entries":[]}""",
            "appVersion 不是字符串",
        )
    }

    @Test
    fun decodeAcceptsLongAndIntegralDoubleNumbers() {
        // MiniJson 把整数解析为 Long、带小数点的数字解析为 Double；两种形式都应接受。
        val withLong =
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1700000000000,""" +
                """"entries":[{"path":"data/a.txt","sha256":"abc","size":10}],""" +
                """"includeKnowledgeOriginals":false,"includeAttachments":false}"""
        val longManifest = BackupManifestCodec.decode(withLong)
        assertEquals(1_700_000_000_000L, longManifest.createdAt)
        assertEquals(10L, longManifest.entries.single().size)
        assertEquals(false, longManifest.includeKnowledgeOriginals)
        assertEquals(false, longManifest.includeAttachments)

        val withDouble =
            """{"schemaVersion":1.0,"appVersion":"0.1.1","createdAt":1700000000000.0,""" +
                """"entries":[{"path":"data/a.txt","sha256":"abc","size":10.0}]}"""
        val doubleManifest = BackupManifestCodec.decode(withDouble)
        assertEquals(1_700_000_000_000L, doubleManifest.createdAt)
        assertEquals(10L, doubleManifest.entries.single().size)
        // 两个可选开关缺省为 true。
        assertEquals(true, doubleManifest.includeKnowledgeOriginals)
        assertEquals(true, doubleManifest.includeAttachments)
    }

    @Test
    fun decodeRejectsFractionalNumbersForIntegerFields() {
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1.5,"entries":[]}""",
            "createdAt 是小数",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[{"path":"a.txt","sha256":"ab","size":1.25}]}""",
            "size 是小数",
        )
        assertFormatError(
            """{"schemaVersion":1.5,"appVersion":"0.1.1","createdAt":1,"entries":[]}""",
            "schemaVersion 是小数",
        )
    }

    @Test
    fun decodeRejectsNonBooleanOptionalFlags() {
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[],"includeAttachments":"yes"}""",
            "includeAttachments 不是布尔值",
        )
        assertFormatError(
            """{"schemaVersion":1,"appVersion":"0.1.1","createdAt":1,"entries":[],"includeKnowledgeOriginals":1}""",
            "includeKnowledgeOriginals 不是布尔值",
        )
    }
}
