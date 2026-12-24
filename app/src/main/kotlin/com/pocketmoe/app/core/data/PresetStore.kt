package com.pocketmoe.app.core.data

import android.content.Context
import com.pocketmoe.app.core.presets.AssistantPreset
import com.pocketmoe.app.core.presets.AssistantPresets
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 预设助手的 JSON 持久化存储。
 *
 * 文件位于应用私有目录 `filesDir/presets.json`，格式为顶层 JSON 数组。
 * 每次 list/find 都直接读盘，不做内存缓存，避免备份恢复后读到旧数据。
 * 写入采用临时文件 + 重命名的方式；文件损坏时备份原文件并回退到内置预设。
 */
class PresetStore(private val context: Context) {
    private val file = File(context.filesDir, FILE_NAME)
    private val writeTempFile = File(context.filesDir, "$FILE_NAME.tmp")
    private var corruptBackupDone = false

    /** 列出全部预设；文件不存在时用内置预设初始化并写盘。 */
    @Synchronized
    fun list(): List<AssistantPreset> {
        if (!file.isFile) {
            val builtins = AssistantPresets.builtins()
            writeAll(builtins)
            return builtins
        }
        val parsed = try {
            val raw = file.readText()
            if (raw.isBlank()) emptyList() else parseList(raw)
        } catch (_: Throwable) {
            emptyList()
        }
        if (parsed.isNotEmpty()) return parsed
        backupCorruptFile()
        val builtins = AssistantPresets.builtins()
        writeAll(builtins)
        return builtins
    }

    /** 按 id 查找预设，总是重新读盘。 */
    @Synchronized
    fun find(id: String): AssistantPreset? = list().firstOrNull { it.id == id }

    /**
     * 按 id 覆盖或追加预设。
     *
     * @return 校验通过并写入成功时返回 true；id/名称为空或参数不合法时返回 false。
     */
    @Synchronized
    fun save(preset: AssistantPreset): Boolean {
        if (preset.id.isBlank() || preset.name.isBlank()) return false
        if (AssistantPresets.validate(preset.name, preset.systemPrompt, preset.temperature, preset.maxTokens) != null) {
            return false
        }
        val all = list().toMutableList()
        val index = all.indexOfFirst { it.id == preset.id }
        if (index >= 0) all[index] = preset else all.add(preset)
        writeAll(all)
        return true
    }

    /**
     * 删除自定义预设。通用助手与任何内置预设（builtIn=true）不允许删除。
     *
     * @return 删除成功返回 true，否则返回 false。
     */
    @Synchronized
    fun delete(id: String): Boolean {
        val all = list().toMutableList()
        val target = all.firstOrNull { it.id == id } ?: return false
        if (id == AssistantPresets.GENERAL_ID || target.builtIn) return false
        all.remove(target)
        writeAll(all)
        return true
    }

    /** 整体替换预设列表：过滤无效项，去重（后者覆盖），缺少 general 时补回内置通用助手。 */
    @Synchronized
    fun replaceAll(presets: List<AssistantPreset>) {
        val merged = dedupe(presets.filter { isValid(it) })
        if (merged.none { it.id == AssistantPresets.GENERAL_ID }) {
            merged.add(0, builtinGeneral())
        }
        writeAll(merged)
    }

    /**
     * 按 id 合并预设，传入的预设覆盖同 id 的现有项，其余追加；确保 general 存在。
     *
     * @return 合并后的预设总数。
     */
    @Synchronized
    fun mergeAll(presets: List<AssistantPreset>): Int {
        val all = list().toMutableList()
        for (preset in presets) {
            if (!isValid(preset)) continue
            val index = all.indexOfFirst { it.id == preset.id }
            if (index >= 0) all[index] = preset else all.add(preset)
        }
        if (all.none { it.id == AssistantPresets.GENERAL_ID }) {
            all.add(0, builtinGeneral())
        }
        writeAll(all)
        return all.size
    }

    /** 导出当前全部预设为 JSON 字符串。 */
    @Synchronized
    fun exportJson(): String = serialize(list())

    /**
     * 用 JSON 整体替换预设。解析失败时不抛出、不改动现有文件。
     *
     * @return 解析并写入成功返回 true，失败返回 false。
     */
    @Synchronized
    fun replaceAllJson(raw: String): Boolean {
        val parsed = parseJsonSafely(raw) ?: return false
        replaceAll(parsed)
        return true
    }

