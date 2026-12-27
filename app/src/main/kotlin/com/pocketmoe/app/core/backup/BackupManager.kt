package com.pocketmoe.app.core.backup

import android.content.Context
import com.pocketmoe.app.core.data.ConversationStore
import com.pocketmoe.app.core.data.PresetStore
import com.pocketmoe.app.core.data.SettingsStore
import com.pocketmoe.app.core.rag.KnowledgeStore
import com.pocketmoe.app.core.rag.RemoteKnowledgeStore
import com.pocketmoe.app.core.rag.RetrievalTuningStore
import com.pocketmoe.app.core.util.MiniJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** 导出选项：知识库原文副本与对话附件是否进入备份包。 */
data class BackupOptions(
    val includeKnowledgeOriginals: Boolean = true,
    val includeAttachments: Boolean = true,
)

/**
 * 备份/导入预览摘要。
 *
 * @property sessionCount 会话数量。
 * @property presetCount 预设助手数量。
 * @property settingsCount 设置项数量。
 * @property knowledgeBaseCount 知识库条目数：包含的知识库原文文件数量；仅有索引库（knowledge.db）
 *   而没有原文文件时为 1；没有任何知识库数据时为 0。
 * @property knowledgeSizeBytes 知识库索引与原文副本的总字节数。
 * @property hasKnowledge 是否包含知识库索引数据库。
 * @property includesAttachments 是否包含至少一个对话附件。
 */
data class BackupSummary(
    val sessionCount: Int,
    val presetCount: Int,
    val settingsCount: Int,
    val knowledgeBaseCount: Int,
    val knowledgeSizeBytes: Long,
    val hasKnowledge: Boolean,
    val includesAttachments: Boolean,
)

/** 进度回调负载；[fraction] 为 0..1 的粗略进度，未知时为 `null`。 */
data class BackupProgress(
    val message: String,
    val fraction: Float? = null,
)

/** 导入方式：合并到当前数据，或整体替换当前数据。 */
enum class ImportMode { MERGE, REPLACE }

/**
 * 一次已校验、等待用户确认的导入会话。
 *
 * @property stagingDir 解包暂存目录，位于 `cacheDir/backup-import-<ts>`；关闭/导入后由
 *   [BackupManager.cleanup] 或 [BackupManager.applyImport] 清理。
 * @property manifest 备份清单。
 * @property preview 导入内容预览。
 */
data class ImportSession(
    val stagingDir: File,
    val manifest: BackupManifest,
    val preview: BackupSummary,
)

/**
 * 导入结果。
 *
 * @property summary 导入完成后的当前数据摘要。
 * @property rollbackUsed 是否使用了回滚。当前实现中导入失败一律抛异常并已回滚，
 *   正常成功时该字段恒为 false。
 */
data class BackupOutcome(
    val summary: BackupSummary,
    val rollbackUsed: Boolean,
)

/**
 * 备份与恢复核心层。
 *
 * 仅供 UI 在 IO 线程（如 `Dispatchers.IO`）调用；本类不接触 SAF Uri，只使用
 * [InputStream]/[OutputStream]，由 UI 层套 `ContentResolver`。
 *
 * 备份包布局（ZIP 根目录含 `manifest.json`）：
 * ```
 * data/settings.json
 * data/conversations.json
 * data/selected_conversation.txt
 * data/presets.json
 * data/knowledge/knowledge.db
 * data/knowledge/files/...        （仅 includeKnowledgeOriginals 且存在）
 * data/attachments/...            （仅 includeAttachments 且存在）
 * ```
 * 绝不包含模型权重、语音模型、APK 或日志。
 */
