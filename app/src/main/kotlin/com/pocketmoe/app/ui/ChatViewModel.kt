package com.pocketmoe.app.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pocketmoe.app.AppContainer
import com.pocketmoe.app.appContainer
import com.pocketmoe.app.core.chat.AttachmentKind
import com.pocketmoe.app.core.chat.ChatAttachment
import com.pocketmoe.app.core.chat.ChatBudget
import com.pocketmoe.app.core.chat.ContextCompressor
import com.pocketmoe.app.core.chat.ImageRgbLoader
import com.pocketmoe.app.core.data.ChatMessage
import com.pocketmoe.app.core.data.Conversation
import com.pocketmoe.app.core.device.DeviceGovernor
import com.pocketmoe.app.core.device.MemoryPressureLevel
import com.pocketmoe.app.core.device.RuntimePreset
import com.pocketmoe.app.core.model.DeviceProfile
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.core.net.SearchResult
import com.pocketmoe.app.core.net.WebSearchClient
import com.pocketmoe.app.core.presets.AssistantPreset
import com.pocketmoe.app.core.presets.AssistantPresets
import com.pocketmoe.app.core.rag.KnowledgeStore
import com.pocketmoe.app.core.rag.RetrievalHit
import com.pocketmoe.app.core.runtime.BackendPreference
import com.pocketmoe.app.core.runtime.GenerationConfig
import com.pocketmoe.app.core.runtime.GenerationEvent
import com.pocketmoe.app.core.runtime.GenerationStats
import com.pocketmoe.app.core.runtime.ImageInput
import com.pocketmoe.app.core.runtime.LoadConfig
import com.pocketmoe.app.core.runtime.PromptMessage
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimeSession
import com.pocketmoe.app.core.tools.CalculatorTool
import com.pocketmoe.app.core.tools.DateTimeTool
import com.pocketmoe.app.core.tools.ToolCall
import com.pocketmoe.app.core.tools.ToolOutcome
import com.pocketmoe.app.core.tools.ToolParse
import com.pocketmoe.app.core.tools.ToolProtocol
import com.pocketmoe.app.core.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal fun backendPreferenceFromSetting(value: String?): BackendPreference =
    BackendPreference.entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
        ?: BackendPreference.AUTO

enum class TurnOutcome {
    FINISHED,
    CANCELLED,
    ERROR,
}

enum class StatusTone {
    MUTED,
    WARN,
    ERROR,
    PRIMARY,
}

/** One-shot UI events emitted by [ChatViewModel]; render-only details stay in ChatFragment. */
sealed interface ChatEvent {
    val epoch: Long

    data class Status(
        override val epoch: Long,
        val text: String,
        val tone: StatusTone? = null,
    ) : ChatEvent

    data class AssistantStarted(override val epoch: Long) : ChatEvent

    data class AssistantText(override val epoch: Long, val text: String) : ChatEvent

    data class TurnFinalized(
        override val epoch: Long,
        val reply: String,
        val outcome: TurnOutcome,
        val statusText: String?,
        val restoreInput: String?,
        val citations: List<String> = emptyList(),
    ) : ChatEvent

    data class ConversationLoaded(
        override val epoch: Long,
        val failed: Boolean,
        val messageCount: Int,
    ) : ChatEvent

    data class ConversationActionCompleted(
        override val epoch: Long,
        val action: String,
        val messageCount: Int,
        val failed: Boolean = false,
        val changedCurrent: Boolean = true,
    ) : ChatEvent

    /** Removes the in-progress assistant bubble (a tool call replaced the streamed text). */
    data class AssistantReset(override val epoch: Long) : ChatEvent

    /** Appends one collapsible tool-call card to the transcript. */
    data class ToolCard(override val epoch: Long, val message: ChatMessage) : ChatEvent

    /** Asks the transcript to re-render from [ChatViewModel.messages] (edit/regenerate rollback). */
    data class MessagesChanged(override val epoch: Long, val messageCount: Int) : ChatEvent

    data class VoiceAutoSpeak(override val epoch: Long, val text: String) : ChatEvent

    data class StopVoice(override val epoch: Long) : ChatEvent
}

/** Result of validating a send request before the UI hands it to the ViewModel. */
sealed interface SendPreparation {
    data object Ignored : SendPreparation

    data class Rejected(val status: String, val tone: StatusTone?) : SendPreparation

    data class Ready(
        val text: String,
        val messageText: String,
        val model: ModelDescriptor,
        val imageAttachments: List<ChatAttachment> = emptyList(),
        val forcedTool: String? = null,
    ) : SendPreparation
}

private class ActiveTurn(
    val epoch: Long,
    val userMessage: ChatMessage,
    val inputText: String,
    val imageFiles: MutableList<File>,
    val forcedTool: String? = null,
    val previousMessages: List<ChatMessage>? = null,
    val previousInput: String? = null,
) {
    val output = StringBuilder()
    var backendName: String = ""
    var outcome: TurnOutcome? = null
    var stats: GenerationStats? = null
    var errorMessage: String? = null
    var stopRequested: Boolean = false
    var finalized: Boolean = false
    var lastRenderNs: Long = 0L
    var contextNotice: String? = null
    val citations = mutableListOf<String>()
}

/**
 * Owns the chat model: conversation state, inference session lifecycle (prewarm,
 * keep-alive, release), context budget/pressure, backend fallback and final persistence.
 * ChatFragment only renders state and handles view-only concerns (attachments UI, voice playback).
 */
