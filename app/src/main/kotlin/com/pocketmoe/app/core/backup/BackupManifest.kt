package com.pocketmoe.app.core.backup

import com.pocketmoe.app.core.util.MiniJson

/**
 * 备份清单中的单个文件条目。
 *
 * @property path 相对于备份包根目录的路径，统一使用 `/` 分隔。
 * @property sha256 文件内容的 SHA-256 摘要（十六进制小写）。
 * @property size 文件字节大小。
 */
data class BackupEntry(
    val path: String,
    val sha256: String,
    val size: Long,
)

/**
 * 备份包清单，序列化后写入 ZIP 根目录的 `manifest.json`。
 *
 * @property schemaVersion 清单格式版本；当前只支持 [BackupManifestCodec.SUPPORTED_SCHEMA]。
 * @property appVersion 导出时的应用版本名。
 * @property createdAt 创建时间（毫秒时间戳）。
 * @property entries 备份包内除 `manifest.json` 之外的全部文件条目。
 * @property includeKnowledgeOriginals 导出选项：是否包含知识库原文副本。
 * @property includeAttachments 导出选项：是否包含对话附件。
 */
data class BackupManifest(
    val schemaVersion: Int = 1,
    val appVersion: String,
    val createdAt: Long,
    val entries: List<BackupEntry>,
    val includeKnowledgeOriginals: Boolean = true,
    val includeAttachments: Boolean = true,
)

/** 备份包或备份清单格式错误；消息为可直接展示的中文说明。 */
class BackupFormatException(message: String) : Exception(message)

/**
 * 备份清单的 JSON 编解码与校验。
 *
 * 编码使用 [MiniJson]；解码对不可信输入做严格校验：根节点必须是对象，
 * 必填字段缺失、类型错误、版本号不支持或条目字段非法都会抛出 [BackupFormatException]。
 */
object BackupManifestCodec {
    /** 当前支持的清单格式版本。 */
    const val SUPPORTED_SCHEMA: Int = 1

    /** 把清单编码为 JSON 文本。 */
    fun encode(manifest: BackupManifest): String = MiniJson.stringify(
        mapOf(
            "schemaVersion" to manifest.schemaVersion,
            "appVersion" to manifest.appVersion,
            "createdAt" to manifest.createdAt,
            "entries" to manifest.entries.map { entry ->
                mapOf(
                    "path" to entry.path,
                    "sha256" to entry.sha256,
                    "size" to entry.size,
                )
            },
            "includeKnowledgeOriginals" to manifest.includeKnowledgeOriginals,
            "includeAttachments" to manifest.includeAttachments,
        ),
    )

    /**
     * 解析并校验备份清单。
     *
     * 数字字段兼容 `Int`/`Long`/`Double` 等 JSON 解析结果：整数值的浮点数按整数接受，
     * 带小数部分的浮点数拒绝。
     *
     * @throws BackupFormatException 非法 JSON、缺字段、字段类型错误或版本不支持。
     */
    fun decode(text: String): BackupManifest {
        val parsed = try {
            MiniJson.parse(text)
        } catch (t: Throwable) {
            throw BackupFormatException("备份清单不是合法的 JSON：${t.message ?: t.javaClass.simpleName}")
        }
        val root = parsed as? Map<*, *>
            ?: throw BackupFormatException("备份清单格式错误：根节点应为对象")

        if (!root.containsKey("schemaVersion")) {
            throw BackupFormatException("备份清单缺少 schemaVersion 字段")
        }
        val schemaVersion = asLong(root["schemaVersion"])
            ?: throw BackupFormatException("备份清单的 schemaVersion 字段应为整数")
        if (schemaVersion != SUPPORTED_SCHEMA.toLong()) {
            throw BackupFormatException("不支持的备份清单版本：$schemaVersion（当前仅支持 $SUPPORTED_SCHEMA）")
        }

        if (!root.containsKey("appVersion")) {
            throw BackupFormatException("备份清单缺少 appVersion 字段")
        }
        val appVersion = root["appVersion"] as? String
            ?: throw BackupFormatException("备份清单的 appVersion 字段应为字符串")

        if (!root.containsKey("createdAt")) {
            throw BackupFormatException("备份清单缺少 createdAt 字段")
        }
        val createdAt = asLong(root["createdAt"])
            ?: throw BackupFormatException("备份清单的 createdAt 字段应为整数")

        if (!root.containsKey("entries")) {
            throw BackupFormatException("备份清单缺少 entries 字段")
        }
        val rawEntries = root["entries"] as? List<*>
            ?: throw BackupFormatException("备份清单的 entries 字段应为数组")
        val entries = rawEntries.mapIndexed { index, item ->
            val number = index + 1
            val entry = item as? Map<*, *>
                ?: throw BackupFormatException("备份清单第 $number 个条目应为对象")
            if (!entry.containsKey("path")) {
                throw BackupFormatException("备份清单第 $number 个条目缺少 path 字段")
            }
            val path = entry["path"] as? String
                ?: throw BackupFormatException("备份清单第 $number 个条目的 path 字段应为字符串")
            if (path.isBlank()) {
                throw BackupFormatException("备份清单第 $number 个条目的 path 字段不能为空")
            }
            if (!entry.containsKey("sha256")) {
                throw BackupFormatException("备份清单第 $number 个条目缺少 sha256 字段")
            }
            val sha256 = entry["sha256"] as? String
                ?: throw BackupFormatException("备份清单第 $number 个条目的 sha256 字段应为字符串")
            if (sha256.isBlank()) {
                throw BackupFormatException("备份清单第 $number 个条目的 sha256 字段不能为空")
            }
            if (!entry.containsKey("size")) {
                throw BackupFormatException("备份清单第 $number 个条目缺少 size 字段")
            }
            val size = asLong(entry["size"])
                ?: throw BackupFormatException("备份清单第 $number 个条目的 size 字段应为整数")
            if (size < 0L) {
                throw BackupFormatException("备份清单第 $number 个条目的 size 字段不能为负数")
            }
            BackupEntry(path = path, sha256 = sha256, size = size)
        }

        val includeKnowledgeOriginals = readBoolean(root, "includeKnowledgeOriginals", true)
        val includeAttachments = readBoolean(root, "includeAttachments", true)

        return BackupManifest(
            schemaVersion = SUPPORTED_SCHEMA,
            appVersion = appVersion,
            createdAt = createdAt,
            entries = entries,
            includeKnowledgeOriginals = includeKnowledgeOriginals,
            includeAttachments = includeAttachments,
        )
    }

    private fun readBoolean(root: Map<*, *>, key: String, default: Boolean): Boolean {
        if (!root.containsKey(key)) return default
        return root[key] as? Boolean
            ?: throw BackupFormatException("备份清单的 $key 字段应为布尔值")
    }

    private fun asLong(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Double -> doubleToLong(value)
        is Float -> doubleToLong(value.toDouble())
        is Number -> value.toString().toLongOrNull() ?: doubleToLong(value.toDouble())
        else -> null
    }

    private fun doubleToLong(value: Double): Long? {
        if (!value.isFinite()) return null
        if (value != kotlin.math.floor(value)) return null
        if (value < Long.MIN_VALUE.toDouble()) return null
        // Long.MAX_VALUE 转成 Double 会向上取整到 2^63，必须用严格小于避免溢出。
        if (value >= 9.223372036854776E18) return null
        return value.toLong()
    }
}