class BackupManager(
    context: Context,
    private val appVersion: String,
    private val settings: SettingsStore,
    private val conversationStore: ConversationStore,
    private val presetStore: PresetStore,
    private val knowledgeStore: KnowledgeStore,
    private val remoteKnowledgeStore: RemoteKnowledgeStore? = null,
    private val retrievalTuningStore: RetrievalTuningStore? = null,
) {
    private val appContext: Context = context.applicationContext ?: context
    private val filesDir: File get() = appContext.filesDir
    private val cacheDir: File get() = appContext.cacheDir

    private val conversationsFile: File get() = File(filesDir, "conversations.json")
    private val selectedFile: File get() = File(filesDir, "selected_conversation.txt")
    private val presetsFile: File get() = File(filesDir, "presets.json")
    private val knowledgeDir: File get() = File(filesDir, "knowledge")
    private val knowledgeDbFile: File get() = File(knowledgeDir, "knowledge.db")
    private val knowledgeFilesDir: File get() = File(knowledgeDir, "files")
    private val attachmentsDir: File get() = File(cacheDir, "attachments")

    /**
     * 导出备份到 [output]。
     *
     * 在 `cacheDir/backup-work-<ts>` 生成暂存文件后由 [BackupArchive.pack] 打包并写入
     * `manifest.json`。执行期间定期调用 [onProgress]；若 [isCancelled] 返回 true、
     * 或任一步骤失败，都会清理临时目录并抛出异常（取消为 `IOException("备份已取消")`）。
     * 完成后删除临时目录，不关闭 [output]。
     *
     * @return 本次导出内容的摘要（用于界面提示/记录）。
     * @throws BackupFormatException 备份内容不合法（例如路径不安全）。
     * @throws IOException 读取/写入失败或取消。
     */
    fun exportZip(
        output: OutputStream,
        options: BackupOptions,
        appVersionOfManifest: String = appVersion,
        onProgress: (BackupProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): BackupSummary {
        val workDir = newWorkDir("backup-work")
        try {
            val dataDir = File(workDir, "data")
            if (!dataDir.mkdirs()) throw IOException("无法创建备份临时目录")
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在收集设置…", 0.05f))
            val settingsMap = settings.exportMap()
            writeText(File(dataDir, "settings.json"), MiniJson.stringify(settingsMap))
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在收集会话…", 0.15f))
            copyIfExists(conversationsFile, File(dataDir, "conversations.json"))
            copyIfExists(selectedFile, File(dataDir, "selected_conversation.txt"))
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在收集预设…", 0.25f))
            writeText(File(dataDir, "presets.json"), presetStore.exportJson())
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在收集知识库…", 0.35f))
            val exportedDb = knowledgeStore.exportDatabaseFile()
            if (exportedDb != null && exportedDb.isFile) {
                copyFile(exportedDb, File(dataDir, "knowledge/knowledge.db"))
            }
            // 远程知识库连接/绑定配置与检索调优参数（不含 API Key 密钥文件）。
            copyIfExists(File(knowledgeDir, "remote.json"), File(dataDir, "knowledge/remote.json"))
            copyIfExists(
                File(knowledgeDir, "retrieval-tuning.json"),
                File(dataDir, "knowledge/retrieval-tuning.json"),
            )
            if (options.includeKnowledgeOriginals && knowledgeFilesDir.isDirectory) {
                copyTree(
                    source = knowledgeFilesDir,
                    target = File(dataDir, "knowledge/files"),
                    skipUnsafe = true,
                    isCancelled = isCancelled,
                )
            }
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在收集附件…", 0.5f))
            if (options.includeAttachments && attachmentsDir.isDirectory) {
                copyTree(
                    source = attachmentsDir,
                    target = File(dataDir, "attachments"),
                    skipUnsafe = true,
                    isCancelled = isCancelled,
                )
            }
            checkCancelled(isCancelled)

            onProgress(BackupProgress("正在写入备份包…", 0.7f))
            val manifest = BackupManifest(
                appVersion = appVersionOfManifest,
                createdAt = System.currentTimeMillis(),
                entries = emptyList(),
                includeKnowledgeOriginals = options.includeKnowledgeOriginals,
                includeAttachments = options.includeAttachments,
            )
            BackupArchive.pack(workDir, output, manifest)
            output.flush()

            val summary = summarizeStaging(workDir, strict = false)
            onProgress(BackupProgress("备份完成", 1f))
            return summary
        } catch (t: Throwable) {
            throw when (t) {
                is BackupFormatException -> t
                is IOException -> t
                else -> IOException("导出备份失败：${t.message ?: t.javaClass.simpleName}", t)
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    /**
     * 导入前预检：解包 [input] 到 `cacheDir/backup-import-<ts>`，完整校验后生成预览并保留目录，
     * 供 UI 展示预览并由用户选择合并/替换后再调用 [applyImport]。
     *
     * 失败时删除暂存目录并抛出 [BackupFormatException]（原始 [BackupFormatException] 直接透传）。
     */
    fun prepareImport(
        input: InputStream,
        onProgress: (BackupProgress) -> Unit = {},
    ): ImportSession {
        val stagingDir = newWorkDir("backup-import")
        try {
            onProgress(BackupProgress("正在校验备份包…", 0.1f))
            val unpacked = BackupArchive.unpack(input, stagingDir)
            onProgress(BackupProgress("正在生成预览…", 0.8f))
            val preview = summarizeStaging(stagingDir, strict = true)
            onProgress(BackupProgress("备份包校验通过", 1f))
            return ImportSession(stagingDir = stagingDir, manifest = unpacked.manifest, preview = preview)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw when (t) {
                is BackupFormatException -> t
                else -> BackupFormatException("读取备份包失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /**
     * 把已预检的导入会话应用到本机数据。
     *
     * 流程：先把当前数据导出为 `cacheDir/backup-rollback-<ts>.zip` 作为回滚备份；
     * 再按 [mode] 恢复设置、会话（含当前会话选择）、预设、知识库（索引与原文）与附件。
     * 任一步骤抛异常都会自动用回滚包恢复原始数据，清理暂存目录与回滚包，并抛出
     * [BackupFormatException]（成功回滚时消息带“已回滚”字样）。
     * 成功后清理暂存目录与回滚包。
     */
    fun applyImport(session: ImportSession, mode: ImportMode): BackupOutcome {
        val stagingDir = session.stagingDir
        val rollbackZip = File(cacheDir, "backup-rollback-${System.currentTimeMillis()}.zip")
        var modified = false
        try {
            if (!stagingDir.isDirectory) {
                throw BackupFormatException("导入暂存目录不存在，请重新选择备份文件")
            }
            // 1) 回滚备份：任何数据被修改前完成。
            FileOutputStream(rollbackZip).use { output ->
                exportZip(
                    output = output,
                    options = BackupOptions(includeKnowledgeOriginals = true, includeAttachments = true),
                    appVersionOfManifest = appVersion,
                )
            }
            modified = true
            // 2)~6) 按顺序恢复。
            restoreFromStaging(stagingDir, mode, rollback = false)
            val summary = summarizeCurrent()
            rollbackZip.delete()
            stagingDir.deleteRecursively()
            return BackupOutcome(summary = summary, rollbackUsed = false)
        } catch (t: Throwable) {
            val message = t.message ?: t.javaClass.simpleName
            if (!modified) {
                // 尚未改动任何数据，无需回滚。
                rollbackZip.delete()
                stagingDir.deleteRecursively()
                throw BackupFormatException("导入失败（未修改任何数据）：$message")
            }
            val rollbackError = runRollback(rollbackZip)
            stagingDir.deleteRecursively()
            rollbackZip.delete()
            if (rollbackError == null) {
                throw BackupFormatException("导入失败，已回滚：$message")
            }
            val rollbackMessage = rollbackError.message ?: rollbackError.javaClass.simpleName
            throw BackupFormatException("导入失败，回滚也失败（当前数据可能不完整）：$message；回滚错误：$rollbackMessage")
        }
    }

    /** 清理导入暂存目录（包括 `cacheDir/backup-import-<ts>` 下的全部内容）。 */
    fun cleanup(session: ImportSession) {
        session.stagingDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------
    // 导入恢复
    // ---------------------------------------------------------------------

    /** 用回滚包还原当前数据；成功返回 null，失败返回异常。 */
    private fun runRollback(rollbackZip: File): Throwable? {
        if (!rollbackZip.isFile) return IOException("回滚备份文件不存在")
        var workDir: File? = null
        return try {
            val dir = newWorkDir("backup-rollback-work")
            workDir = dir
            FileInputStream(rollbackZip).use { input ->
                BackupArchive.unpack(input, dir)
            }
            restoreFromStaging(dir, ImportMode.REPLACE, rollback = true)
            null
        } catch (t: Throwable) {
            t
        } finally {
            workDir?.deleteRecursively()
        }
    }

    /**
     * 从已解包的暂存目录恢复全部数据。
     *
     * @param rollback 为 true 表示正在执行失败回滚：当回滚包缺少某类数据文件时，
     *   删除导入期间新增的对应数据，以尽量还原导入前的状态。
     */
    private fun restoreFromStaging(stagingDir: File, mode: ImportMode, rollback: Boolean) {
        val dataDir = File(stagingDir, "data")

        // 1) 设置：REPLACE 整体替换，MERGE 覆盖备份中出现的键。
        val backupSettings = File(dataDir, "settings.json")
        if (backupSettings.isFile) {
            settings.restoreMap(parseSettings(backupSettings), mode == ImportMode.REPLACE)
        }

        // 2) 会话与当前会话选择。
        val backupConversations = File(dataDir, "conversations.json")
        val backupSelected = File(dataDir, "selected_conversation.txt")
        if (backupConversations.isFile) {
            val backupRaw = backupConversations.readText(Charsets.UTF_8)
            validateConversationArray(backupRaw)
            when (mode) {
                ImportMode.REPLACE -> {
                    atomicWrite(conversationsFile, backupRaw.toByteArray(Charsets.UTF_8))
                    if (backupSelected.isFile) {
                        val selected = backupSelected.readText(Charsets.UTF_8).trim()
                        if (selected.isEmpty()) {
                            selectedFile.delete()
                        } else {
                            atomicWrite(selectedFile, "$selected\n".toByteArray(Charsets.UTF_8))
                        }
                    } else {
                        selectedFile.delete()
                    }
                }
                ImportMode.MERGE -> {
                    val currentRaw = if (conversationsFile.isFile) {
                        conversationsFile.readText(Charsets.UTF_8)
                    } else {
                        "[]"
                    }
                    val mergedRaw = mergeConversations(currentRaw, backupRaw)
                    atomicWrite(conversationsFile, mergedRaw.toByteArray(Charsets.UTF_8))
                    val mergedIds = conversationIds(mergedRaw)
                    val currentSelected = if (selectedFile.isFile) {
                        selectedFile.readText(Charsets.UTF_8).trim()
                    } else {
                        ""
                    }
                    if (currentSelected.isEmpty() || currentSelected !in mergedIds) {
                        val backupSelectedId = if (backupSelected.isFile) {
                            backupSelected.readText(Charsets.UTF_8).trim()
                        } else {
                            ""
                        }
                        if (backupSelectedId.isNotEmpty() && backupSelectedId in mergedIds) {
                            atomicWrite(selectedFile, "$backupSelectedId\n".toByteArray(Charsets.UTF_8))
                        }
                    }
                }
            }
        } else if (rollback) {
            // 导入前没有 conversations.json / selected：还原为“无会话文件”。
            conversationsFile.delete()
            selectedFile.delete()
        }

        // 3) 预设助手。
        val backupPresets = File(dataDir, "presets.json")
        if (backupPresets.isFile) {
            val raw = backupPresets.readText(Charsets.UTF_8)
            if (!isJsonArray(raw)) throw BackupFormatException("备份中的预设文件格式无效")
            when (mode) {
                ImportMode.REPLACE -> {
                    if (!presetStore.replaceAllJson(raw)) throw BackupFormatException("预设恢复失败")
                }
                ImportMode.MERGE -> {
                    if (presetStore.mergeAllJson(raw) < 0) throw BackupFormatException("预设合并失败")
                }
            }
        }

        // 4) 知识库：索引数据库 + 原文副本。
        val backupKnowledge = File(dataDir, "knowledge")
        val backupDb = File(backupKnowledge, "knowledge.db")
        val backupFiles = File(backupKnowledge, "files")
        if (backupDb.isFile) {
            when (mode) {
                ImportMode.REPLACE -> {
                    if (!knowledgeStore.replaceDatabase(backupDb)) throw BackupFormatException("知识库索引替换失败")
                }
                ImportMode.MERGE -> {
                    if (knowledgeStore.mergeDatabase(backupDb) < 0) throw BackupFormatException("知识库索引合并失败")
                }
            }
        } else if (rollback) {
            knowledgeDbFile.delete()
            File(knowledgeDir, "knowledge.db-wal").delete()
            File(knowledgeDir, "knowledge.db-shm").delete()
            File(knowledgeDir, "knowledge.db-journal").delete()
        }
        if (backupFiles.isDirectory) {
            if (mode == ImportMode.REPLACE && knowledgeFilesDir.exists()) {
                if (!knowledgeFilesDir.deleteRecursively()) {
                    throw IOException("无法清空知识库原文目录")
                }
            }
            copyTree(source = backupFiles, target = knowledgeFilesDir, skipUnsafe = false)
        } else if (rollback && knowledgeFilesDir.exists()) {
            knowledgeFilesDir.deleteRecursively()
        }

        // 4b) 远程知识库配置与检索调优参数：REPLACE 覆盖；MERGE 保留现有，缺失时补入；
        // 回滚包缺少时删除导入期间新增的文件。API Key 密钥文件从不导出，也不在此处改动。
        val backupRemote = File(backupKnowledge, "remote.json")
        val backupTuning = File(backupKnowledge, "retrieval-tuning.json")
        val remoteConfigFile = File(knowledgeDir, "remote.json")
        val tuningConfigFile = File(knowledgeDir, "retrieval-tuning.json")
        fun restoreConfig(source: File, target: File) {
            if (source.isFile) {
                if (mode == ImportMode.REPLACE || !target.isFile) {
                    atomicWrite(target, source.readBytes())
                }
            } else if (rollback) {
                target.delete()
            }
        }
        restoreConfig(backupRemote, remoteConfigFile)
        restoreConfig(backupTuning, tuningConfigFile)
        remoteKnowledgeStore?.reload()
        retrievalTuningStore?.reload()

        // 5) 对话附件（cacheDir/attachments），按文件名覆盖复制。
        val backupAttachments = File(dataDir, "attachments")
        if (backupAttachments.isDirectory) {
            copyTree(source = backupAttachments, target = attachmentsDir, skipUnsafe = false)
        } else if (rollback && attachmentsDir.exists()) {
            attachmentsDir.deleteRecursively()
        }
    }

    /**
     * 合并两个会话 JSON 数组：按 `id` 合并，同一 `id` 保留 `updatedAt` 较新者
     * （相等时保留当前数据）。当前顺序在前，仅存在于备份的会话按出现顺序追加。
     * 缺少 `id` 的条目生成 UUID 后保留，避免丢失。
     */
    private fun mergeConversations(currentRaw: String, backupRaw: String): String {
        val current = try {
            JSONArray(currentRaw)
        } catch (_: Throwable) {
            JSONArray()
        }
        val backup = JSONArray(backupRaw)
        val merged = LinkedHashMap<String, JSONObject>()
        fun collect(array: JSONArray) {
            for (index in 0 until array.length()) {
                val source = array.optJSONObject(index) ?: continue
                val id = source.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
                val copy = JSONObject(source.toString()).put("id", id)
                val existing = merged[id]
                if (existing == null) {
                    merged[id] = copy
                } else if (source.optLong("updatedAt", 0L) > existing.optLong("updatedAt", 0L)) {
                    merged[id] = copy
                }
            }
        }
        collect(current)
        collect(backup)
        val result = JSONArray()
        for (conversation in merged.values) result.put(conversation)
        return result.toString()
    }

    private fun validateConversationArray(raw: String) {
        try {
            JSONArray(raw)
        } catch (t: Throwable) {
            throw BackupFormatException("备份中的会话文件格式无效：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun conversationIds(raw: String): Set<String> {
        val array = try {
            JSONArray(raw)
        } catch (_: Throwable) {
            return emptySet()
        }
        val ids = HashSet<String>()
        for (index in 0 until array.length()) {
            val id = array.optJSONObject(index)?.optString("id").orEmpty()
            if (id.isNotBlank()) ids.add(id)
        }
        return ids
    }

    private fun isJsonArray(raw: String): Boolean = try {
        JSONArray(raw)
        true
    } catch (_: Throwable) {
        false
    }

    private fun parseSettings(file: File): Map<String, Any?> {
        val parsed = try {
            MiniJson.parse(file.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            throw BackupFormatException("备份中的设置文件格式无效：${t.message ?: t.javaClass.simpleName}")
        }
        val raw = parsed as? Map<*, *> ?: throw BackupFormatException("备份中的设置文件格式无效")
        val result = LinkedHashMap<String, Any?>()
        for ((key, value) in raw) {
            if (key !is String) throw BackupFormatException("备份中的设置文件格式无效")
            result[key] = value
        }
        return result
    }

    // ---------------------------------------------------------------------
    // 摘要统计
    // ---------------------------------------------------------------------

    /** 统计暂存目录（`data/` 布局）中的内容；[strict] 为 true 时损坏的 JSON 直接报错。 */
    private fun summarizeStaging(stagingDir: File, strict: Boolean): BackupSummary {
        val dataDir = File(stagingDir, "data")
        val sessionCount = countJsonArrayItems(
            file = File(dataDir, "conversations.json"),
            label = "会话文件",
            strict = strict,
        )
        val presetCount = countJsonArrayItems(
            file = File(dataDir, "presets.json"),
            label = "预设文件",
            strict = strict,
        )
        val settingsCount = countSettingsItems(File(dataDir, "settings.json"), strict)
        val knowledgeDirInBackup = File(dataDir, "knowledge")
        val db = File(knowledgeDirInBackup, "knowledge.db")
        val filesDirInBackup = File(knowledgeDirInBackup, "files")
        val hasKnowledge = db.isFile
        var knowledgeSize = if (hasKnowledge) db.length() else 0L
        for (name in listOf("remote.json", "retrieval-tuning.json")) {
            val configFile = File(knowledgeDirInBackup, name)
            if (configFile.isFile) knowledgeSize += configFile.length()
        }
        var originals = 0
        if (filesDirInBackup.isDirectory) {
            filesDirInBackup.walkTopDown().forEach { file ->
                if (file.isFile) {
                    originals += 1
                    knowledgeSize += file.length()
                }
            }
        }
        val attachmentsInBackup = File(dataDir, "attachments")
        val includesAttachments = attachmentsInBackup.isDirectory &&
            attachmentsInBackup.walkTopDown().any { it.isFile }
        return BackupSummary(
            sessionCount = sessionCount,
            presetCount = presetCount,
            settingsCount = settingsCount,
            knowledgeBaseCount = when {
                originals > 0 -> originals
                hasKnowledge -> 1
                else -> 0
            },
            knowledgeSizeBytes = knowledgeSize,
            hasKnowledge = hasKnowledge,
            includesAttachments = includesAttachments,
        )
    }

    /** 统计导入完成后的当前应用数据。 */
    private fun summarizeCurrent(): BackupSummary {
        val sessionCount = countJsonArrayItems(conversationsFile, "会话文件", strict = false)
        val presetCount = countJsonArrayItems(presetsFile, "预设文件", strict = false)
        val settingsCount = try {
            settings.exportMap().size
        } catch (_: Throwable) {
            0
        }
        val hasKnowledge = knowledgeDbFile.isFile
        var originals = 0
        if (knowledgeFilesDir.isDirectory) {
            knowledgeFilesDir.walkTopDown().forEach { if (it.isFile) originals += 1 }
        }
        val knowledgeSize = try {
            knowledgeStore.totalBytes()
        } catch (_: Throwable) {
            0L
        }
        val includesAttachments = attachmentsDir.isDirectory &&
            attachmentsDir.walkTopDown().any { it.isFile }
        return BackupSummary(
            sessionCount = sessionCount,
            presetCount = presetCount,
            settingsCount = settingsCount,
            knowledgeBaseCount = when {
                originals > 0 -> originals
                hasKnowledge -> 1
                else -> 0
            },
            knowledgeSizeBytes = knowledgeSize,
            hasKnowledge = hasKnowledge,
            includesAttachments = includesAttachments,
        )
    }

    private fun countJsonArrayItems(file: File, label: String, strict: Boolean): Int {
        if (!file.isFile) return 0
        return try {
            JSONArray(file.readText(Charsets.UTF_8)).length()
        } catch (t: Throwable) {
            if (strict) {
                throw BackupFormatException("备份中的${label}格式无效：${t.message ?: t.javaClass.simpleName}")
            }
            0
        }
    }

    private fun countSettingsItems(file: File, strict: Boolean): Int {
        if (!file.isFile) return 0
        return try {
            val parsed = MiniJson.parse(file.readText(Charsets.UTF_8))
            val map = parsed as? Map<*, *>
                ?: throw BackupFormatException("备份中的设置文件格式无效")
            map.size
        } catch (t: BackupFormatException) {
            if (strict) throw t else 0
        } catch (t: Throwable) {
            if (strict) {
                throw BackupFormatException("备份中的设置文件格式无效：${t.message ?: t.javaClass.simpleName}")
            }
            0
        }
    }

    // ---------------------------------------------------------------------
    // 文件工具
    // ---------------------------------------------------------------------

    /** 在 cacheDir 下创建唯一的临时目录：`<prefix>-<ts>`，冲突时追加序号。 */
    private fun newWorkDir(prefix: String): File {
        val stamp = System.currentTimeMillis()
        var index = 0
        while (true) {
            val name = if (index == 0) "$prefix-$stamp" else "$prefix-$stamp-$index"
            val dir = File(cacheDir, name)
            if (!dir.exists() && dir.mkdirs()) return dir
            index += 1
            if (index > 100) throw IOException("无法创建临时目录：$name")
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw IOException("备份已取消")
    }

    private fun writeText(file: File, text: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建目录：${parent.path}")
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private fun copyIfExists(source: File, target: File) {
        if (source.isFile) copyFile(source, target)
    }

    private fun copyFile(source: File, target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("无法创建目录：${parent.path}")
        }
        source.copyTo(target, overwrite = true)
    }

    /**
     * 递归复制 [source] 目录下的普通文件到 [target]，保留相对目录结构。
     *
     * @param skipUnsafe 为 true 时跳过路径校验不通过的文件（如可执行扩展名），
     *   避免因缓存中的个别文件导致整个导出失败。
     */
    private fun copyTree(
        source: File,
        target: File,
        skipUnsafe: Boolean,
        isCancelled: () -> Boolean = { false },
    ) {
        val sourceRoot = source.absoluteFile
        val targetRoot = target.absoluteFile
        val files = sourceRoot.walkTopDown().filter { it.isFile }.toList()
        for (file in files) {
            if (isCancelled()) throw IOException("备份已取消")
            val relative = file.relativeTo(sourceRoot).invariantSeparatorsPath
            if (skipUnsafe && BackupArchive.validateEntryPath(relative) != null) continue
            val dest = File(targetRoot, relative)
            val destCanonical = dest.canonicalFile.toPath()
            if (!destCanonical.startsWith(targetRoot.canonicalFile.toPath())) {
                throw IOException("文件路径不安全：$relative")
            }
            val parent = dest.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IOException("无法创建目录：${parent.path}")
            }
            file.copyTo(dest, overwrite = true)
        }
    }

    /** 先写入同目录临时文件并 fsync，再原子重命名替换目标文件。 */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("无法写入文件：${target.path}")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建目录：${parent.path}")
        val temp = File(parent, "${target.name}.restore.tmp")
        FileOutputStream(temp).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
