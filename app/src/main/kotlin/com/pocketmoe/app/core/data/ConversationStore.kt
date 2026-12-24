package com.pocketmoe.app.core.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class ChatMessage(
    val role: String,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    /** Knowledge-base citation lines shown below an assistant reply. */
    val citations: List<String> = emptyList(),
    /** Non-null for role == TOOL: one collapsible card describing a tool call. */
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolResult: String? = null,
    val toolError: Boolean = false,
) {
    companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
        const val TOOL = "tool"
    }
}

data class Conversation(
    val id: String,
    val title: String,
    val messages: List<ChatMessage>,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val pinned: Boolean = false,
    /** Preset id currently applied to this conversation; null means the general preset. */
    val presetId: String? = null,
    /** Knowledge base selected for this conversation; null means none. */
    val knowledgeBaseId: String? = null,
)

/**
 * Multi-conversation store: all conversations live in one JSON file and the
 * currently active id is tracked separately. The legacy single-conversation
 * file is migrated on first read.
 */
class ConversationStore(private val context: Context) {
    private val file = File(context.filesDir, "conversations.json")
    private val legacyFile = File(context.filesDir, "conversation.json")
    private val selectedFile = File(context.filesDir, "selected_conversation.txt")
    private val writeTempFile = File(context.filesDir, "conversations.json.tmp")
    private var corruptBackupDone = false

    suspend fun loadAsync(): Conversation = withContext(Dispatchers.IO) { load() }

    suspend fun listAsync(): List<Conversation> = withContext(Dispatchers.IO) { list() }

    suspend fun saveAsync(conversation: Conversation) {
        withContext(Dispatchers.IO) { save(conversation) }
    }

    suspend fun deleteAsync(id: String) {
        withContext(Dispatchers.IO) { delete(id) }
    }

    @Synchronized
    fun list(): List<Conversation> = readAll().sortedWith(
        compareByDescending<Conversation> { it.pinned }.thenByDescending { it.updatedAt },
    )

    @Synchronized
    fun load(): Conversation {
        val all = readAll()
        val selected = selectedId(all)
        val conversation = selected?.let { id -> all.firstOrNull { it.id == id } }
        if (conversation != null) return conversation
        val created = newConversation()
        save(created)
        select(created.id)
        return created
    }

    @Synchronized
    fun find(id: String): Conversation? = readAll().firstOrNull { it.id == id }

    @Synchronized
    fun selectedId(): String? = selectedId(readAll())

    @Synchronized
    fun select(id: String) {
        if (readAll().none { it.id == id }) return
        selectedFile.writeText("$id\n")
    }

    @Synchronized
    fun save(conversation: Conversation) {
        val all = readAll().toMutableList()
        val index = all.indexOfFirst { it.id == conversation.id }
        val now = System.currentTimeMillis()
        val normalized = conversation.copy(
            title = normalizeTitle(conversation.title, conversation.messages),
            createdAt = if (index >= 0) all[index].createdAt else conversation.createdAt,
            updatedAt = now,
        )
        if (index >= 0) all[index] = normalized else all.add(normalized)
        writeAll(all)
    }

    @Synchronized
    fun delete(id: String) {
        val all = readAll().toMutableList()
        if (!all.removeAll { it.id == id }) return
        writeAll(all)
        if (selectedFile.exists() && selectedFile.readText().trim() == id) {
            val next = all.maxByOrNull { it.updatedAt }?.id
            if (next != null) selectedFile.writeText("$next\n") else selectedFile.delete()
        }
    }

    /** Deletes every conversation and the selection pointer. */
    fun clear() {
        file.delete()
        selectedFile.delete()
        legacyFile.delete()
    }

    fun newConversation(): Conversation =
        Conversation(
            id = UUID.randomUUID().toString(),
            title = "新对话",
            messages = emptyList(),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )

    private fun selectedId(all: List<Conversation>): String? {
        if (all.isEmpty()) return null
        val stored = if (selectedFile.isFile) selectedFile.readText().trim() else ""
        if (stored.isNotEmpty() && all.any { it.id == stored }) return stored
        return all.maxByOrNull { it.updatedAt }?.id
    }

