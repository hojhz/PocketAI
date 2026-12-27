package com.pocketmoe.app.core.rag

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

private const val KNOWLEDGE_DATABASE_VERSION = 1
private const val DEFAULT_BASE_NAME = "知识库"
private const val MAX_BASE_NAME_LENGTH = 40

/** 知识库列表/详情用的元数据。 */
data class KnowledgeBase(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val documentCount: Int = 0,
    val chunkCount: Int = 0,
    val sizeBytes: Long = 0,
)

/** 知识库中的单个文档元数据。 */
data class KnowledgeDocument(
    val id: String,
    val baseId: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val charCount: Int,
    val chunkCount: Int,
    val createdAt: Long,
)

/** 一次检索命中的知识块。 */
data class RetrievalHit(
    val baseId: String,
    val baseName: String,
    val documentId: String,
    val documentName: String,
    val chunkIndex: Int,
    val text: String,
    val score: Double,
    /** 来源：`local` 为本地知识库，其余为远程提供方 id（dify / fastgpt / ragflow / generic）。 */
    val source: String = "local",
    /** 来源显示名：本地命中为空；远程命中为「连接名·远程库名」。 */
    val sourceLabel: String = "",
)

/**
 * 本地知识库存储（应用私有目录）：
 * - 数据库：`filesDir/knowledge/knowledge.db`（SQLiteOpenHelper，版本 1）
 * - 原文副本：`filesDir/knowledge/files/<baseId>/<docId>.<ext>`
 *
 * 所有公开方法都是 @Synchronized；磁盘/数据库操作可能较慢，调用方应在 IO dispatcher 调用。
 * 检索全部在本地 SQLite（FTS4 + LIKE 回退）完成，不产生任何网络请求。
 */