class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val app: AppContainer = application.appContainer

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _conversationLoaded = MutableStateFlow(false)
    val conversationLoaded: StateFlow<Boolean> = _conversationLoaded.asStateFlow()

    private val _events = MutableSharedFlow<ChatEvent>(
        extraBufferCapacity = 128,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<ChatEvent> = _events.asSharedFlow()

    var currentConversationId: String? = null
        private set

    /** Incremented when the visible conversation changes; stale turn events carry the old epoch. */
    var conversationEpoch: Long = 0L
        private set

    private var currentSession: RuntimeSession? = null
    private var session: RuntimeSession?
        get() = currentSession
        set(value) {
            currentSession = value
            app.activeSession = value
        }
    private var visionProjectorLoaded = false
    private var job: Job? = null
    private var stopJob: Job? = null
    private var activeTurn: ActiveTurn? = null
    private var lastTurn: ActiveTurn? = null
    private var prewarmJob: Job? = null
    private var delayedReleaseJob: Job? = null
    private var loadJob: Job? = null
    private val conversationActionMutex = Mutex()
    private var appForeground = true
    private var viewAlive = false
    private var contextPressureCap = Int.MAX_VALUE
    private var activeContextSize = 0
    private var currentPinned = false
    private var currentPresetId: String? = null
    private var currentKnowledgeBaseId: String? = null

    private fun applyConversationMeta(conversation: Conversation) {
        currentPinned = conversation.pinned
        currentPresetId = conversation.presetId
        currentKnowledgeBaseId = conversation.knowledgeBaseId
    }

    /** Current conversation meta used when persisting messages. */
    private fun currentMeta(id: String, messages: List<ChatMessage>, title: String = ""): Conversation =
        Conversation(
            id = id,
            title = title,
            messages = messages,
            pinned = currentPinned,
            presetId = currentPresetId,
            knowledgeBaseId = currentKnowledgeBaseId,
        )

    fun setViewActive(active: Boolean) {
        viewAlive = active
    }

    fun isBusy(): Boolean = job != null || stopJob != null

    fun refreshModelOverview(): String {
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val contextTokens = (
            app.settings.contextSizeOverride.takeIf { it > 0 } ?: preset.contextTokens
            ).coerceAtMost(DeviceGovernor.MAX_CONTEXT_TOKENS)
        activeContextSize = contextTokens
        val model = app.modelStore.selectedId()?.let(app.modelStore::find)
        return model?.displayName?.take(16) ?: "未选择模型"
    }

    fun ensureConversationLoaded() {
        if (_conversationLoaded.value || loadJob?.isActive == true) return
        val startEpoch = conversationEpoch
        loadJob = viewModelScope.launch {
            val conversation = runCatching {
                app.conversationStore.loadAsync()
            }.getOrNull()
            if (conversation == null) {
                _conversationLoaded.value = true
                emit(ChatEvent.ConversationLoaded(startEpoch, failed = true, messageCount = 0))
                scheduleModelPrewarm()
                return@launch
            }
            if (conversationEpoch == startEpoch) {
                currentConversationId = conversation.id
                applyConversationMeta(conversation)
                _messages.value = conversation.messages
            }
            _conversationLoaded.value = true
            emit(
                ChatEvent.ConversationLoaded(
                    startEpoch,
                    failed = false,
                    messageCount = conversation.messages.size,
                ),
            )
            scheduleModelPrewarm()
        }
    }

    suspend fun listConversations(): List<Conversation> =
        withContext(Dispatchers.IO) { app.conversationStore.list() }

    fun switchConversation(id: String) {
        if (id == currentConversationId) {
            emit(ChatEvent.ConversationActionCompleted(conversationEpoch, "switch", _messages.value.size))
            return
        }
        releaseOnlyIfBusy()
        stopJob?.cancel()
        stopJob = null
        conversationEpoch += 1
        val epoch = conversationEpoch
        viewModelScope.launch {
            conversationActionMutex.withLock {
                val conversation = runCatching {
                    withContext(app.conversationDispatcher) {
                        val found = app.conversationStore.find(id)
                        if (found != null) app.conversationStore.select(found.id)
                        found
                    }
                }.getOrNull()
                if (epoch != conversationEpoch) return@withLock
                if (conversation == null) {
                    emit(
                        ChatEvent.ConversationActionCompleted(
                            epoch,
                            "switch",
                            _messages.value.size,
                            failed = true,
                        ),
                    )
                    return@withLock
                }
                currentConversationId = conversation.id
                applyConversationMeta(conversation)
                _messages.value = conversation.messages.toList()
                emit(ChatEvent.ConversationActionCompleted(epoch, "switch", conversation.messages.size))
            }
        }
    }

    fun startNewConversation() {
        releaseOnlyIfBusy()
        stopJob?.cancel()
        stopJob = null
        conversationEpoch += 1
        val epoch = conversationEpoch
        viewModelScope.launch {
            conversationActionMutex.withLock {
                val created = app.conversationStore.newConversation()
                val saved = runCatching {
                    withContext(app.conversationDispatcher) {
                        val seeded = created.copy(presetId = currentPresetId)
                        app.conversationStore.save(seeded)
                        app.conversationStore.select(seeded.id)
                    }
                }.isSuccess
                if (epoch != conversationEpoch) return@withLock
                if (saved) {
                    currentConversationId = created.id
                    currentPinned = false
                    currentKnowledgeBaseId = null
                    _messages.value = emptyList()
                    emit(ChatEvent.ConversationActionCompleted(epoch, "new", 0))
                } else {
                    emit(
                        ChatEvent.ConversationActionCompleted(
                            epoch,
                            "new",
                            _messages.value.size,
                            failed = true,
                        ),
                    )
                }
            }
        }
    }

    /** Deletes a conversation off the main thread; active-conversation replacement is reported via events. */
    fun deleteConversation(id: String) {
        val deletingCurrent = id == currentConversationId
        if (deletingCurrent) {
            releaseOnlyIfBusy()
            stopJob?.cancel()
            stopJob = null
            conversationEpoch += 1
        }
        val epoch = conversationEpoch
        viewModelScope.launch {
            conversationActionMutex.withLock {
                val result = runCatching {
                    withContext(app.conversationDispatcher) {
                        app.conversationStore.delete(id)
                        app.deletePromptCachesForConversation(id)
                        if (deletingCurrent) app.conversationStore.load() else null
                    }
                }
                val failed = result.isFailure
                val next = result.getOrNull()
                if (deletingCurrent && !failed && next != null && epoch == conversationEpoch) {
                    currentConversationId = next.id
                    applyConversationMeta(next)
                    _messages.value = next.messages.toList()
                }
                emit(
                    ChatEvent.ConversationActionCompleted(
                        epoch = epoch,
                        action = "delete",
                        messageCount = if (deletingCurrent) next?.messages?.size ?: _messages.value.size else _messages.value.size,
                        failed = failed || (deletingCurrent && next == null),
                        changedCurrent = deletingCurrent && !failed && next != null,
                    ),
                )
            }
        }
    }

    fun clearConversation() {
        conversationEpoch += 1
        val epoch = conversationEpoch
        activeTurn?.finalized = true
        activeTurn = null
        lastTurn = null
        stopJob?.cancel()
        stopJob = null
        val oldSession = session
        session = null
        visionProjectorLoaded = false
        job?.cancel()
        if (oldSession != null) app.sessionManager.enqueueClose(app.ioScope, oldSession)
        val oldId = currentConversationId
        viewModelScope.launch {
            conversationActionMutex.withLock {
                val created = app.conversationStore.newConversation()
                val result = runCatching {
                    withContext(app.conversationDispatcher) {
                        if (oldId != null) {
                            app.conversationStore.delete(oldId)
                            app.deletePromptCachesForConversation(oldId)
                        }
                        val seeded = created.copy(presetId = currentPresetId)
                        app.conversationStore.save(seeded)
                        app.conversationStore.select(seeded.id)
                    }
                }
                if (epoch != conversationEpoch) return@withLock
                if (result.isSuccess) {
                    currentConversationId = created.id
                    currentPinned = false
                    currentKnowledgeBaseId = null
                    _messages.value = emptyList()
                    emit(ChatEvent.ConversationActionCompleted(epoch, "clear", 0))
                } else {
                    emit(
                        ChatEvent.ConversationActionCompleted(
                            epoch,
                            "clear",
                            _messages.value.size,
                            failed = true,
                        ),
                    )
                }
            }
        }
    }

    fun prepareSend(
        rawTextInput: String,
        attachments: List<ChatAttachment>,
        forcedTool: String? = null,
    ): SendPreparation {
        if (job != null || stopJob != null) return SendPreparation.Ignored
        if (!_conversationLoaded.value) {
            return SendPreparation.Rejected("正在加载会话…", null)
        }
        prewarmJob?.cancel()
        prewarmJob = null
        val rawText = rawTextInput.trim()
        if (rawText.isEmpty() && attachments.isEmpty() && forcedTool != ToolRegistry.DATETIME) {
            return SendPreparation.Ignored
        }
        val model = app.modelStore.selectedId()?.let(app.modelStore::find)
            ?: return SendPreparation.Rejected(
                "请先到「模型」页导入并选择一个 GGUF 模型",
                null,
            )
        val directImages = attachments.filter { it.kind == AttachmentKind.IMAGE }
        if (directImages.isNotEmpty()) {
            val mmProj = model.mmProjPath?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (mmProj == null || !mmProj.isFile) {
                return SendPreparation.Rejected(
                    "当前模型缺少视觉投影（mmproj）。请在「模型」页重新下载带视觉投影的模型",
                    StatusTone.WARN,
                )
            }
        }
        if (!forcedTool.isNullOrBlank()) {
            when (forcedTool) {
                ToolRegistry.CALCULATOR ->
                    if (rawText.isEmpty()) return SendPreparation.Rejected("请先输入要计算的表达式", StatusTone.WARN)
                ToolRegistry.WEB_SEARCH -> {
                    if (!app.settings.webSearchEnabled) {
                        return SendPreparation.Rejected("联网搜索未开启，请先到「设置」开启", StatusTone.WARN)
                    }
                    if (rawText.isEmpty()) return SendPreparation.Rejected("请先输入搜索内容", StatusTone.WARN)
                }
                ToolRegistry.KNOWLEDGE_SEARCH -> {
                    if (currentKnowledgeBaseId == null) {
                        return SendPreparation.Rejected("当前会话未选择知识库", StatusTone.WARN)
                    }
                    if (rawText.isEmpty()) return SendPreparation.Rejected("请先输入要检索的问题", StatusTone.WARN)
                }
            }
        }
        val text = rawText.ifEmpty {
            if (forcedTool == ToolRegistry.DATETIME) "现在几点？" else "请阅读以下附件内容并回答。"
        }
        val attachmentBlock = if (attachments.isEmpty()) {
            ""
        } else {
            try {
                app.attachmentStore.promptBlock(attachments)
            } catch (t: Throwable) {
                return SendPreparation.Rejected(
                    "读取附件失败：${t.message ?: t.javaClass.simpleName}",
                    StatusTone.ERROR,
                )
            }
        }
        val messageText = if (attachmentBlock.isBlank()) text else "$text\n\n$attachmentBlock"
        return SendPreparation.Ready(
            text = text,
            messageText = messageText,
            model = model,
            imageAttachments = directImages,
            forcedTool = forcedTool?.takeIf { it.isNotBlank() },
        )
    }

    fun startTurn(send: SendPreparation.Ready) {
        val userMessage = ChatMessage(ChatMessage.USER, send.messageText)
        _messages.value = _messages.value + userMessage
        startPreparedTurn(send, userMessage, snapshot = null, previousInput = null)
    }

    private fun startPreparedTurn(
        send: SendPreparation.Ready,
        userMessage: ChatMessage,
        snapshot: List<ChatMessage>?,
        previousInput: String?,
    ) {
        val model = send.model
        val turn = ActiveTurn(
            epoch = conversationEpoch,
            userMessage = userMessage,
            inputText = send.text,
            imageFiles = send.imageAttachments.map { File(it.localPath) }.toMutableList(),
            forcedTool = send.forcedTool,
            previousMessages = snapshot,
            previousInput = previousInput,
        )
        activeTurn = turn
        lastTurn = turn
        val profile = app.deviceProfile()
        val preset = app.preset(profile)
        val baseContextSize = (
            app.settings.contextSizeOverride.takeIf { it > 0 } ?: preset.contextTokens
            ).coerceAtMost(DeviceGovernor.MAX_CONTEXT_TOKENS)
        recoverContextPressure(profile, baseContextSize)
        val contextSize = baseContextSize.coerceAtMost(contextPressureCap)
        activeContextSize = contextSize
        val effectiveThreads = app.settings.threadsOverride
            .takeIf { it > 0 }
            ?.coerceIn(1, 4)
            ?: preset.threads
        val preference = backendPreferenceFromSetting(app.settings.backendPreference)
        emit(ChatEvent.Status(turn.epoch, "正在准备…  ${model.displayName}"))
        val launched = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runTurn(
                turn = turn,
                model = model,
                preset = preset,
                contextSize = contextSize,
                effectiveThreads = effectiveThreads,
                preference = preference,
                imageAttachments = send.imageAttachments,
            )
        }
        job = launched
        launched.start()
    }

    // ---------------------------------------------------------------- replay

    private fun currentModelOrNull(): ModelDescriptor? =
        app.modelStore.selectedId()?.let(app.modelStore::find)

    fun presetList(): List<AssistantPreset> = app.presetStore.list()

    fun currentPreset(): AssistantPreset {
        val presets = app.presetStore.list()
        val wanted = currentPresetId ?: AssistantPresets.GENERAL_ID
        return presets.firstOrNull { it.id == wanted }
            ?: presets.firstOrNull { it.id == AssistantPresets.GENERAL_ID }
            ?: AssistantPresets.builtins().first()
    }

    fun currentKnowledgeBaseId(): String? = currentKnowledgeBaseId

    fun setConversationPreset(presetId: String?) {
        viewModelScope.launch {
            val presets = withContext(Dispatchers.IO) {
                runCatching { app.presetStore.list() }.getOrDefault(AssistantPresets.builtins())
            }
            val resolved = presets.firstOrNull { it.id == presetId }
                ?: presets.firstOrNull { it.id == AssistantPresets.GENERAL_ID }
            currentPresetId = resolved?.id?.takeIf { it != AssistantPresets.GENERAL_ID }
            val defaultBase = resolved?.knowledgeBaseId
            if (!defaultBase.isNullOrBlank()) {
                val exists = withContext(Dispatchers.IO) {
                    runCatching { app.knowledgeStore.findBase(defaultBase) != null }.getOrDefault(false)
                }
                if (exists) currentKnowledgeBaseId = defaultBase
            }
            persistConversationMeta()
            emit(ChatEvent.ConversationActionCompleted(conversationEpoch, "meta", _messages.value.size, changedCurrent = false))
        }
    }

    fun setKnowledgeBase(baseId: String?) {
        viewModelScope.launch {
            val resolved = baseId?.takeIf { it.isNotBlank() }?.let { id ->
                if (withContext(Dispatchers.IO) {
                        runCatching { app.knowledgeStore.findBase(id) != null }.getOrDefault(false)
                    }
                ) id else null
            }
            currentKnowledgeBaseId = resolved
            persistConversationMeta()
            emit(ChatEvent.ConversationActionCompleted(conversationEpoch, "meta", _messages.value.size, changedCurrent = false))
        }
    }

    private fun persistConversationMeta() {
        val id = currentConversationId ?: return
        app.conversationScope.launch {
            runCatching {
                val found = app.conversationStore.find(id) ?: return@runCatching
                app.conversationStore.save(
                    found.copy(presetId = currentPresetId, knowledgeBaseId = currentKnowledgeBaseId),
                )
            }
        }
    }

    fun renameConversation(id: String, title: String) {
        val name = title.trim()
        if (name.isEmpty()) return
        val epoch = conversationEpoch
        app.conversationScope.launch {
            runCatching {
                val found = app.conversationStore.find(id) ?: return@runCatching
                app.conversationStore.save(found.copy(title = name))
            }
            emit(ChatEvent.ConversationActionCompleted(epoch, "rename", _messages.value.size, changedCurrent = false))
        }
    }

    fun setPinned(id: String, pinned: Boolean) {
        val epoch = conversationEpoch
        app.conversationScope.launch {
            runCatching {
                val found = app.conversationStore.find(id) ?: return@runCatching
                app.conversationStore.save(found.copy(pinned = pinned))
            }
            emit(ChatEvent.ConversationActionCompleted(epoch, "pin", _messages.value.size, changedCurrent = false))
        }
    }

    suspend fun exportConversation(id: String, format: String): String? = withContext(Dispatchers.IO) {
        val stored = app.conversationStore.find(id) ?: return@withContext null
        val conversation = if (id == currentConversationId && _conversationLoaded.value) {
            stored.copy(messages = _messages.value.toList())
        } else {
            stored
        }
        if (format == "json") {
            val arr = JSONArray()
            for (m in conversation.messages) {
                val o = JSONObject().put("role", m.role).put("text", m.text).put("timestamp", m.timestamp)
                if (m.citations.isNotEmpty()) o.put("citations", JSONArray(m.citations))
                m.toolName?.let { o.put("toolName", it) }
                m.toolArgs?.let { o.put("toolArgs", it) }
                m.toolResult?.let { o.put("toolResult", it) }
                if (m.toolError) o.put("toolError", true)
                arr.put(o)
            }
            JSONObject()
                .put("id", conversation.id)
                .put("title", conversation.title)
                .put("createdAt", conversation.createdAt)
                .put("updatedAt", conversation.updatedAt)
                .put("pinned", conversation.pinned)
                .put("presetId", conversation.presetId ?: JSONObject.NULL)
                .put("knowledgeBaseId", conversation.knowledgeBaseId ?: JSONObject.NULL)
                .put("messages", arr)
                .toString(2)
        } else {
            buildString {
                append("# ").append(conversation.title).append("\n\n")
                for (m in conversation.messages) {
                    when (m.role) {
                        ChatMessage.USER -> append("**用户**\n\n").append(m.text).append("\n\n")
                        ChatMessage.ASSISTANT -> {
                            append("**助手**\n\n").append(m.text).append("\n\n")
                            if (m.citations.isNotEmpty()) {
                                append("> 引用：").append(m.citations.joinToString("；")).append("\n\n")
                            }
                        }
                        ChatMessage.TOOL -> append("> 工具 ")
                            .append(m.toolName.orEmpty())
                            .append("：")
                            .append(m.toolArgs.orEmpty())
                            .append(" → ")
                            .append((m.toolResult ?: "").replace('\n', ' '))
                            .append("\n\n")
                    }
                }
            }
        }
    }

    /** Re-runs the last user turn, dropping only the trailing assistant reply. */
    fun regenerateLast(): String? {
        if (job != null || stopJob != null) return "文本回复仍在生成，请稍候"
        if (!_conversationLoaded.value) return "正在加载会话…"
        val messages = _messages.value
        val last = messages.lastOrNull()
        if (last == null || last.role != ChatMessage.ASSISTANT) return "没有可重新生成的助手回复"
        val userIndex = messages.indices.lastOrNull { messages[it].role == ChatMessage.USER }
            ?: return "找不到对应的用户消息"
        val model = currentModelOrNull()
            ?: return "请先到「模型」页导入并选择一个 GGUF 模型"
        val snapshot = messages
        val userMessage = messages[userIndex]
        val trimmed = messages.subList(0, messages.lastIndex).toList()
        _messages.value = trimmed
        persistMessages(trimmed)
        val ready = SendPreparation.Ready(
            text = userMessage.text,
            messageText = userMessage.text,
            model = model,
        )
        startPreparedTurn(ready, userMessage, snapshot, userMessage.text)
        emit(ChatEvent.MessagesChanged(conversationEpoch, trimmed.size))
        return null
    }

    /** Replaces a user message and drops everything after it, then resends. */
    fun editAndResend(index: Int, newText: String): String? {
        if (job != null || stopJob != null) return "文本回复仍在生成，请稍候"
        if (!_conversationLoaded.value) return "正在加载会话…"
        val messages = _messages.value
        val target = messages.getOrNull(index) ?: return "找不到这条消息"
        if (target.role != ChatMessage.USER) return "只能编辑用户消息"
        val text = newText.trim()
        if (text.isEmpty()) return "消息内容不能为空"
        val model = currentModelOrNull()
            ?: return "请先到「模型」页导入并选择一个 GGUF 模型"
        val snapshot = messages
        val newUser = ChatMessage(ChatMessage.USER, text)
        val truncated = messages.subList(0, index) + newUser
        _messages.value = truncated
        persistMessages(truncated)
        val ready = SendPreparation.Ready(text = text, messageText = text, model = model)
        startPreparedTurn(ready, newUser, snapshot, text)
        emit(ChatEvent.MessagesChanged(conversationEpoch, truncated.size))
        return null
    }

    private suspend fun runTurn(
        turn: ActiveTurn,
        model: ModelDescriptor,
        preset: RuntimePreset,
        contextSize: Int,
        effectiveThreads: Int,
        preference: BackendPreference,
        imageAttachments: List<ChatAttachment>,
    ) {
        val self = currentCoroutineContext()[Job]
        var cancellation: CancellationException? = null
        val needVision = imageAttachments.isNotEmpty()
        val failedBackends = mutableSetOf<RuntimeBackend>()
        try {
            currentCoroutineContext().ensureActive()
            val rgbImages = withContext(Dispatchers.IO) {
                imageAttachments.map { attachment -> ImageRgbLoader.load(File(attachment.localPath)) }
            }
            currentCoroutineContext().ensureActive()
            val imageInputs = rgbImages.map { ImageInput(it.rgb, it.width, it.height) }

            val activePreset = currentPreset()
            val baseConfig = GenerationConfig.from(app.settings)
            val enabledTools = enabledTools(activePreset)
            val mergedSystemPrompt = AssistantPresets.mergeSystemPrompt(
                activePreset.systemPrompt,
                baseConfig.systemPrompt,
            )
            val toolInstructions = if (enabledTools.isNotEmpty()) {
                ToolProtocol.instructions(enabledTools)
            } else {
                ""
            }
            val systemPrompt = listOf(mergedSystemPrompt, toolInstructions)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
            val genConfig = baseConfig.copy(
                maxTokens = activePreset.maxTokens ?: baseConfig.maxTokens,
                temperature = activePreset.temperature ?: baseConfig.temperature,
                systemPrompt = systemPrompt,
            )
            val stopStrings = genConfig.stopStrings
            val query = turn.inputText.trim()
                .takeIf { it.isNotEmpty() && it != "请阅读以下附件内容并回答。" }

            var searchContext: String? = null
            var searchNotice: String? = null
            if (app.settings.webSearchEnabled && !needVision && query != null) {
                emit(ChatEvent.Status(turn.epoch, "正在联网搜索…"))
                val searchResult = withContext(Dispatchers.IO) {
                    runCatching {
                        WebSearchClient.search(
                            query = query,
                            maxResults = 5,
                            fetchPages = true,
                            pageBudgetChars = if (contextSize >= 4096) 900 else 500,
                        )
                    }.getOrNull()
                }
                currentCoroutineContext().ensureActive()
                if (searchResult != null && searchResult.results.isNotEmpty()) {
                    val maxChars = when {
                        contextSize >= 8192 -> 3200
                        contextSize >= 4096 -> 2200
                        else -> 1000
                    }
                    searchContext = formatSearchContext(searchResult.results, maxChars)
                    searchNotice = "联网搜索 ${searchResult.results.size} 条"
                } else {
                    searchNotice = "联网搜索失败"
                }
            }

            // Knowledge base auto retrieval: unified local + bound remote retrieval with
            // fused ranking, diagnostics and budget-aware trimming. Blocks are kept in a
            // mutable list so the prompt builder can drop trailing blocks when the budget is tight.
            val knowledgeBlocks = mutableListOf<Pair<String, String>>()
            var knowledgeDropped = 0
            var knowledgeNotice: String? = null
            var knowledgeFailure: String? = null
            val knowledgeBaseId = currentKnowledgeBaseId
            if (
                knowledgeBaseId != null &&
                ToolRegistry.KNOWLEDGE_SEARCH in enabledTools &&
                query != null
            ) {
                emit(ChatEvent.Status(turn.epoch, "正在检索知识库…"))
                val outcome = withTimeoutOrNull(KNOWLEDGE_AUTO_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            app.knowledgeRetriever.retrieve(
                                baseIds = listOf(knowledgeBaseId),
                                query = query,
                                topK = MAX_KNOWLEDGE_CHUNKS,
                            )
                        }.getOrNull()
                    }
                }
                currentCoroutineContext().ensureActive()
                val hits = outcome?.hits.orEmpty()
                knowledgeFailure = outcome?.diagnostics?.failureNotice()
                if (hits.isEmpty()) {
                    knowledgeNotice = when {
                        outcome == null -> "知识库检索超时或失败"
                        knowledgeFailure != null -> "知识库未检索到相关片段（$knowledgeFailure）"
                        else -> "知识库未检索到相关片段"
                    }.take(220)
                } else {
                    val budgetChars = when {
                        contextSize >= 8192 -> 3200
                        contextSize >= 4096 -> 2200
                        else -> 1200
                    }
                    var usedChars = 0
                    hits.take(MAX_KNOWLEDGE_CHUNKS).forEach { hit ->
                        val text = hit.text.replace(Regex("\\s+"), " ").trim()
                        val citation = knowledgeCitation(hit)
                        val block = "【知识库 ${knowledgeBlocks.size + 1}】$citation\n$text"
                        if (usedChars + block.length <= budgetChars || knowledgeBlocks.isEmpty()) {
                            knowledgeBlocks.add(block to citation)
                            usedChars += block.length + 2
                        } else {
                            knowledgeDropped += 1
                        }
                    }
                    knowledgeNotice = if (knowledgeBlocks.isEmpty()) {
                        "上下文预算不足，未能注入知识库引用"
                    } else if (knowledgeDropped > 0) {
                        "知识库引用超出上下文预算，已保留 ${knowledgeBlocks.size} 条（$knowledgeDropped 条未注入）"
                    } else {
                        "知识库引用 ${knowledgeBlocks.size} 条"
                    } + knowledgeInjectedSuffix(knowledgeBlocks, knowledgeFailure)
                }
            }

            var toolContext = StringBuilder()
            var toolRoundsUsed = 0
            var toolNotice: String? = null
            var correctionUsed = false
            var maxRoundsNotified = false
            var bubbleActive = false
            var finalizeNow = false

            turn.forcedTool?.takeIf { it.isNotBlank() }?.let { forced ->
                val call = forcedToolCall(forced, turn.inputText)
                if (call != null) {
                    toolRoundsUsed += 1
                    val card = executeToolCall(turn, call, enabledTools, query)
                    toolContext.append(toolContextBlock(card))
                }
            }

            toolLoop@ while (!finalizeNow) {
                currentCoroutineContext().ensureActive()
                if (conversationEpoch != turn.epoch) throw CancellationException("会话已清空")
                var attempts = 0
                var droppedCount = 0
                var contextTrimNotice: String? = null
                val promptBudget = ChatBudget.promptBudgetForImages(
                    contextSize,
                    genConfig.maxTokens,
                    imageInputs.size,
                )
                while (true) {
                    attempts += 1
                    currentCoroutineContext().ensureActive()
                    var existing = session
                    if (existing != null && needVision && !visionProjectorLoaded) {
                        session = null
                        visionProjectorLoaded = false
                        app.sessionManager.enqueueClose(app.ioScope, existing)
                        existing = null
                    }
                    val active = if (existing != null) {
                        existing
                    } else {
                        emit(ChatEvent.Status(turn.epoch, "正在加载模型…  ${model.displayName}"))
                        val cachePath = withContext(Dispatchers.IO) {
                            app.promptCachePath(model, currentConversationId)
                        }
                        val loaded = app.sessionManager.withLifecycle {
                            app.sessionManager.awaitClosed()
                            currentCoroutineContext().ensureActive()
                            app.runtime.load(
                                model,
                                LoadConfig(
                                    contextSize = contextSize,
                                    threads = effectiveThreads,
                                    batchSize = 1024,
                                    maxParallel = preset.maxParallel,
                                    backendPreference = preference,
                                    mmProjPath = if (needVision) model.mmProjPath else null,
                                    promptCachePath = if (app.settings.prefixCacheEnabled) cachePath else null,
                                    excludeBackends = failedBackends.toSet(),
                                    mtpEnabled = app.settings.mtpEnabled && !needVision,
                                    mtpDraftMax = app.settings.mtpDraftMax,
                                    kvCacheMode = app.settings.kvCacheMode,
                                    prefixCacheEnabled = app.settings.prefixCacheEnabled,
                                ),
                            )
                        }
                        if (!currentCoroutineContext().isActive || conversationEpoch != turn.epoch) {
                            app.sessionManager.enqueueClose(app.ioScope, loaded)
                            throw CancellationException("模型加载已取消")
                        }
                        session = loaded
                        visionProjectorLoaded = needVision
                        loaded
                    }

                    currentCoroutineContext().ensureActive()
                    if (conversationEpoch != turn.epoch) throw CancellationException("会话已清空")
                    turn.backendName = active.info.backend.displayName
                    emit(
                        ChatEvent.Status(
                            turn.epoch,
                            "生成中…  ${model.displayName} · ${turn.backendName}",
                        ),
                    )

                    droppedCount = 0
                    contextTrimNotice = null
                    val prompt = withContext(Dispatchers.IO) {
                        fun extraKnowledge(): String =
                            knowledgeBlocks.joinToString("\n\n") { it.first }

                        fun makePrompt(history: List<ChatMessage>): String = active.formatPrompt(
                            buildPromptMessages(
                                systemPrompt = genConfig.systemPrompt,
                                imageAttachments = imageAttachments,
                                history = history,
                                searchContext = searchContext,
                                knowledgeContext = extraKnowledge().ifBlank { null },
                                toolContext = toolContext.toString().ifBlank { null },
                            ),
                        )

                        var history = _messages.value
                        var promptText = makePrompt(history)
                        if (active.countTokens(promptText) > promptBudget) {
                            if (app.settings.contextCompressionEnabled) {
                                val compressed = ContextCompressor.compress(
                                    history = history,
                                    budget = promptBudget,
                                    tokenCount = { candidate -> active.countTokens(makePrompt(candidate)) },
                                )
                                history = compressed.history
                                droppedCount = compressed.droppedMessages
                                contextTrimNotice = when {
                                    compressed.usedSummary -> {
                                        "已压缩 ${compressed.compressedMessages} 条较早消息为摘要（${compressed.summaryChars} 字）"
                                    }
                                    compressed.droppedMessages > 0 -> {
                                        "已折叠 ${compressed.droppedMessages} 条较早消息"
                                    }
                                    else -> null
                                }
                            } else {
                                val trimmed = ChatBudget.trimHistory(history, promptBudget) { candidate ->
                                    active.countTokens(makePrompt(candidate))
                                }
                                history = trimmed.history
                                droppedCount = trimmed.dropped
                                contextTrimNotice = if (trimmed.dropped > 0) {
                                    "已折叠 ${trimmed.dropped} 条较早消息"
                                } else {
                                    null
                                }
                            }
                            promptText = makePrompt(history)
                        }
                        // Still too large: drop trailing knowledge blocks one by one
                        // instead of silently cutting citations in the middle.
                        while (
                            active.countTokens(promptText) > promptBudget &&
                            knowledgeBlocks.size > 1
                        ) {
                            knowledgeBlocks.removeAt(knowledgeBlocks.lastIndex)
                            knowledgeDropped += 1
                            promptText = makePrompt(history)
                        }
                        if (active.countTokens(promptText) > promptBudget && knowledgeBlocks.isNotEmpty()) {
                            knowledgeBlocks.clear()
                            knowledgeDropped += 1
                            promptText = makePrompt(history)
                        }
                        if (active.countTokens(promptText) > promptBudget && toolContext.length > 600) {
                            toolContext = StringBuilder(
                                toolContext.toString().take(600) + "\n…（工具结果过长，已截断）",
                            )
                            promptText = makePrompt(history)
                        }
                        promptText
                    }
                    knowledgeNotice = if (knowledgeBaseId == null || ToolRegistry.KNOWLEDGE_SEARCH !in enabledTools) {
                        knowledgeNotice
                    } else if (knowledgeBlocks.isEmpty()) {
                        if (knowledgeDropped > 0) {
                            "上下文预算不足，未能注入知识库引用" + knowledgeFailureSuffix(knowledgeFailure)
                        } else {
                            knowledgeNotice
                        }
                    } else if (knowledgeDropped > 0) {
                        "知识库引用超出上下文预算，已保留 ${knowledgeBlocks.size} 条（$knowledgeDropped 条未注入）" +
                            knowledgeInjectedSuffix(knowledgeBlocks, knowledgeFailure)
                    } else {
                        "知识库引用 ${knowledgeBlocks.size} 条" +
                            knowledgeInjectedSuffix(knowledgeBlocks, knowledgeFailure)
                    }
                    toolNotice = if (toolRoundsUsed > 0) "工具调用 $toolRoundsUsed 次" else null
                    val trimNotice = contextTrimNotice
                    turn.contextNotice = buildList {
                        if (!trimNotice.isNullOrBlank()) add(trimNotice)
                        else if (droppedCount > 0) add("已折叠 $droppedCount 条较早消息")
                        searchNotice?.let(::add)
                        knowledgeNotice?.let(::add)
                        toolNotice?.let(::add)
                    }.joinToString(" · ").ifBlank { null }
                    emit(
                        ChatEvent.Status(
                            turn.epoch,
                            buildString {
                                append("生成中…  ")
                                append(model.displayName)
                                append(" · ")
                                append(turn.backendName)
                                turn.contextNotice?.let {
                                    append(" · ")
                                    append(it)
                                }
                            },
                        ),
                    )
                    currentCoroutineContext().ensureActive()
                    if (conversationEpoch != turn.epoch) throw CancellationException("会话已清空")

                    if (!bubbleActive) {
                        bubbleActive = true
                        emit(ChatEvent.AssistantStarted(turn.epoch))
                    }
                    turn.outcome = null
                    turn.errorMessage = null
                    turn.stats = null
                    turn.output.setLength(0)
                    active.generate(
                        genConfig.toRequest(
                            prompt = prompt,
                            images = imageInputs,
                        ),
                    ).collect { event ->
                        if (conversationEpoch != turn.epoch) throw CancellationException("会话已清空")
                        when (event) {
                            is GenerationEvent.Token -> {
                                if (turn.outcome == TurnOutcome.FINISHED) return@collect
                                turn.output.append(event.text)
                                if (stopStrings.isNotEmpty()) {
                                    val current = turn.output.toString()
                                    val hit = ChatBudget.findStopIndex(current, stopStrings)
                                    if (hit != null) {
                                        turn.output.setLength(hit)
                                        turn.outcome = TurnOutcome.FINISHED
                                        emit(
                                            ChatEvent.AssistantText(
                                                turn.epoch,
                                                turn.output.toString(),
                                            ),
                                        )
                                        active.cancel()
                                        return@collect
                                    }
                                }
                                if (event.text.isNotEmpty()) {
                                    val now = System.nanoTime()
                                    if (now - turn.lastRenderNs >= UI_TOKEN_RENDER_INTERVAL_NS) {
                                        turn.lastRenderNs = now
                                        emit(
                                            ChatEvent.AssistantText(
                                                turn.epoch,
                                                turn.output.toString(),
                                            ),
                                        )
                                    }
                                }
                            }
                            is GenerationEvent.Finished -> {
                                if (turn.outcome == null) {
                                    turn.outcome = TurnOutcome.FINISHED
                                    turn.stats = event.stats
                                }
                            }
                            is GenerationEvent.Cancelled -> {
                                if (turn.outcome == null) {
                                    turn.outcome = TurnOutcome.CANCELLED
                                    turn.stats = event.stats
                                }
                            }
                            is GenerationEvent.Error -> {
                                if (turn.outcome != TurnOutcome.FINISHED) {
                                    turn.outcome = TurnOutcome.ERROR
                                    turn.errorMessage = event.message
                                }
                            }
                        }
                    }
                    if (turn.outcome == null) {
                        turn.outcome = TurnOutcome.ERROR
                        turn.errorMessage = "生成意外结束：未收到终止事件"
                    }
                    val failedBackend = active.info.backend
                    if (
                        preference == BackendPreference.AUTO &&
                        failedBackend != RuntimeBackend.CPU &&
                        turn.outcome == TurnOutcome.ERROR &&
                        turn.output.isEmpty() &&
                        attempts < 3 &&
                        failedBackends.add(failedBackend)
                    ) {
                        emit(
                            ChatEvent.Status(
                                turn.epoch,
                                "后端 ${failedBackend.displayName} 运行失败，正在降级重试…",
                            ),
                        )
                        session = null
                        visionProjectorLoaded = false
                        app.sessionManager.enqueueClose(app.ioScope, active)
                        continue
                    }
                    break
                }

                if (turn.outcome == TurnOutcome.FINISHED && !turn.stopRequested) {
                    val parsed = ToolProtocol.parseToolCall(turn.output.toString())
                    if (parsed is ToolParse.Call) {
                        if (toolRoundsUsed >= MAX_TOOL_ROUNDS) {
                            if (!maxRoundsNotified) {
                                maxRoundsNotified = true
                                resetAssistantBubble(turn)
                                bubbleActive = false
                                toolContext.append("\n【系统提示】本次对话的工具调用已达上限（$MAX_TOOL_ROUNDS 次），请直接回答用户，不要再输出工具调用 JSON。\n")
                                continue@toolLoop
                            }
                        } else {
                            toolRoundsUsed += 1
                            resetAssistantBubble(turn)
                            bubbleActive = false
                            val card = executeToolCall(turn, parsed.call, enabledTools, query)
                            toolContext.append(toolContextBlock(card))
                            continue@toolLoop
                        }
                    } else if (
                        parsed is ToolParse.Invalid &&
                        !correctionUsed &&
                        toolRoundsUsed < MAX_TOOL_ROUNDS
                    ) {
                        correctionUsed = true
                        resetAssistantBubble(turn)
                        bubbleActive = false
                        toolContext.append(
                            "\n【系统提示】上一次输出不是合法的工具调用 JSON。若需调用工具，请严格按协议只输出一个 JSON 对象；否则直接回答。\n",
                        )
                        continue@toolLoop
                    }
                }
                finalizeNow = true
            }
            for ((_, citation) in knowledgeBlocks) addCitation(turn, citation)
        } catch (cancelled: CancellationException) {
            if (turn.outcome == null) turn.outcome = TurnOutcome.CANCELLED
            cancellation = cancelled
        } catch (t: Throwable) {
            if (turn.outcome != TurnOutcome.FINISHED) {
                turn.outcome = TurnOutcome.ERROR
                turn.errorMessage = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            }
        } finally {
            try {
                if (needVision) {
                    val visionSession = session
                    if (visionSession != null) {
                        withContext(Dispatchers.IO + NonCancellable) {
                            runCatching { visionSession.dropVisionProjector() }
                        }
                    }
                    visionProjectorLoaded = false
                }
                if (!turn.finalized) {
                    val outcome = turn.outcome ?: TurnOutcome.ERROR
                    finalizeTurn(turn, outcome, announce = !turn.stopRequested)
                }
            } finally {
                turn.imageFiles.forEach { file -> file.delete() }
                turn.imageFiles.clear()
                if (job === self) job = null
            }
        }
        if (cancellation != null) throw cancellation
        if (
            turn.outcome == TurnOutcome.FINISHED &&
            !turn.stopRequested &&
            app.settings.ttsAutoSpeak &&
            turn.output.isNotBlank()
        ) {
            emit(ChatEvent.VoiceAutoSpeak(turn.epoch, turn.output.toString()))
        }
    }

    private fun resetAssistantBubble(turn: ActiveTurn) {
        turn.output.setLength(0)
        turn.stats = null
        turn.outcome = null
        turn.errorMessage = null
        emit(ChatEvent.AssistantReset(turn.epoch))
    }

    private fun enabledTools(preset: AssistantPreset): List<String> {
        val defaults = preset.defaultTools.ifEmpty { ToolRegistry.ALL }
        val result = mutableListOf<String>()
        if (ToolRegistry.CALCULATOR in defaults && app.settings.calculatorToolEnabled) {
            result += ToolRegistry.CALCULATOR
        }
        if (ToolRegistry.DATETIME in defaults && app.settings.dateTimeToolEnabled) {
            result += ToolRegistry.DATETIME
        }
        if (ToolRegistry.WEB_SEARCH in defaults && app.settings.webSearchEnabled) {
            result += ToolRegistry.WEB_SEARCH
        }
        if (ToolRegistry.KNOWLEDGE_SEARCH in defaults && app.settings.knowledgeToolEnabled) {
            result += ToolRegistry.KNOWLEDGE_SEARCH
        }
        return result
    }

    private fun forcedToolCall(tool: String, inputText: String): ToolCall? {
        val text = inputText.trim()
        return when (tool) {
            ToolRegistry.CALCULATOR -> ToolCall(
                tool,
                mapOf(
                    "expression" to text
                        .removePrefix("计算：")
                        .removePrefix("计算:")
                        .trim(),
                ),
            )
            ToolRegistry.DATETIME -> ToolCall(tool, emptyMap())
            ToolRegistry.WEB_SEARCH -> ToolCall(tool, mapOf("query" to text))
            ToolRegistry.KNOWLEDGE_SEARCH -> ToolCall(tool, mapOf("query" to text))
            else -> null
        }
    }

    private fun toolContextBlock(card: ChatMessage): String = buildString {
        append("\n【工具 ").append(card.toolName.orEmpty()).append(" 调用】\n")
        if (!card.toolArgs.isNullOrBlank()) append("参数：").append(card.toolArgs).append('\n')
        if (card.toolError) {
            append("错误：").append(card.toolResult.orEmpty()).append('\n')
        } else {
            append("结果：\n").append(card.toolResult.orEmpty()).append('\n')
        }
    }

    private fun addCitation(turn: ActiveTurn, citation: String) {
        if (citation.isNotBlank() && citation !in turn.citations) turn.citations.add(citation)
    }

    private suspend fun executeToolCall(
        turn: ActiveTurn,
        call: ToolCall,
        enabledTools: List<String>,
        fallbackQuery: String?,
    ): ChatMessage {
        val tool = call.name
        val enabled = tool in ToolRegistry.ALL && tool in enabledTools
        var ok = true
        var resultText = ""
        if (!enabled) {
            ok = false
            resultText = "工具未启用：${ToolRegistry.displayName(tool)}"
        } else {
            val outcome: ToolOutcome = try {
                when (tool) {
                    ToolRegistry.CALCULATOR -> {
                        val expression = (call.arguments["expression"]
                            ?: call.arguments["expr"]
                            ?: call.arguments.values.firstOrNull()).orEmpty()
                        CalculatorTool.calculate(expression)
                    }
                    ToolRegistry.DATETIME -> ToolOutcome.Ok(DateTimeTool.describe())
                    ToolRegistry.WEB_SEARCH -> {
                        val q = call.arguments["query"] ?: fallbackQuery.orEmpty()
                        if (!app.settings.webSearchEnabled) {
                            ToolOutcome.Fail("联网搜索未开启")
                        } else {
                            searchForTool(q)
                        }
                    }
                    ToolRegistry.KNOWLEDGE_SEARCH -> {
                        val q = call.arguments["query"] ?: fallbackQuery.orEmpty()
                        knowledgeForTool(q, turn)
                    }
                    else -> ToolOutcome.Fail("未知工具")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                ToolOutcome.Fail(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
            }
            when (outcome) {
                is ToolOutcome.Ok -> resultText = outcome.text
                is ToolOutcome.Fail -> {
                    ok = false
                    resultText = outcome.message
                }
            }
        }
        val card = ChatMessage(
            role = ChatMessage.TOOL,
            text = "",
            toolName = ToolRegistry.displayName(tool),
            toolArgs = ToolRegistry.argumentSummary(tool, call.arguments).ifBlank { null },
            toolResult = resultText.take(MAX_TOOL_RESULT_CHARS),
            toolError = !ok,
        )
        _messages.value = _messages.value + card
        persist(turn)
        emit(ChatEvent.ToolCard(turn.epoch, card))
        emit(
            ChatEvent.Status(
                turn.epoch,
                if (ok) "工具 ${ToolRegistry.displayName(tool)} 已完成" else "工具 ${ToolRegistry.displayName(tool)} 失败",
            ),
        )
        return card
    }

    private suspend fun searchForTool(queryText: String): ToolOutcome {
        val q = queryText.trim()
        if (q.isEmpty()) return ToolOutcome.Fail("搜索内容为空")
        val result = withTimeoutOrNull(TOOL_SEARCH_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    WebSearchClient.search(
                        query = q,
                        maxResults = 4,
                        fetchPages = true,
                        pageBudgetChars = 600,
                    )
                }.getOrNull()
            }
        } ?: return ToolOutcome.Fail("搜索超时")
        if (result.results.isEmpty()) {
            return ToolOutcome.Fail(result.error?.takeIf { it.isNotBlank() } ?: "没有搜索结果")
        }
        return ToolOutcome.Ok(formatSearchContext(result.results, 1800))
    }

    private suspend fun knowledgeForTool(queryText: String, turn: ActiveTurn): ToolOutcome {
        val q = queryText.trim()
        if (q.isEmpty()) return ToolOutcome.Fail("检索内容为空")
        val baseId = currentKnowledgeBaseId ?: return ToolOutcome.Fail("当前会话未选择知识库")
        val outcome = withTimeoutOrNull(TOOL_KNOWLEDGE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    app.knowledgeRetriever.retrieve(
                        baseIds = listOf(baseId),
                        query = q,
                        topK = MAX_KNOWLEDGE_CHUNKS,
                    )
                }.getOrNull()
            }
        } ?: return ToolOutcome.Fail("知识库检索超时")
        val hits = outcome.hits
        val failure = outcome.diagnostics.failureNotice()
        if (hits.isEmpty()) {
            return ToolOutcome.Fail(
                failure?.let { "知识库中没有找到相关内容（$it）" } ?: "知识库中没有找到相关内容",
            )
        }
        val text = buildString {
            hits.forEachIndexed { index, hit: RetrievalHit ->
                if (index > 0) append("\n\n")
                val citation = knowledgeCitation(hit)
                append("【知识库 ${index + 1}】$citation\n")
                append(hit.text.replace(Regex("\\s+"), " ").take(700))
                addCitation(turn, citation)
            }
            failure?.let { append("\n\n提示：部分远程知识库检索失败（").append(it).append("）") }
        }
        return ToolOutcome.Ok(text)
    }

    /** 引用标签：本地命中保持原格式；远程命中附加来源连接与远程库名。 */
    private fun knowledgeCitation(hit: RetrievalHit): String {
        val base = "《${hit.documentName}》· 第 ${hit.chunkIndex + 1} 块"
        return if (hit.source == "local" || hit.sourceLabel.isBlank()) {
            base
        } else {
            "《${hit.documentName}》· ${hit.sourceLabel}（远程）· 第 ${hit.chunkIndex + 1} 块"
        }
    }

    private fun knowledgeInjectedSuffix(blocks: List<Pair<String, String>>, failure: String?): String {
        val remote = blocks.count { it.second.contains("（远程）") }
        return buildString {
            if (remote > 0) append("，其中远程 $remote 条")
            if (failure != null) append(" · 部分远程源失败：").append(failure)
        }.take(160)
    }

    private fun knowledgeFailureSuffix(failure: String?): String =
        failure?.let { " · 部分远程源失败：$it" }?.take(160).orEmpty()

    fun stopGeneration() {
        val currentJob = job ?: return
        if (stopJob != null) return
        val turn = activeTurn
        val epoch = conversationEpoch
        turn?.stopRequested = true
        emit(ChatEvent.Status(epoch, "正在停止…"))

        val oldSession = session
        session = null
        visionProjectorLoaded = false
        currentJob.cancel()
        oldSession?.let { app.sessionManager.enqueueClose(app.ioScope, it) }

        val launched = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                currentJob.join()
                app.sessionManager.awaitClosed()
                if (conversationEpoch == epoch) {
                    if (turn != null) {
                        if (!turn.finalized) {
                            finalizeTurn(turn, turn.outcome ?: TurnOutcome.CANCELLED, announce = false)
                        }
                        emit(ChatEvent.Status(epoch, statusFor(turn)))
                    } else {
                        emit(ChatEvent.Status(epoch, "已停止"))
                    }
                }
            } finally {
                if (stopJob === self) stopJob = null
            }
        }
        stopJob = launched
        launched.start()
    }

    /** Releases the text model before ZipVoice playback (called from the Fragment's voice flow). */
    suspend fun releaseTextSession() {
        val oldSession = session
        session = null
        visionProjectorLoaded = false
        if (oldSession != null) app.sessionManager.enqueueClose(app.ioScope, oldSession)
        app.sessionManager.awaitClosed()
    }

    fun onAppStart() {
        appForeground = true
        delayedReleaseJob?.cancel()
        delayedReleaseJob = null
        if (viewAlive && session == null && job == null && stopJob == null) {
            scheduleModelPrewarm()
        }
    }

    fun onAppStop() {
        appForeground = false
        // Keep a short grace period so quick app switches can reuse the loaded
        // model; active generations are still cancelled and released immediately.
        if (job != null || stopJob != null || activeTurn != null) {
            releaseSession()
        } else {
            delayedReleaseJob?.cancel()
            delayedReleaseJob = viewModelScope.launch {
                delay(SESSION_KEEP_ALIVE_MS)
                if (!appForeground) releaseSession()
            }
        }
    }

    fun onViewDestroyed() {
        viewAlive = false
        delayedReleaseJob?.cancel()
        delayedReleaseJob = null
        releaseSession()
    }

    private fun scheduleModelPrewarm() {
        // Disabled: loading a 4B model on Hexagon allocates several GB of
        // FastRPC/DSP buffers (observed ~3.4GB in logcat). Doing this before
        // the user explicitly sends a message caused HyperOS UMMS pressure
        // and foreground kills. Load lazily on the first send instead.
        prewarmJob?.cancel()
        prewarmJob = null
    }

    private fun releaseOnlyIfBusy() {
        if (job != null || stopJob != null || activeTurn != null) {
            releaseSession()
        }
    }

    private fun releaseSession() {
        prewarmJob?.cancel()
        prewarmJob = null
        delayedReleaseJob?.cancel()
        delayedReleaseJob = null
        emit(ChatEvent.StopVoice(conversationEpoch))
        val oldSession = session
        session = null
        visionProjectorLoaded = false
        job?.cancel()
        if (oldSession != null) app.sessionManager.enqueueClose(app.ioScope, oldSession)
        val turn = activeTurn ?: lastTurn.takeIf { stopJob != null }
        if (turn != null && conversationEpoch == turn.epoch) {
            val outcome = turn.outcome ?: TurnOutcome.CANCELLED
            if (!turn.finalized) finalizeTurn(turn, outcome, announce = false)
            emit(ChatEvent.Status(turn.epoch, statusFor(turn)))
        }
        stopJob?.cancel()
        stopJob = null
    }

    fun handleMemoryTrim(level: Int) {
        val pressure = DeviceGovernor.classifyPressure(app.deviceProfile())
        val critical = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            pressure == MemoryPressureLevel.CRITICAL
        if (critical) {
            contextPressureCap = minOf(contextPressureCap, 1024)
            activeContextSize = 1024
            if (job != null || stopJob != null) {
                stopGeneration()
            } else if (session != null) {
                releaseSession()
            }
            emit(ChatEvent.Status(conversationEpoch, "内存压力过高，已停止并释放会话", StatusTone.WARN))
            return
        }
        val moderate = level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            pressure == MemoryPressureLevel.MODERATE
        if (!moderate) return
        val base = activeContextSize.coerceAtLeast(1024)
        val next = DeviceGovernor.contextAfterPressure(base, MemoryPressureLevel.MODERATE)
            .coerceAtLeast(1024)
        contextPressureCap = minOf(contextPressureCap, next)
        if (activeContextSize == 0 || next < activeContextSize) activeContextSize = next
        if (job == null && stopJob == null && session != null) {
            releaseSession()
            emit(
                ChatEvent.Status(
                    conversationEpoch,
                    "内存压力偏高，已释放会话；后续上下文上限 $contextPressureCap",
                    StatusTone.WARN,
                ),
            )
        }
    }

    private fun recoverContextPressure(profile: DeviceProfile, baseContextSize: Int) {
        val level = DeviceGovernor.classifyPressure(profile)
        contextPressureCap = ChatBudget.restorePressureCap(contextPressureCap, baseContextSize, level)
        if (level == MemoryPressureLevel.MODERATE) {
            val reduced = DeviceGovernor.contextAfterPressure(
                activeContextSize.coerceAtLeast(1024),
                MemoryPressureLevel.MODERATE,
            ).coerceAtLeast(1024)
            contextPressureCap = minOf(contextPressureCap, reduced)
        }
    }

    private fun finalizeTurn(turn: ActiveTurn, outcome: TurnOutcome, announce: Boolean) {
        if (turn.finalized) return
        turn.finalized = true
        if (conversationEpoch != turn.epoch || activeTurn !== turn) return
        activeTurn = null
        turn.outcome = outcome

        val reply = turn.output.toString()
        var restoreInput: String? = null
        if (reply.isNotEmpty()) {
            _messages.value = _messages.value + ChatMessage(
                ChatMessage.ASSISTANT,
                reply,
                citations = turn.citations.toList(),
            )
            persist(turn)
        } else if (outcome == TurnOutcome.FINISHED) {
            persist(turn)
        } else if (turn.previousMessages != null) {
            // Regenerate / edit-resend failed or was cancelled: restore the
            // previous transcript snapshot and hand the draft back to the input.
            _messages.value = turn.previousMessages
            restoreInput = turn.previousInput ?: turn.inputText
            persist(turn)
            emit(ChatEvent.MessagesChanged(turn.epoch, _messages.value.size))
        } else {
            val remaining = _messages.value.toMutableList()
            val userIndex = remaining.indexOfLast { it === turn.userMessage }
            if (userIndex >= 0) remaining.removeAt(userIndex)
            _messages.value = remaining
            restoreInput = turn.inputText
            persist(turn)
        }

        emit(
            ChatEvent.TurnFinalized(
                epoch = turn.epoch,
                reply = reply,
                outcome = outcome,
                statusText = if (announce) statusFor(turn) else null,
                restoreInput = restoreInput,
                citations = turn.citations.toList(),
            ),
        )
    }

    private fun persist(turn: ActiveTurn) {
        persistMessages(_messages.value.toList(), turn.epoch)
    }

    private fun persistMessages(messages: List<ChatMessage>, epoch: Long = conversationEpoch) {
        try {
            val store = app.conversationStore
            var id = currentConversationId
            if (id == null) {
                val created = store.newConversation()
                id = created.id
                currentConversationId = id
                app.conversationScope.launch { store.select(id) }
            }
            val conversationId = id
            val pinned = currentPinned
            val presetId = currentPresetId
            val knowledgeBaseId = currentKnowledgeBaseId
            app.conversationScope.launch {
                try {
                    val existing = store.find(conversationId)
                    store.save(
                        Conversation(
                            id = conversationId,
                            title = existing?.title ?: "",
                            messages = messages,
                            pinned = pinned,
                            presetId = presetId,
                            knowledgeBaseId = knowledgeBaseId,
                        ),
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "保存会话失败", t)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "保存会话失败", t)
            emit(
                ChatEvent.Status(
                    epoch,
                    "会话保存失败：${t.message ?: t.javaClass.simpleName}",
                    StatusTone.ERROR,
                ),
            )
        }
    }

    private fun statusFor(turn: ActiveTurn): String {
        val base = statusForBase(turn)
        val notice = turn.contextNotice
        return if (notice.isNullOrBlank()) base else "$base · $notice"
    }

    private fun statusForBase(turn: ActiveTurn): String {
        val backendSuffix = turn.backendName.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        return when (turn.outcome) {
            TurnOutcome.FINISHED -> {
                val stats = turn.stats
                if (stats == null) {
                    "生成完成$backendSuffix"
                } else {
                    "%.1f tok/s · TTFT %d ms · %d tokens%s".format(
                        Locale.US,
                        stats.tokensPerSecond,
                        stats.ttftMs,
                        stats.generatedTokens,
                        backendSuffix,
                    )
                }
            }
            TurnOutcome.CANCELLED -> stoppedStatus(turn)
            TurnOutcome.ERROR -> "错误：${turn.errorMessage ?: "未知错误"}$backendSuffix"
            null -> "处理中…$backendSuffix"
        }
    }

    private fun stoppedStatus(turn: ActiveTurn?): String =
        if (turn != null && turn.output.isNotEmpty()) "已停止 · 已保留部分回复" else "已停止"

    private fun buildPromptMessages(
        systemPrompt: String,
        imageAttachments: List<ChatAttachment> = emptyList(),
        history: List<ChatMessage> = _messages.value,
        searchContext: String? = null,
        knowledgeContext: String? = null,
        toolContext: String? = null,
    ): List<PromptMessage> = buildList {
        if (systemPrompt.isNotBlank()) add(PromptMessage("system", systemPrompt))
        val lastUserIndex = history.indexOfLast { it.role == ChatMessage.USER }
        history.forEachIndexed { index, message ->
            if (message.role == ChatMessage.TOOL) {
                val content = buildString {
                    append("【工具记录】").append(message.toolName.orEmpty())
                    if (!message.toolArgs.isNullOrBlank()) {
                        append("(").append(message.toolArgs).append(")")
                    }
                    append(" → ")
                    append(message.toolResult.orEmpty().take(400))
                }
                add(PromptMessage("user", content))
                return@forEachIndexed
            }
            val role = if (message.role == ChatMessage.USER) "user" else "assistant"
            var content = message.text
            if (imageAttachments.isNotEmpty() && index == lastUserIndex) {
                imageAttachments.forEach { attachment ->
                    val placeholder = "【图片：${attachment.name}】"
                    if (content.contains(placeholder)) {
                        content = content.replaceFirst(placeholder, MEDIA_MARKER)
                    } else if (!content.contains(MEDIA_MARKER)) {
                        content = "$MEDIA_MARKER\n$content"
                    }
                }
            }
            if (index == lastUserIndex) {
                if (!knowledgeContext.isNullOrBlank()) {
                    content = buildString {
                        append(content)
                        append("\n\n【知识库片段】\n")
                        append(knowledgeContext)
                        append(
                            "\n\n请优先依据以上知识库片段回答，并在相关结论后用 【知识库 N】 标注来源。" +
                                "如果片段与问题无关或不足，请明确说明，再按已有知识回答。",
                        )
                    }
                }
                if (!searchContext.isNullOrBlank()) {
                    content = buildString {
                        append(content)
                        append("\n\n【联网搜索结果】\n")
                        append(searchContext)
                        append(
                            "\n\n请结合以上搜索结果回答，并在相关结论后用 [编号] 标注来源。" +
                                "如果结果与问题无关或不充分，请明确说明，再按已有知识回答。",
                        )
                    }
                }
                if (!toolContext.isNullOrBlank()) {
                    content = buildString {
                        append(content)
                        append("\n\n【工具调用结果】\n")
                        append(toolContext)
                        append("\n\n请依据以上工具结果回答；工具出错时请说明原因，不要编造结果。")
                    }
                }
            }
            add(PromptMessage(role, content))
        }
    }

    private fun formatSearchContext(results: List<SearchResult>, maxChars: Int): String {
        val out = StringBuilder()
        for ((index, result) in results.withIndex()) {
            val detail = (result.content?.takeIf { it.isNotBlank() } ?: result.snippet)
                .replace(Regex("\\s+"), " ")
                .trim()
            val block = buildString {
                append("[${index + 1}] ")
                append(result.title)
                append('\n')
                append(result.url)
                if (detail.isNotEmpty()) {
                    append('\n')
                    append(detail.take(700))
                }
            }
            if (out.length + block.length + 2 > maxChars) break
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(block)
        }
        return out.toString()
    }

    private fun emit(event: ChatEvent) {
        _events.tryEmit(event)
    }

    companion object {
        private const val TAG = "ChatViewModel"
        private const val MEDIA_MARKER = "<__media__>"
        private const val UI_TOKEN_RENDER_INTERVAL_NS = 80_000_000L
        private const val SESSION_KEEP_ALIVE_MS = 20_000L
        private const val MAX_KNOWLEDGE_CHUNKS = 4
        private const val MAX_TOOL_ROUNDS = 3
        private const val MAX_TOOL_RESULT_CHARS = 1600
        private const val TOOL_SEARCH_TIMEOUT_MS = 15_000L
        private const val TOOL_KNOWLEDGE_TIMEOUT_MS = 8_000L
        private const val KNOWLEDGE_AUTO_TIMEOUT_MS = 12_000L
    }
}