    private fun normalizeTitle(title: String, messages: List<ChatMessage>): String {
        val candidate = title.trim()
        if (candidate.isNotEmpty() && candidate !in GENERIC_TITLES) return candidate.take(40)
        val first = messages.firstOrNull { it.role == ChatMessage.USER }?.text.orEmpty()
        val line = first.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return line.take(28).ifBlank { "新对话" }
    }

    private fun readAll(): List<Conversation> {
        val conversations = try {
            if (file.isFile) parseConversations(file.readText()) else emptyList()
        } catch (_: Throwable) {
            if (file.isFile && !corruptBackupDone) {
                corruptBackupDone = true
                runCatching {
                    file.copyTo(
                        File(context.filesDir, "conversations.json.corrupt-${System.currentTimeMillis()}"),
                        overwrite = false,
                    )
                }
            }
            emptyList()
        }
        if (conversations.isNotEmpty() || !legacyFile.isFile) return conversations
        return try {
            val migrated = parseLegacy(legacyFile.readText())
            writeAll(listOf(migrated))
            migrated.let { listOf(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseConversations(raw: String): List<Conversation> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            val o = array.optJSONObject(index) ?: return@mapNotNull null
            parseConversation(o)
        }
    }

    private fun parseLegacy(raw: String): Conversation {
        val o = JSONObject(raw)
        return parseConversation(o)
    }

    private fun parseConversation(o: JSONObject): Conversation {
        val arr = o.optJSONArray("messages") ?: JSONArray()
        val messages = (0 until arr.length()).map { index ->
            val m = arr.getJSONObject(index)
            val citationArray = m.optJSONArray("citations")
            val citations = if (citationArray == null) {
                emptyList()
            } else {
                (0 until citationArray.length()).mapNotNull { i ->
                    citationArray.optString(i).takeIf { it.isNotBlank() }
                }
            }
            ChatMessage(
                role = m.optString("role"),
                text = m.optString("text"),
                timestamp = m.optLong("timestamp"),
                citations = citations,
                toolName = m.optString("toolName").takeIf { it.isNotBlank() },
                toolArgs = m.optString("toolArgs").takeIf { it.isNotBlank() },
                toolResult = m.optString("toolResult").takeIf { it.isNotBlank() },
                toolError = m.optBoolean("toolError", false),
            )
        }
        val now = System.currentTimeMillis()
        return Conversation(
            id = o.optString("id").takeIf { it.isNotBlank() && it != "active" }
                ?: UUID.randomUUID().toString(),
            title = normalizeTitle(o.optString("title", "新对话"), messages),
            messages = messages,
            createdAt = o.optLong("createdAt").takeIf { it > 0L } ?: now,
            updatedAt = o.optLong("updatedAt").takeIf { it > 0L } ?: now,
            pinned = o.optBoolean("pinned", false),
            presetId = o.optString("presetId").takeIf { it.isNotBlank() },
            knowledgeBaseId = o.optString("knowledgeBaseId").takeIf { it.isNotBlank() },
        )
    }

    private fun writeAll(all: List<Conversation>) {
        val array = JSONArray()
        for (c in all) {
            val messages = JSONArray()
        for (m in c.messages) {
            val citations = JSONArray()
            m.citations.forEach { citations.put(it) }
            val fields = JSONObject()
                .put("role", m.role)
                .put("text", m.text)
                .put("timestamp", m.timestamp)
            if (m.citations.isNotEmpty()) fields.put("citations", citations)
            m.toolName?.let { fields.put("toolName", it) }
            m.toolArgs?.let { fields.put("toolArgs", it) }
            m.toolResult?.let { fields.put("toolResult", it) }
            if (m.toolError) fields.put("toolError", true)
            messages.put(
                fields,
            )
        }
        val conversationJson = JSONObject()
            .put("id", c.id)
            .put("title", c.title)
            .put("createdAt", c.createdAt)
            .put("updatedAt", c.updatedAt)
            .put("messages", messages)
        if (c.pinned) conversationJson.put("pinned", true)
        c.presetId?.let { conversationJson.put("presetId", it) }
        c.knowledgeBaseId?.let { conversationJson.put("knowledgeBaseId", it) }
        array.put(conversationJson)
        }
        val bytes = array.toString().toByteArray(Charsets.UTF_8)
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
        val GENERIC_TITLES = setOf("新对话", "当前会话", "active")
    }
}