    /**
     * 用 JSON 按 id 合并预设。解析失败时不抛出、不改动现有文件。
     *
     * @return 合并后的预设总数；解析失败返回 0。
     */
    @Synchronized
    fun mergeAllJson(raw: String): Int {
        val parsed = parseJsonSafely(raw) ?: return 0
        return mergeAll(parsed)
    }

    private fun parseJsonSafely(raw: String): List<AssistantPreset>? = try {
        parseList(raw)
    } catch (_: Throwable) {
        null
    }

    private fun parseList(raw: String): List<AssistantPreset> {
        val array = JSONArray(raw)
        val result = ArrayList<AssistantPreset>(array.length())
        for (index in 0 until array.length()) {
            val o = array.optJSONObject(index) ?: continue
            val preset = parsePreset(o) ?: continue
            result.add(preset)
        }
        return result
    }

    private fun parsePreset(o: JSONObject): AssistantPreset? {
        val id = if (o.isNull("id")) "" else o.optString("id").trim()
        val name = if (o.isNull("name")) "" else o.optString("name").trim()
        if (id.isEmpty() || name.isEmpty()) return null

        val tools = o.optJSONArray("defaultTools")?.let { arr ->
            (0 until arr.length()).mapNotNull { index ->
                arr.optString(index).trim().takeIf { it.isNotEmpty() }
            }
        } ?: emptyList()

        val temperature = when (val raw = o.opt("temperature")) {
            null, JSONObject.NULL -> null
            is Number -> raw.toFloat()
            is String -> raw.trim().toFloatOrNull()
            else -> null
        }
        val maxTokens = when (val raw = o.opt("maxTokens")) {
            null, JSONObject.NULL -> null
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
        val knowledgeBaseId = when (val raw = o.opt("knowledgeBaseId")) {
            null, JSONObject.NULL -> null
            else -> raw.toString().trim().takeIf { it.isNotEmpty() }
        }

        val preset = AssistantPreset(
            id = id,
            name = name,
            description = if (o.isNull("description")) "" else o.optString("description", ""),
            systemPrompt = if (o.isNull("systemPrompt")) "" else o.optString("systemPrompt", ""),
            temperature = temperature,
            maxTokens = maxTokens,
            defaultTools = tools,
            knowledgeBaseId = knowledgeBaseId,
            builtIn = o.optBoolean("builtIn", false),
        )
        return preset.takeIf { isValid(it) }
    }

    private fun isValid(preset: AssistantPreset): Boolean {
        if (preset.id.isBlank() || preset.name.isBlank()) return false
        return AssistantPresets.validate(
            preset.name,
            preset.systemPrompt,
            preset.temperature,
            preset.maxTokens,
        ) == null
    }

    /** 去重：同 id 时后面的项覆盖前面的项，并保持首次出现的位置。 */
    private fun dedupe(presets: List<AssistantPreset>): MutableList<AssistantPreset> {
        val result = ArrayList<AssistantPreset>(presets.size)
        for (preset in presets) {
            val index = result.indexOfFirst { it.id == preset.id }
            if (index >= 0) result[index] = preset else result.add(preset)
        }
        return result
    }

    private fun builtinGeneral(): AssistantPreset =
        AssistantPresets.builtins().first { it.id == AssistantPresets.GENERAL_ID }

    private fun backupCorruptFile() {
        if (corruptBackupDone) return
        corruptBackupDone = true
        runCatching {
            if (file.isFile) {
                file.copyTo(
                    File(context.filesDir, "$FILE_NAME.corrupt-${System.currentTimeMillis()}"),
                    overwrite = false,
                )
            }
        }
    }

    private fun serialize(presets: List<AssistantPreset>): String {
        val array = JSONArray()
        for (p in presets) {
            val o = JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("description", p.description)
                .put("systemPrompt", p.systemPrompt)
                .put("temperature", p.temperature?.toDouble() ?: JSONObject.NULL)
                .put("maxTokens", p.maxTokens ?: JSONObject.NULL)
                .put("defaultTools", JSONArray(p.defaultTools))
                .put("knowledgeBaseId", p.knowledgeBaseId ?: JSONObject.NULL)
                .put("builtIn", p.builtIn)
            array.put(o)
        }
        return array.toString()
    }

    private fun writeAll(presets: List<AssistantPreset>) {
        val bytes = serialize(presets).toByteArray(Charsets.UTF_8)
        FileOutputStream(writeTempFile).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        if (!writeTempFile.renameTo(file)) {
            writeTempFile.copyTo(file, overwrite = true)
            writeTempFile.delete()
        }
    }

    private companion object {
        const val FILE_NAME = "presets.json"
    }
}
