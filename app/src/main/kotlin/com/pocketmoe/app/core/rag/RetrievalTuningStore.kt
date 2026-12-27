package com.pocketmoe.app.core.rag

import android.content.Context
import com.pocketmoe.app.core.util.MiniJson
import java.io.File
import java.io.FileOutputStream

/**
 * 检索调优参数的本地存储：`filesDir/knowledge/retrieval-tuning.json`。
 *
 * 纯文件读写，内容为 [RetrievalTuning.toMap] 的 JSON。读取失败或文件缺失时回退到
 * [RetrievalTuning.DEFAULT]；写入使用临时文件 + rename，避免半写状态。
 * 所有方法线程安全，应在 IO 线程调用（检索服务内部已经放在 IO）。
 */
class RetrievalTuningStore(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val rootDir = File(appContext.filesDir, "knowledge")
    private val file = File(rootDir, "retrieval-tuning.json")

    /** 每次成功保存/重置/重置为备份内容后递增，用于检索缓存失效。 */
    @Volatile
    var revision: Long = 0L
        private set

    @Synchronized
    fun load(): RetrievalTuning {
        return try {
            if (file.isFile) {
                RetrievalTuning.decode(file.readText(Charsets.UTF_8)).sanitized()
            } else {
                RetrievalTuning.DEFAULT.sanitized()
            }
        } catch (_: Throwable) {
            RetrievalTuning.DEFAULT.sanitized()
        }
    }

    @Synchronized
    fun save(tuning: RetrievalTuning): RetrievalTuning {
        val normalized = tuning.sanitized()
        return try {
            if (!rootDir.isDirectory) rootDir.mkdirs()
            writeAtomically(file, MiniJson.stringify(normalized.toMap()).toByteArray(Charsets.UTF_8))
            revision += 1
            normalized
        } catch (_: Throwable) {
            // 写入失败时保留内存中的值仍生效；调用方可通过 load() 发现未持久化。
            revision += 1
            normalized
        }
    }

    @Synchronized
    fun reset(): RetrievalTuning = save(RetrievalTuning.DEFAULT)

    /** 备份恢复后调用：丢弃任何依赖文件的缓存并递增版本。 */
    @Synchronized
    fun reload() {
        revision += 1
    }

    /** 供备份使用：当前参数 JSON 文件（不存在时返回 null）。 */
    @Synchronized
    fun exportFile(): File? = if (file.isFile) file else null

    internal fun writeFromBackup(bytes: ByteArray) {
        try {
            if (!rootDir.isDirectory) rootDir.mkdirs()
            writeAtomically(file, bytes)
            revision += 1
        } catch (_: Throwable) {
            // 备份恢复失败不抛异常，保留默认参数。
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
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
}