class KnowledgeStore(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val rootDir = File(appContext.filesDir, "knowledge")
    private val docsDir = File(rootDir, "files")
    private val dbFile = File(rootDir, "knowledge.db")
    private var helper: KnowledgeDbHelper = KnowledgeDbHelper(appContext, dbFile.absolutePath)

    /**
     * 本地知识库数据版本：建库/删库/重命名/增删改文档/重建索引/备份替换合并后递增，
     * 供 [UnifiedKnowledgeRetriever] 的查询缓存判断是否失效。
     */
    @Volatile
    var revision: Long = 0L
        private set

    private fun bumpRevision() {
        revision += 1
    }

    init {
        runCatching { rootDir.mkdirs() }
        runCatching { docsDir.mkdirs() }
    }

    // ---------------------------------------------------------------- bases

    @Synchronized
    fun listBases(): List<KnowledgeBase> =
        queryBases(null, null, "b.updatedAt DESC, b.createdAt DESC")

    @Synchronized
    fun findBase(id: String): KnowledgeBase? =
        queryBases("b.id = ?", arrayOf(id), null).firstOrNull()

    /** 新建知识库：名称 trim 后取 1..40 字符，空白名称使用「知识库」；允许重名。 */
    @Synchronized
    fun createBase(name: String): KnowledgeBase {
        val normalized = normalizeBaseName(name)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("id", id)
            put("name", normalized)
            put("createdAt", now)
            put("updatedAt", now)
        }
        db().insertOrThrow("bases", null, values)
        bumpRevision()
        return KnowledgeBase(id, normalized, now, now)
    }

    /** 重命名：名称 trim 后 1..40 字符；空名称或库不存在返回 false。 */
    @Synchronized
    fun renameBase(id: String, name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val normalized = if (trimmed.length > 40) trimmed.substring(0, 40) else trimmed
        return try {
            val values = ContentValues().apply {
                put("name", normalized)
                put("updatedAt", System.currentTimeMillis())
            }
            val updated = db().update("bases", values, "id = ?", arrayOf(id)) > 0
            if (updated) bumpRevision()
            updated
        } catch (_: Throwable) {
            false
        }
    }

    /** 删除知识库：DB 行（含 FTS）、文档元数据与原文副本目录。 */
    @Synchronized
    fun deleteBase(id: String): Boolean {
        var removed = false
        try {
            val database = db()
            val chunkIds = collectChunkIds(database, "baseId", id)
            database.beginTransaction()
            try {
                deleteFtsRows(database, chunkIds)
                removed = database.delete("bases", "id = ?", arrayOf(id)) > 0
                database.delete("chunks", "baseId = ?", arrayOf(id))
                database.delete("documents", "baseId = ?", arrayOf(id))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } catch (_: Throwable) {
            return false
        }
        if (isSafeId(id)) deleteRecursively(File(docsDir, id))
        if (removed) bumpRevision()
        return removed
    }

    // ------------------------------------------------------------- documents

    @Synchronized
    fun listDocuments(baseId: String): List<KnowledgeDocument> {
        val result = ArrayList<KnowledgeDocument>()
        val sql = "SELECT d.id, d.baseId, d.name, d.mimeType, d.sizeBytes, d.charCount, d.createdAt, " +
            "(SELECT COUNT(*) FROM chunks c WHERE c.documentId = d.id) " +
            "FROM documents d WHERE d.baseId = ? ORDER BY d.createdAt ASC, d.name ASC, d.id ASC"
        db().rawQuery(sql, arrayOf(baseId)).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    KnowledgeDocument(
                        id = cursor.getString(0) ?: "",
                        baseId = cursor.getString(1) ?: "",
                        name = cursor.getString(2) ?: "",
                        mimeType = cursor.getString(3) ?: "",
                        sizeBytes = cursor.getLong(4),
                        charCount = cursor.getInt(5),
                        chunkCount = cursor.getInt(7),
                        createdAt = cursor.getLong(6),
                    ),
                )
            }
        }
        return result
    }

    /**
     * 添加文档：提取文本 → 切块 → 保存原文副本 → 写入 documents/chunks/chunks_fts。
     * 任一步骤失败都会回滚数据库并清理已写入的副本。
     *
     * @throws KnowledgeException 知识库不存在、类型不支持、空文本、文件过大或读写失败。
     */
    @Synchronized
    fun addDocument(
        baseId: String,
        name: String,
        mimeType: String,
        bytes: ByteArray,
    ): KnowledgeDocument {
        if (!isSafeId(baseId) || !baseExists(db(), baseId)) {
            throw KnowledgeException("知识库不存在")
        }
        val displayName = name.trim().ifEmpty { "未命名文档" }
        if (bytes.size.toLong() > KnowledgeText.MAX_FILE_BYTES) {
            throw KnowledgeException(
                "文件过大，单个文档最大 ${KnowledgeText.MAX_FILE_BYTES / (1024 * 1024)} MB",
            )
        }
        val text = KnowledgeText.extract(displayName, mimeType, bytes)
        val chunks = DocumentChunker.chunk(text)
        if (chunks.isEmpty()) throw KnowledgeException("文档没有可提取的文本")

        val id = UUID.randomUUID().toString()
        val extension = sanitizeExtension(KnowledgeText.normalizeExtension(displayName))
        val baseDir = File(docsDir, baseId)
        if (!baseDir.isDirectory && !baseDir.mkdirs() && !baseDir.isDirectory) {
            throw KnowledgeException("无法创建知识库的存储目录")
        }
        val fileName = if (extension.isEmpty()) id else "$id.$extension"
        val target = File(baseDir, fileName)
        try {
            writeBytesAtomically(target, bytes)
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw KnowledgeException("保存文档副本失败：${t.message ?: t.javaClass.simpleName}")
        }

        val now = System.currentTimeMillis()
        val relativePath = "files/$baseId/$fileName"
        val document = KnowledgeDocument(
            id = id,
            baseId = baseId,
            name = displayName,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
            charCount = text.length,
            chunkCount = chunks.size,
            createdAt = now,
        )
        try {
            val database = db()
            database.beginTransaction()
            try {
                val docValues = ContentValues().apply {
                    put("id", id)
                    put("baseId", baseId)
                    put("name", displayName)
                    put("mimeType", mimeType)
                    put("sizeBytes", bytes.size.toLong())
                    put("charCount", text.length)
                    put("createdAt", now)
                    put("originalPath", relativePath)
                }
                database.insertOrThrow("documents", null, docValues)
                for (chunk in chunks) {
                    insertChunk(database, baseId, id, displayName, chunk)
                }
                val baseValues = ContentValues().apply { put("updatedAt", now) }
                database.update("bases", baseValues, "id = ?", arrayOf(baseId))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } catch (t: Throwable) {
            runCatching { target.delete() }
            if (t is KnowledgeException) throw t
            throw KnowledgeException("写入知识库失败：${t.message ?: t.javaClass.simpleName}")
        }
        bumpRevision()
        return document
    }

    /** 删除单个文档：DB 行、对应 FTS 行与原文副本。 */
    @Synchronized
    fun deleteDocument(documentId: String): Boolean {
        if (documentId.isEmpty()) return false
        try {
            val database = db()
            var baseId: String? = null
            var originalPath: String? = null
            database.rawQuery(
                "SELECT baseId, originalPath FROM documents WHERE id = ?",
                arrayOf(documentId),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    baseId = cursor.getString(0)
                    originalPath = cursor.getString(1)
                }
            }
            val owner = baseId ?: return false
            val chunkIds = collectChunkIds(database, "documentId", documentId)
            database.beginTransaction()
            try {
                deleteFtsRows(database, chunkIds)
                database.delete("chunks", "documentId = ?", arrayOf(documentId))
                database.delete("documents", "id = ?", arrayOf(documentId))
                val values = ContentValues().apply { put("updatedAt", System.currentTimeMillis()) }
                database.update("bases", values, "id = ?", arrayOf(owner))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            originalPath?.let { path ->
                val file = resolveOriginal(path)
                if (file != null && isWithinRoot(file)) runCatching { file.delete() }
            }
            bumpRevision()
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    /**
     * 从原文副本重新提取文本、切块并重建该库的 chunks 与 FTS。
     * 缺失原文或已无法解析的文档跳过（其旧块会随重建被清理），返回成功重建的文档数。
     */
    @Synchronized
    fun rebuildIndex(baseId: String): Int {
        if (!isSafeId(baseId) || !baseExists(db(), baseId)) return 0
        val documents = listDocuments(baseId)
        val rebuilds = ArrayList<Pair<KnowledgeDocument, List<TextChunk>>>()
        val charCounts = HashMap<String, Int>()
        for (document in documents) {
            val path = originalPathOf(db(), document.id) ?: continue
            val file = resolveOriginal(path) ?: continue
            if (!file.isFile) continue
            val bytes = try {
                file.readBytes()
            } catch (_: Throwable) {
                continue
            }
            if (bytes.size.toLong() > KnowledgeText.MAX_FILE_BYTES) continue
            val text = try {
                KnowledgeText.extract(document.name, document.mimeType, bytes)
            } catch (_: Throwable) {
                continue
            }
            val chunks = try {
                DocumentChunker.chunk(text)
            } catch (_: Throwable) {
                continue
            }
            if (chunks.isEmpty()) continue
            rebuilds.add(document to chunks)
            charCounts[document.id] = text.length
        }
        try {
            val database = db()
            val oldChunkIds = collectChunkIds(database, "baseId", baseId)
            database.beginTransaction()
            try {
                deleteFtsRows(database, oldChunkIds)
                database.delete("chunks", "baseId = ?", arrayOf(baseId))
                for ((document, chunks) in rebuilds) {
                    for (chunk in chunks) {
                        insertChunk(database, baseId, document.id, document.name, chunk)
                    }
                    val values = ContentValues().apply {
                        put("charCount", charCounts[document.id] ?: document.charCount)
                    }
                    database.update("documents", values, "id = ?", arrayOf(document.id))
                }
                val baseValues = ContentValues().apply { put("updatedAt", System.currentTimeMillis()) }
                database.update("bases", baseValues, "id = ?", arrayOf(baseId))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } catch (_: Throwable) {
            return 0
        }
        bumpRevision()
        return rebuilds.size
    }

    // -------------------------------------------------------------- retrieval

    /** 在指定库（null 表示全部库）检索 Top-K 知识块。 */
    @Synchronized
    fun search(baseId: String?, query: String, topK: Int = 4): List<RetrievalHit> {
        val filter = if (baseId == null) null else listOf(baseId)
        return searchManyTuned(filter, query, topK, RetrievalTuning.DEFAULT)
    }

    /** 在多个库中合并检索 Top-K。 */
    @Synchronized
    fun searchMany(baseIds: Collection<String>, query: String, topK: Int = 4): List<RetrievalHit> {
        return searchManyTuned(baseIds, query, topK, RetrievalTuning.DEFAULT)
    }

    /**
     * 调优后的本地检索：按原查询 + 改写查询扩召回候选（FTS + LIKE 回退），再用覆盖率、
     * 词频饱和、短语命中、文档名覆盖与长度惩罚重排，最后按 [RetrievalTuning.enableDiversity]
     * 做 MMR 多样性选择并过滤低于 [RetrievalTuning.minScore] 的结果。
     *
     * @param baseIds null 表示全部本地库；空集合返回空。
     */
    @Synchronized
    fun searchManyTuned(
        baseIds: Collection<String>?,
        query: String,
        topK: Int = 4,
        tuning: RetrievalTuning = RetrievalTuning.DEFAULT,
    ): List<RetrievalHit> {
        val t = tuning.sanitized()
        val effectiveTopK = topK.coerceIn(1, 50)
        val ids = baseIds?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        if (baseIds != null && ids.isNullOrEmpty()) return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val variants = if (t.enableQueryRewrite) {
            QueryRewriter.variants(trimmed)
        } else {
            listOf(QueryRewriter.normalize(trimmed).ifBlank { trimmed })
        }
        val usableVariants = variants.filter { KnowledgeIndex.tokens(it).isNotEmpty() }
        if (usableVariants.isEmpty()) return emptyList()
        val limit = minOf(
            effectiveTopK.toLong() * t.candidateMultiplier * (ids?.size ?: 1),
            4096L,
        ).toInt().coerceAtLeast(effectiveTopK * t.candidateMultiplier)
        return searchInternal(ids, usableVariants, effectiveTopK, candidateLimit = limit, tuning = t)
    }

    @Synchronized
    fun totalBytes(): Long {
        return try {
            db().rawQuery("SELECT COALESCE(SUM(sizeBytes), 0) FROM documents", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            }
        } catch (_: Throwable) {
            0L
        }
    }

    // ---------------------------------------------------------------- backup

    /** 当前 knowledge.db 文件；数据库尚未创建时返回 null。 */
    @Synchronized
    fun exportDatabaseFile(): File? {
        return try {
            if (dbFile.isFile) dbFile else null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 用备份文件覆盖 knowledge.db 并重新打开。只替换数据库文件，
     * 原文副本目录（filesDir/knowledge/files）由调用方（BackupManager）负责恢复。
     * 备份文件不是合法的知识库数据库时返回 false 且不改动当前数据；不抛异常。
     */
    @Synchronized
    fun replaceDatabase(file: File): Boolean {
        if (!file.isFile) return false
        val same = try {
            file.canonicalFile == dbFile.canonicalFile
        } catch (_: Throwable) {
            false
        }
        if (same) return reopen()
        if (!validateExternalDatabase(file)) return false

        val backup = File(rootDir, "knowledge.db.restore-bak")
        val temp = File(rootDir, "knowledge.db.restore-tmp")
        var backupCreated = false
        var replaced = false
        try {
            if (!rootDir.isDirectory) rootDir.mkdirs()
            closeHelper()
            backup.delete()
            if (dbFile.isFile) {
                dbFile.copyTo(backup, overwrite = true)
                backupCreated = true
            }
            temp.delete()
            file.copyTo(temp, overwrite = true)
            // 把版本号统一为当前版本，避免备份从 0 版本触发建表流程。
            runCatching {
                SQLiteDatabase.openDatabase(temp.path, null, SQLiteDatabase.OPEN_READWRITE).use { ext ->
                    if (ext.version != KNOWLEDGE_DATABASE_VERSION) {
                        ext.version = KNOWLEDGE_DATABASE_VERSION
                    }
                }
            }
            File(rootDir, "knowledge.db-wal").delete()
            File(rootDir, "knowledge.db-shm").delete()
            File(rootDir, "knowledge.db-journal").delete()
            if (dbFile.exists()) dbFile.delete()
            replaced = true
            if (!temp.renameTo(dbFile)) {
                temp.copyTo(dbFile, overwrite = true)
                temp.delete()
            }
            helper = KnowledgeDbHelper(appContext, dbFile.absolutePath)
            helper.writableDatabase
            runCatching { backup.delete() }
            bumpRevision()
            return true
        } catch (_: Throwable) {
            closeHelper()
            if (replaced) {
                runCatching {
                    if (backupCreated && backup.isFile) {
                        if (dbFile.exists()) dbFile.delete()
                        backup.copyTo(dbFile, overwrite = true)
                    } else {
                        dbFile.delete()
                        File(rootDir, "knowledge.db-wal").delete()
                        File(rootDir, "knowledge.db-shm").delete()
                    }
                }
            }
            runCatching {
                helper = KnowledgeDbHelper(appContext, dbFile.absolutePath)
                helper.writableDatabase
            }
            runCatching { temp.delete() }
            runCatching { backup.delete() }
            return false
        }
    }

    /**
     * 把外部备份数据库中的 bases/documents/chunks 合并进当前库：
     * - base 同 id 保留当前记录；document 同 id 跳过（不重复并覆盖本地内容）；
     * - 新文档的块重新插入（尽量保留原 chunk id，冲突时新分配），并按其文本重建 FTS；
     * - 返回合并进来的文档数；文件不存在、表结构缺失或损坏时返回 0，不抛异常。
     */
    @Synchronized
    fun mergeDatabase(file: File): Int {
        if (!file.isFile) return 0
        var external: SQLiteDatabase? = null
        try {
            val extDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            external = extDb
            if (!validateSchema(extDb)) return 0

            val externalBases = ArrayList<ExternalBase>()
            extDb.rawQuery(
                "SELECT id, name, createdAt, updatedAt FROM bases",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    if (id != null && name != null && isSafeId(id)) {
                        externalBases.add(
                            ExternalBase(id, name, cursor.getLong(2), cursor.getLong(3)),
                        )
                    }
                }
            }
            val externalDocuments = ArrayList<ExternalDocument>()
            extDb.rawQuery(
                "SELECT id, baseId, name, mimeType, sizeBytes, charCount, createdAt, originalPath " +
                    "FROM documents",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val baseId = cursor.getString(1)
                    val name = cursor.getString(2)
                    if (id != null && baseId != null && name != null &&
                        isSafeId(id) && isSafeId(baseId)
                    ) {
                        externalDocuments.add(
                            ExternalDocument(
                                id = id,
                                baseId = baseId,
                                name = name,
                                mimeType = cursor.getString(3) ?: "",
                                sizeBytes = cursor.getLong(4),
                                charCount = cursor.getInt(5),
                                createdAt = cursor.getLong(6),
                                originalPath = cursor.getString(7) ?: "",
                            ),
                        )
                    }
                }
            }

            val database = db()
            var merged = 0
            database.beginTransaction()
            try {
                val knownBaseIds = HashSet<String>()
                database.rawQuery("SELECT id FROM bases", null).use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { knownBaseIds.add(it) }
                }
                for (base in externalBases) {
                    if (base.id in knownBaseIds) continue
                    val values = ContentValues().apply {
                        put("id", base.id)
                        put("name", base.name)
                        put("createdAt", base.createdAt)
                        put("updatedAt", base.updatedAt)
                    }
                    val rowId = database.insertWithOnConflict(
                        "bases", null, values, SQLiteDatabase.CONFLICT_IGNORE,
                    )
                    if (rowId != -1L) knownBaseIds.add(base.id)
                }

                val existingDocuments = HashSet<String>()
                database.rawQuery("SELECT id FROM documents", null).use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { existingDocuments.add(it) }
                }
                for (document in externalDocuments) {
                    if (document.baseId !in knownBaseIds) continue
                    if (document.id in existingDocuments) continue
                    val docValues = ContentValues().apply {
                        put("id", document.id)
                        put("baseId", document.baseId)
                        put("name", document.name)
                        put("mimeType", document.mimeType)
                        put("sizeBytes", document.sizeBytes)
                        put("charCount", document.charCount)
                        put("createdAt", document.createdAt)
                        put(
                            "originalPath",
                            relativeOriginalPath(
                                document.baseId, document.id, document.name, document.originalPath,
                            ),
                        )
                    }
                    val inserted = database.insertWithOnConflict(
                        "documents", null, docValues, SQLiteDatabase.CONFLICT_IGNORE,
                    )
                    if (inserted == -1L) continue

                    extDb.rawQuery(
                        "SELECT id, docName, chunkIndex, text FROM chunks WHERE documentId = ? " +
                            "ORDER BY chunkIndex ASC, id ASC",
                        arrayOf(document.id),
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val externalChunkId = cursor.getLong(0)
                            val docName = cursor.getString(1)?.takeIf { it.isNotBlank() }
                                ?: document.name
                            val chunkIndex = cursor.getInt(2)
                            val text = cursor.getString(3) ?: ""
                            val values = ContentValues().apply {
                                put("baseId", document.baseId)
                                put("documentId", document.id)
                                put("docName", docName)
                                put("chunkIndex", chunkIndex)
                                put("text", text)
                            }
                            val chunkId = if (externalChunkId > 0L && !chunkIdExists(database, externalChunkId)) {
                                values.put("id", externalChunkId)
                                database.insertOrThrow("chunks", null, values)
                            } else {
                                database.insertOrThrow("chunks", null, values)
                            }
                            val tokens = KnowledgeIndex.tokens(text).joinToString(" ")
                            database.execSQL(
                                "DELETE FROM chunks_fts WHERE rowid = ?",
                                arrayOf<Any>(chunkId),
                            )
                            database.execSQL(
                                "INSERT INTO chunks_fts(rowid, tokens) VALUES (?, ?)",
                                arrayOf<Any>(chunkId, tokens),
                            )
                        }
                    }
                    existingDocuments.add(document.id)
                    merged += 1
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            if (merged > 0) bumpRevision()
            return merged
        } catch (_: Throwable) {
            return 0
        } finally {
            runCatching { external?.close() }
        }
    }

    // ------------------------------------------------------------- internals

    private fun db(): SQLiteDatabase = helper.writableDatabase

    private fun normalizeBaseName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return DEFAULT_BASE_NAME
        return if (trimmed.length > MAX_BASE_NAME_LENGTH) {
            trimmed.substring(0, MAX_BASE_NAME_LENGTH)
        } else {
            trimmed
        }
    }

    private fun queryBases(
        where: String?,
        args: Array<String>?,
        orderBy: String?,
    ): List<KnowledgeBase> {
        val sql = buildString {
            append("SELECT b.id, b.name, b.createdAt, b.updatedAt, ")
            append("(SELECT COUNT(*) FROM documents d WHERE d.baseId = b.id), ")
            append("(SELECT COUNT(*) FROM chunks c WHERE c.baseId = b.id), ")
            append("(SELECT COALESCE(SUM(d.sizeBytes), 0) FROM documents d WHERE d.baseId = b.id) ")
            append("FROM bases b")
            if (where != null) append(" WHERE ").append(where)
            if (orderBy != null) append(" ORDER BY ").append(orderBy)
        }
        val result = ArrayList<KnowledgeBase>()
        db().rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    KnowledgeBase(
                        id = cursor.getString(0) ?: "",
                        name = cursor.getString(1) ?: "",
                        createdAt = cursor.getLong(2),
                        updatedAt = cursor.getLong(3),
                        documentCount = cursor.getInt(4),
                        chunkCount = cursor.getInt(5),
                        sizeBytes = cursor.getLong(6),
                    ),
                )
            }
        }
        return result
    }

    private fun baseExists(database: SQLiteDatabase, id: String): Boolean {
        database.rawQuery("SELECT 1 FROM bases WHERE id = ? LIMIT 1", arrayOf(id)).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun originalPathOf(database: SQLiteDatabase, documentId: String): String? {
        database.rawQuery(
            "SELECT originalPath FROM documents WHERE id = ?",
            arrayOf(documentId),
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    private fun chunkIdExists(database: SQLiteDatabase, id: Long): Boolean {
        database.rawQuery("SELECT 1 FROM chunks WHERE id = ? LIMIT 1", arrayOf(id.toString())).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun collectChunkIds(database: SQLiteDatabase, column: String, value: String): List<Long> {
        val ids = ArrayList<Long>()
        database.rawQuery("SELECT id FROM chunks WHERE $column = ?", arrayOf(value)).use { cursor ->
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
        }
        return ids
    }

    private fun deleteFtsRows(database: SQLiteDatabase, ids: List<Long>) {
        for (id in ids) {
            database.execSQL("DELETE FROM chunks_fts WHERE rowid = ?", arrayOf<Any>(id))
        }
    }

    private fun insertChunk(
        database: SQLiteDatabase,
        baseId: String,
        documentId: String,
        documentName: String,
        chunk: TextChunk,
    ) {
        val values = ContentValues().apply {
            put("baseId", baseId)
            put("documentId", documentId)
            put("docName", documentName)
            put("chunkIndex", chunk.index)
            put("text", chunk.text)
        }
        val chunkId = database.insertOrThrow("chunks", null, values)
        val tokens = KnowledgeIndex.tokens(chunk.text).joinToString(" ")
        database.execSQL(
            "INSERT INTO chunks_fts(rowid, tokens) VALUES (?, ?)",
            arrayOf<Any>(chunkId, tokens),
        )
    }

    private data class Candidate(
        val chunkId: Long,
        val baseId: String,
        val baseName: String,
        val documentId: String,
        val documentName: String,
        val chunkIndex: Int,
        val text: String,
    )

    private fun searchInternal(
        baseIds: List<String>?,
        queryVariants: List<String>,
        topK: Int,
        candidateLimit: Int,
        tuning: RetrievalTuning,
    ): List<RetrievalHit> {
        if (topK <= 0 || candidateLimit <= 0 || queryVariants.isEmpty()) return emptyList()
        val database = db()
        val limit = candidateLimit.coerceAtLeast(topK)
        val candidates = LinkedHashMap<Long, Candidate>()

        for (variant in queryVariants) {
            val match = KnowledgeIndex.ftsQuery(variant)
            if (match.isNotEmpty()) {
                val rows = try {
                    queryFts(database, match, baseIds, limit, useBm25 = true)
                } catch (_: Throwable) {
                    // FTS4 在部分 SQLite 构建中没有 bm25()，退回不带排序函数的 FTS 查询。
                    try {
                        queryFts(database, match, baseIds, limit, useBm25 = false)
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
                for (row in rows) candidates.putIfAbsent(row.chunkId, row)
            }
            // FTS 不可用或候选过少：LIKE 回退补充（单字符查询也依赖这里）。
            if (candidates.size < limit) {
                val rows = try {
                    queryLike(database, variant, baseIds, limit)
                } catch (_: Throwable) {
                    emptyList()
                }
                for (row in rows) candidates.putIfAbsent(row.chunkId, row)
            }
        }

        val scoredHits = ArrayList<RetrievalHit>()
        for (candidate in candidates.values) {
            val value = RetrievalScorer.scoreVariants(
                queryVariants,
                candidate.text,
                candidate.documentName,
                tuning,
            )
            if (value <= 0.0 || value < tuning.minScore) continue
            scoredHits.add(
                RetrievalHit(
                    baseId = candidate.baseId,
                    baseName = candidate.baseName,
                    documentId = candidate.documentId,
                    documentName = candidate.documentName,
                    chunkIndex = candidate.chunkIndex,
                    text = candidate.text,
                    score = value,
                ),
            )
        }
        scoredHits.sortWith(
            compareByDescending<RetrievalHit> { it.score }
                .thenBy { it.baseId }
                .thenBy { it.documentId }
                .thenBy { it.chunkIndex },
        )
        return ResultFusion.diversify(scoredHits, topK, tuning)
    }

    private fun queryFts(
        database: SQLiteDatabase,
        match: String,
        baseIds: List<String>?,
        limit: Int,
        useBm25: Boolean,
    ): List<Candidate> {
        val args = ArrayList<String>()
        val sql = StringBuilder(
            "SELECT c.id, c.baseId, b.name, c.documentId, c.docName, c.chunkIndex, c.text " +
                "FROM chunks_fts JOIN chunks c ON c.id = chunks_fts.rowid " +
                "JOIN bases b ON b.id = c.baseId WHERE chunks_fts.tokens MATCH ?",
        )
        args.add(match)
        appendBaseFilter(sql, args, "c.baseId", baseIds)
        if (useBm25) sql.append(" ORDER BY bm25(chunks_fts)")
        sql.append(" LIMIT ?")
        args.add(limit.toString())
        return database.rawQuery(sql.toString(), args.toTypedArray()).use { cursor ->
            readCandidates(cursor)
        }
    }

    private fun queryLike(
        database: SQLiteDatabase,
        query: String,
        baseIds: List<String>?,
        limit: Int,
    ): List<Candidate> {
        val tokens = KnowledgeIndex.tokens(query)
        val patterns = ArrayList<String>()
        patterns.add(query)
        for (token in tokens) {
            if (token != query && patterns.size < 16) patterns.add(token)
        }
        if (patterns.isEmpty()) return emptyList()
        val args = ArrayList<String>()
        val sql = StringBuilder(
            "SELECT c.id, c.baseId, b.name, c.documentId, c.docName, c.chunkIndex, c.text " +
                "FROM chunks c JOIN bases b ON b.id = c.baseId WHERE (",
        )
        for ((index, pattern) in patterns.withIndex()) {
            if (index > 0) sql.append(" OR ")
            sql.append("(c.text LIKE ? ESCAPE '\\' OR c.docName LIKE ? ESCAPE '\\')")
            val like = "%" + escapeLike(pattern) + "%"
            args.add(like)
            args.add(like)
        }
        sql.append(')')
        appendBaseFilter(sql, args, "c.baseId", baseIds)
        sql.append(" LIMIT ").append(limit)
        return database.rawQuery(sql.toString(), args.toTypedArray()).use { cursor ->
            readCandidates(cursor)
        }
    }

    private fun readCandidates(cursor: Cursor): List<Candidate> {
        val result = ArrayList<Candidate>()
        while (cursor.moveToNext()) {
            result.add(
                Candidate(
                    chunkId = cursor.getLong(0),
                    baseId = cursor.getString(1) ?: "",
                    baseName = cursor.getString(2) ?: "",
                    documentId = cursor.getString(3) ?: "",
                    documentName = cursor.getString(4) ?: "",
                    chunkIndex = cursor.getInt(5),
                    text = cursor.getString(6) ?: "",
                ),
            )
        }
        return result
    }

    private fun appendBaseFilter(
        sql: StringBuilder,
        args: MutableList<String>,
        column: String,
        baseIds: List<String>?,
    ) {
        if (baseIds == null) return
        sql.append(" AND ").append(column).append(" IN (")
        for ((index, id) in baseIds.withIndex()) {
            if (index > 0) sql.append(',')
            sql.append('?')
            args.add(id)
        }
        sql.append(')')
    }

    private fun escapeLike(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (ch in value) {
            if (ch == '\\' || ch == '%' || ch == '_') builder.append('\\')
            builder.append(ch)
        }
        return builder.toString()
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val temp = File(parent, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        } catch (t: Throwable) {
            runCatching { temp.delete() }
            throw t
        }
    }

    private fun sanitizeExtension(extension: String): String =
        extension.lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .take(8)

    private fun isSafeId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 64 &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private fun relativeOriginalPath(
        baseId: String,
        documentId: String,
        documentName: String,
        storedPath: String,
    ): String {
        val storedName = runCatching { File(storedPath).name }.getOrNull().orEmpty()
        if (isSafeFileName(storedName)) return "files/$baseId/$storedName"
        val extension = sanitizeExtension(KnowledgeText.normalizeExtension(documentName))
        val fileName = if (extension.isEmpty()) documentId else "$documentId.$extension"
        return "files/$baseId/$fileName"
    }

    private fun isSafeFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && name.length <= 128 &&
            name.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }

    /** 把 documents.originalPath 解析为文件（优先相对 knowledge 根目录）。 */
    private fun resolveOriginal(path: String): File? {
        if (path.isBlank()) return null
        val file = File(path)
        return if (file.isAbsolute) file else File(rootDir, path)
    }

    private fun isWithinRoot(file: File): Boolean {
        return try {
            val root = rootDir.canonicalPath + File.separator
            file.canonicalPath.startsWith(root)
        } catch (_: Throwable) {
            false
        }
    }

    private fun deleteRecursively(file: File) {
        try {
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        } catch (_: Throwable) {
            // 清理失败不影响数据库状态
        }
    }

    private fun closeHelper() {
        runCatching { helper.close() }
    }

    private fun reopen(): Boolean {
        return try {
            closeHelper()
            helper = KnowledgeDbHelper(appContext, dbFile.absolutePath)
            helper.writableDatabase
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun validateExternalDatabase(file: File): Boolean {
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { external ->
                validateSchema(external)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 校验外部数据库包含知识库所需表与列；缺失或损坏返回 false。 */
    private fun validateSchema(database: SQLiteDatabase): Boolean {
        return try {
            val required = mapOf(
                "bases" to setOf("id", "name", "createdAt", "updatedAt"),
                "documents" to setOf(
                    "id", "baseId", "name", "mimeType", "sizeBytes", "charCount", "createdAt",
                    "originalPath",
                ),
                "chunks" to setOf("id", "baseId", "documentId", "docName", "chunkIndex", "text"),
            )
            for ((table, columns) in required) {
                val existing = HashSet<String>()
                database.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                    val nameIndex = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIndex >= 0) existing.add(cursor.getString(nameIndex))
                    }
                }
                if (existing.isEmpty() || !existing.containsAll(columns)) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

}

private data class ExternalBase(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
)

private data class ExternalDocument(
    val id: String,
    val baseId: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val charCount: Int,
    val createdAt: Long,
    val originalPath: String,
)

/**
 * knowledge.db 的 SQLiteOpenHelper（路径为绝对路径，Context.getDatabasePath 支持绝对路径）。
 * 建表语句带 IF NOT EXISTS，恢复的旧备份缺少版本号时也能安全打开。
 */
private class KnowledgeDbHelper(context: Context, path: String) :
    SQLiteOpenHelper(context.applicationContext ?: context, path, null, KNOWLEDGE_DATABASE_VERSION) {

    override fun onCreate(database: SQLiteDatabase) {
        createSchema(database)
    }

    override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        createSchema(database)
    }

    private fun createSchema(database: SQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS bases (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, createdAt INTEGER, updatedAt INTEGER)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS documents (" +
                "id TEXT PRIMARY KEY, baseId TEXT NOT NULL, name TEXT NOT NULL, mimeType TEXT, " +
                "sizeBytes INTEGER, charCount INTEGER, createdAt INTEGER, originalPath TEXT)",
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS chunks (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, baseId TEXT, documentId TEXT, docName TEXT, " +
                "chunkIndex INTEGER, text TEXT)",
        )
        database.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts4(tokens)")
        database.execSQL("CREATE INDEX IF NOT EXISTS idx_documents_baseId ON documents(baseId)")
        database.execSQL("CREATE INDEX IF NOT EXISTS idx_chunks_baseId ON chunks(baseId)")
        database.execSQL("CREATE INDEX IF NOT EXISTS idx_chunks_documentId ON chunks(documentId)")
    }
}
