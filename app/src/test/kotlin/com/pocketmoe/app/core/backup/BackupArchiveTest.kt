package com.pocketmoe.app.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupArchiveTest {

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private fun writeFile(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun zipEntryNames(bytes: ByteArray): List<String> {
        val names = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names.add(entry.name)
                zip.closeEntry()
            }
        }
        return names
    }

    private fun manifestBytes(entries: List<BackupEntry>): ByteArray =
        BackupManifestCodec.encode(
            BackupManifest(appVersion = "0.1.1", createdAt = 1_700_000_000_000L, entries = entries),
        ).toByteArray(Charsets.UTF_8)

    private fun assertRejected(block: () -> Unit, hint: String) {
        try {
            block()
        } catch (e: BackupFormatException) {
            assertTrue("$hint：错误信息应为中文非空", !e.message.isNullOrBlank())
            return
        }
        fail("应抛出 BackupFormatException：$hint")
    }

    // ------------------------------------------------------------------
    // 打包 / 解包往返
    // ------------------------------------------------------------------

    @Test
    fun packAndUnpackRoundTrip() {
        val base = tempDir("pocketmoe-backup-roundtrip")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "data/settings.json"), """{"temperature":0.7}""")
            writeFile(File(staging, "data/会话/新对话.txt"), "你好，世界")
            writeFile(File(staging, "data/knowledge/files/说明.md"), "# 说明\n内容")
            val source = BackupManifest(
                appVersion = "0.1.1",
                createdAt = 1_700_000_000_000L,
                entries = emptyList(),
                includeKnowledgeOriginals = true,
                includeAttachments = false,
            )
            val archive = ByteArrayOutputStream()
            val packed = BackupArchive.pack(staging, archive, source)

            assertEquals(3, packed.entries.size)
            assertEquals(
                listOf(
                    "data/knowledge/files/说明.md",
                    "data/settings.json",
                    "data/会话/新对话.txt",
                ),
                packed.entries.map { it.path },
            )
            assertEquals("0.1.1", packed.appVersion)
            assertEquals(1_700_000_000_000L, packed.createdAt)
            assertEquals(source.includeKnowledgeOriginals, packed.includeKnowledgeOriginals)
            assertEquals(source.includeAttachments, packed.includeAttachments)
            assertTrue(packed.entries.all { it.sha256.length == 64 && it.sha256 == it.sha256.lowercase() })
            assertTrue(packed.entries.all { it.size > 0L })
            val settingsEntry = packed.entries.first { it.path == "data/settings.json" }
            assertEquals("""{"temperature":0.7}""".toByteArray(Charsets.UTF_8).size.toLong(), settingsEntry.size)
            assertEquals(BackupArchive.sha256Hex("""{"temperature":0.7}""".toByteArray()), settingsEntry.sha256)

            val archiveBytes = archive.toByteArray()
            val zipNames = zipEntryNames(archiveBytes)
            assertEquals(packed.entries.size + 1, zipNames.size)
            assertTrue(zipNames.contains("manifest.json"))

            val target = File(base, "out").apply { mkdirs() }
            val unpacked = BackupArchive.unpack(ByteArrayInputStream(archiveBytes), target)
            assertEquals(packed, unpacked.manifest)
            assertEquals(3, unpacked.entryCount)
            assertEquals(packed.entries.sumOf { it.size }, unpacked.totalBytes)
            assertEquals("""{"temperature":0.7}""", File(target, "data/settings.json").readText(Charsets.UTF_8))
            assertEquals("你好，世界", File(target, "data/会话/新对话.txt").readText(Charsets.UTF_8))
            assertEquals("# 说明\n内容", File(target, "data/knowledge/files/说明.md").readText(Charsets.UTF_8))
            assertTrue("manifest.json 不应被写入解压目录", !File(target, "manifest.json").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun packIgnoresExistingRootManifestJson() {
        val base = tempDir("pocketmoe-backup-existing-manifest")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "manifest.json"), "旧的无效清单")
            writeFile(File(staging, "data/a.txt"), "a")
            val packed = BackupArchive.pack(
                staging,
                ByteArrayOutputStream(),
                BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
            )
            assertEquals(listOf("data/a.txt"), packed.entries.map { it.path })
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun packRejectsBlockedExtensions() {
        val base = tempDir("pocketmoe-backup-blocked-pack")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "data/a.txt"), "a")
            writeFile(File(staging, "data/tool.exe"), "MZ")
            assertRejected(
                {
                    BackupArchive.pack(
                        staging,
                        ByteArrayOutputStream(),
                        BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
                    )
                },
                "打包包含 exe 应被拒绝",
            )
        } finally {
            base.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 路径校验
    // ------------------------------------------------------------------

    @Test
    fun validateEntryPathRejectsUnsafePaths() {
        val unsafe = listOf(
            "",
            "/etc/passwd",
            "\\windows\\system32\\config",
            "C:\\evil.txt",
            "c:evil.txt",
            "../evil.txt",
            "..",
            "a/../../b",
            "a\\..\\b",
            "data/../secret.txt",
            "data/./a.txt",
            "a//b.txt",
            "a\u0000b.txt",
            "data\\evil/../../evil.txt",
        )
        for (path in unsafe) {
            assertNotNull("应拒绝路径：$path", BackupArchive.validateEntryPath(path))
        }
    }

    @Test
    fun validateEntryPathRejectsExecutableExtensions() {
        val blocked = listOf(
            "evil.apk",
            "classes.dex",
            "lib/arm64-v8a/libx.so",
            "x.jar",
            "x.exe",
            "x.dll",
            "x.sh",
            "x.bat",
            "x.cmd",
            "x.ps1",
            "x.msi",
            "x.class",
            "data/TOOL.EXE",
            "data/目录/脚本.Sh",
        )
        for (path in blocked) {
            assertNotNull("应拒绝可执行扩展名：$path", BackupArchive.validateEntryPath(path))
        }
    }

    @Test
    fun validateEntryPathAllowsNormalAndChineseNames() {
        val safe = listOf(
            "manifest.json",
            "data/settings.json",
            "data/conversations.json",
            "data/selected_conversation.txt",
            "data/presets.json",
            "data/knowledge/knowledge.db",
            "data/knowledge/files/说明.md",
            "data/attachments/报告 2024.pdf",
            "data/attachments/图片.png",
            "data/notes.txt",
        )
        for (path in safe) {
            assertNull("不应拒绝路径：$path", BackupArchive.validateEntryPath(path))
        }
    }

    // ------------------------------------------------------------------
    // 非法/损坏 ZIP
    // ------------------------------------------------------------------

    @Test
    fun rejectsCorruptZip() {
        val base = tempDir("pocketmoe-backup-corrupt")
        try {
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                { BackupArchive.unpack(ByteArrayInputStream("这不是一个 zip 文件".toByteArray()), target) },
                "普通文本不是 ZIP",
            )
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsTruncatedZipAndCleansTarget() {
        val base = tempDir("pocketmoe-backup-truncated")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "data/note.txt"), "hello world")
            val archive = ByteArrayOutputStream()
            BackupArchive.pack(
                staging,
                archive,
                BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
            )
            val full = archive.toByteArray()
            val truncated = full.copyOf(full.size / 2)
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                { BackupArchive.unpack(ByteArrayInputStream(truncated), target) },
                "截断的 ZIP",
            )
            assertTrue("失败后应清理已解出的内容", target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsZipWithoutManifest() {
        val base = tempDir("pocketmoe-backup-no-manifest")
        try {
            val bytes = zipOf("data/a.txt" to "a".toByteArray())
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "缺少 manifest.json")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsInvalidManifestJsonInZip() {
        val base = tempDir("pocketmoe-backup-bad-manifest")
        try {
            val bytes = zipOf(
                "manifest.json" to "{broken".toByteArray(),
                "data/a.txt" to "a".toByteArray(),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "清单 JSON 非法")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 路径穿越与可执行文件
    // ------------------------------------------------------------------

    @Test
    fun rejectsPathTraversalZipEntry() {
        val base = tempDir("pocketmoe-backup-traversal")
        try {
            val bytes = zipOf(
                "manifest.json" to manifestBytes(emptyList()),
                "../evil.txt" to "坏内容".toByteArray(),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "../evil.txt")
            assertTrue(target.listFiles().isNullOrEmpty())
            assertTrue("不应在目标目录外写出文件", !File(base, "evil.txt").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsNestedTraversalZipEntry() {
        val base = tempDir("pocketmoe-backup-traversal-nested")
        try {
            val bytes = zipOf(
                "manifest.json" to manifestBytes(emptyList()),
                "data/../../evil.txt" to "坏内容".toByteArray(),
            )
            val target = File(base, "out/deep").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "data/../../evil.txt")
            assertTrue(target.listFiles().isNullOrEmpty())
            assertTrue(!File(base, "evil.txt").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsBackslashTraversalZipEntry() {
        val base = tempDir("pocketmoe-backup-traversal-backslash")
        try {
            val bytes = zipOf(
                "manifest.json" to manifestBytes(emptyList()),
                "data\\..\\..\\evil.txt" to "坏内容".toByteArray(),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "反斜杠穿越")
            assertTrue(target.listFiles().isNullOrEmpty())
            assertTrue(!File(base, "evil.txt").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsExecutableZipEntry() {
        val base = tempDir("pocketmoe-backup-executable")
        try {
            val content = "MZ".toByteArray()
            val bytes = zipOf(
                "manifest.json" to manifestBytes(
                    listOf(BackupEntry("data/tool.exe", BackupArchive.sha256Hex(content), content.size.toLong())),
                ),
                "data/tool.exe" to content,
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "可执行扩展名")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 大小与条目数限制
    // ------------------------------------------------------------------

    private fun buildSingleFileArchive(prefix: String, path: String, sizeBytes: Int): Pair<File, ByteArray> {
        val base = tempDir(prefix)
        val staging = File(base, "staging").apply { mkdirs() }
        val file = File(staging, path)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(sizeBytes) { (it % 251).toByte() })
        val archive = ByteArrayOutputStream()
        BackupArchive.pack(
            staging,
            archive,
            BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
        )
        base.deleteRecursively()
        return base to archive.toByteArray()
    }

    @Test
    fun rejectsTooManyEntries() {
        val base = tempDir("pocketmoe-backup-entries")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "data/a.txt"), "a")
            writeFile(File(staging, "data/b.txt"), "b")
            val archive = ByteArrayOutputStream()
            BackupArchive.pack(
                staging,
                archive,
                BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
            )
            // 2 个数据文件 + 1 个 manifest.json = 3 个条目；上限 2 应拒绝。
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                {
                    BackupArchive.unpack(
                        ByteArrayInputStream(archive.toByteArray()),
                        target,
                        ArchiveLimits(maxEntries = 2),
                    )
                },
                "条目数超限",
            )
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun acceptsExactlyAtEntryLimit() {
        val base = tempDir("pocketmoe-backup-entries-ok")
        try {
            val staging = File(base, "staging").apply { mkdirs() }
            writeFile(File(staging, "data/a.txt"), "a")
            val archive = ByteArrayOutputStream()
            BackupArchive.pack(
                staging,
                archive,
                BackupManifest(appVersion = "0.1.1", createdAt = 1L, entries = emptyList()),
            )
            val target = File(base, "out").apply { mkdirs() }
            val unpacked = BackupArchive.unpack(
                ByteArrayInputStream(archive.toByteArray()),
                target,
                ArchiveLimits(maxEntries = 2),
            )
            assertEquals(1, unpacked.entryCount)
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsEntryExceedingMaxEntryBytes() {
        val (base, archiveBytes) = buildSingleFileArchive("pocketmoe-backup-entry-size", "data/big.bin", 2048)
        try {
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                {
                    BackupArchive.unpack(
                        ByteArrayInputStream(archiveBytes),
                        target,
                        ArchiveLimits(maxEntryBytes = 1024L, maxTotalBytes = 10L * 1024 * 1024),
                    )
                },
                "单条目超过 maxEntryBytes",
            )
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsArchiveExceedingMaxTotalBytes() {
        val (base, archiveBytes) = buildSingleFileArchive("pocketmoe-backup-total-size", "data/big.bin", 2048)
        try {
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                {
                    BackupArchive.unpack(
                        ByteArrayInputStream(archiveBytes),
                        target,
                        ArchiveLimits(maxEntryBytes = 10L * 1024 * 1024, maxTotalBytes = 1024L),
                    )
                },
                "总大小超过 maxTotalBytes",
            )
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsOversizedCompressedEntry() {
        // 高压缩比条目解压后远超限制时，必须按实际读到的字节数及时中止，而不是信任 ZIP 头尺寸。
        val base = tempDir("pocketmoe-backup-bomb")
        try {
            val content = ByteArray(64 * 1024) { 0x41 }
            val manifest = BackupManifest(
                appVersion = "0.1.1",
                createdAt = 1L,
                entries = listOf(
                    BackupEntry("data/bomb.bin", BackupArchive.sha256Hex(content), content.size.toLong()),
                ),
            )
            val bytes = zipOf(
                "manifest.json" to BackupManifestCodec.encode(manifest).toByteArray(Charsets.UTF_8),
                "data/bomb.bin" to content,
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected(
                {
                    BackupArchive.unpack(
                        ByteArrayInputStream(bytes),
                        target,
                        ArchiveLimits(maxEntryBytes = 4096L, maxTotalBytes = 8L * 1024 * 1024),
                    )
                },
                "解压炸弹超过 maxEntryBytes",
            )
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 清单校验（篡改 / 额外文件 / 缺失条目）
    // ------------------------------------------------------------------

    @Test
    fun rejectsTamperedFileContent() {
        val base = tempDir("pocketmoe-backup-tampered")
        try {
            val original = "hello".toByteArray(Charsets.UTF_8)
            val tampered = "HELLO".toByteArray(Charsets.UTF_8) // 与原文等长，只有 SHA-256 能发现
            val manifest = listOf(
                BackupEntry("data/note.txt", BackupArchive.sha256Hex(original), original.size.toLong()),
            )
            val bytes = zipOf(
                "manifest.json" to manifestBytes(manifest),
                "data/note.txt" to tampered,
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "内容被篡改")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsTamperedFileSize() {
        val base = tempDir("pocketmoe-backup-size-mismatch")
        try {
            val original = "hello".toByteArray(Charsets.UTF_8)
            val manifest = listOf(
                BackupEntry("data/note.txt", BackupArchive.sha256Hex(original), original.size.toLong()),
            )
            val bytes = zipOf(
                "manifest.json" to manifestBytes(manifest),
                "data/note.txt" to "hello!".toByteArray(Charsets.UTF_8),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "大小不符")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsExtraFileNotListedInManifest() {
        val base = tempDir("pocketmoe-backup-extra")
        try {
            val content = "a".toByteArray()
            val manifest = listOf(
                BackupEntry("data/a.txt", BackupArchive.sha256Hex(content), content.size.toLong()),
            )
            val bytes = zipOf(
                "data/a.txt" to content,
                "data/extra.txt" to "b".toByteArray(),
                "manifest.json" to manifestBytes(manifest),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "清单未列出的额外文件")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsMissingListedEntry() {
        val base = tempDir("pocketmoe-backup-missing")
        try {
            val content = "a".toByteArray()
            val manifest = listOf(
                BackupEntry("data/a.txt", BackupArchive.sha256Hex(content), content.size.toLong()),
                BackupEntry("data/missing.txt", BackupArchive.sha256Hex(content), content.size.toLong()),
            )
            val bytes = zipOf(
                "manifest.json" to manifestBytes(manifest),
                "data/a.txt" to content,
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "清单列出的文件缺失")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnsafePathListedInManifest() {
        val base = tempDir("pocketmoe-backup-manifest-path")
        try {
            val manifest = BackupManifest(
                appVersion = "0.1.1",
                createdAt = 1L,
                entries = listOf(BackupEntry("data/../evil.txt", "ab", 1L)),
            )
            val bytes = zipOf(
                "manifest.json" to BackupManifestCodec.encode(manifest).toByteArray(Charsets.UTF_8),
            )
            val target = File(base, "out").apply { mkdirs() }
            assertRejected({ BackupArchive.unpack(ByteArrayInputStream(bytes), target) }, "清单条目路径不安全")
            assertTrue(target.listFiles().isNullOrEmpty())
        } finally {
            base.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // SHA-256
    // ------------------------------------------------------------------

    @Test
    fun sha256MatchesKnownVector() {
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(expected, BackupArchive.sha256Hex("abc".toByteArray(Charsets.UTF_8)))

        val base = tempDir("pocketmoe-backup-sha")
        try {
            val file = File(base, "abc.txt")
            file.writeBytes("abc".toByteArray(Charsets.UTF_8))
            assertEquals(expected, BackupArchive.sha256Hex(file))
            assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                BackupArchive.sha256Hex(ByteArray(0)),
            )
        } finally {
            base.deleteRecursively()
        }
    }
}
