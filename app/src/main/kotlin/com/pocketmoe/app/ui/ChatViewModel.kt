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
import com.pocketmoe.app.core.runtime.BackendPreference
import com.pocketmoe.app.core.runtime.GenerationConfig
import com.pocketmoe.app.core.runtime.GenerationEvent
import com.pocketmoe.app.core.runtime.GenerationStats
import com.pocketmoe.app.core.runtime.LoadConfig
import com.pocketmoe.app.core.runtime.PromptMessage
import com.pocketmoe.app.core.runtime.RuntimeBackend
import com.pocketmoe.app.core.runtime.RuntimeSession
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
import java.io.File
import java.util.Locale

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
        val imageAttachment: ChatAttachment?,
    ) : SendPreparation
}

private class ActiveTurn(
    val epoch: Long,
    val userMessage: ChatMessage,
    val inputText: String,
    var imageFile: File?,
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

    private var session: RuntimeSession? = null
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
                        app.conversationStore.save(created)
                        app.conversationStore.select(created.id)
                    }
                }.isSuccess
                if (epoch != conversationEpoch) return@withLock
                if (saved) {
                    currentConversationId = created.id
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
                        app.conversationStore.save(created)
                        app.conversationStore.select(created.id)
                    }
                }
                if (epoch != conversationEpoch) return@withLock
                if (result.isSuccess) {
                    currentConversationId = created.id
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

    fun prepareSend(rawTextInput: String, attachments: List<ChatAttachment>): SendPreparation {
        if (job != null || stopJob != null) return SendPreparation.Ignored
        if (!_conversationLoaded.value) {
            return SendPreparation.Rejected("正在加载会话…", null)
        }
        prewarmJob?.cancel()
        prewarmJob = null
        val rawText = rawTextInput.trim()
        if (rawText.isEmpty() && attachments.isEmpty()) return SendPreparation.Ignored
        val model = app.modelStore.selectedId()?.let(app.modelStore::find)
            ?: return SendPreparation.Rejected(
                "请先到「模型」页导入并选择一个 GGUF 模型",
                null,
            )
        val directImage = attachments.lastOrNull { it.kind == AttachmentKind.IMAGE }
        if (directImage != null) {
            val mmProj = model.mmProjPath?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (mmProj == null || !mmProj.isFile) {
                return SendPreparation.Rejected(
                    "当前模型缺少视觉投影（mmproj）。请在「模型」页重新下载带视觉投影的模型",
                    StatusTone.WARN,
                )
            }
        }
        val text = rawText.ifEmpty { "请阅读以下附件内容并回答。" }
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
            imageAttachment = directImage,
        )
    }

    fun startTurn(send: SendPreparation.Ready) {
        val userMessage = ChatMessage(ChatMessage.USER, send.messageText)
        _messages.value = _messages.value + userMessage
        val model = send.model
        val turn = ActiveTurn(
            epoch = conversationEpoch,
            userMessage = userMessage,
            inputText = send.text,
            imageFile = send.imageAttachment?.let { File(it.localPath) },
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
                imageAttachment = send.imageAttachment,
            )
        }
        job = launched
        launched.start()
    }

    private suspend fun runTurn(
        turn: ActiveTurn,
        model: ModelDescriptor,
        preset: RuntimePreset,
        contextSize: Int,
        effectiveThreads: Int,
        preference: BackendPreference,
        imageAttachment: ChatAttachment?,
    ) {
        val self = currentCoroutineContext()[Job]
        var cancellation: CancellationException? = null
        val needVision = imageAttachment != null
        var addedAssistant = false
        val failedBackends = mutableSetOf<RuntimeBackend>()
        var attempts = 0
        try {
            currentCoroutineContext().ensureActive()
            val rgb = turn.imageFile?.let { file ->
                withContext(Dispatchers.IO) { ImageRgbLoader.load(file) }
            }
            currentCoroutineContext().ensureActive()
            val genConfig = GenerationConfig.from(app.settings)
            val stopStrings = genConfig.stopStrings
            var searchContext: String? = null
            var searchNotice: String? = null
            val searchQuery = turn.inputText.trim()
                .takeIf { it.isNotEmpty() && it != "请阅读以下附件内容并回答。" }
            if (app.settings.webSearchEnabled && !needVision && searchQuery != null) {
                emit(ChatEvent.Status(turn.epoch, "正在联网搜索…"))
                val searchResult = withContext(Dispatchers.IO) {
                    runCatching {
                        WebSearchClient.search(
                            query = searchQuery,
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
                                promptCachePath = cachePath,
                                excludeBackends = failedBackends.toSet(),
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

                val promptBudget = ChatBudget.promptBudget(
                    contextSize,
                    genConfig.maxTokens,
                    needVision,
                )
                var droppedCount = 0
                val prompt = withContext(Dispatchers.IO) {
                    fun makePrompt(history: List<ChatMessage>): String = active.formatPrompt(
                        buildPromptMessages(
                            genConfig.systemPrompt,
                            imageAttachment,
                            history,
                            searchContext,
                        ),
                    )
                    var history = _messages.value
                    var promptText = makePrompt(history)
                    if (active.countTokens(promptText) > promptBudget) {
                        val trimmed = ChatBudget.trimHistory(history, promptBudget) { candidate ->
                            active.countTokens(makePrompt(candidate))
                        }
                        history = trimmed.history
                        droppedCount = trimmed.dropped
                        promptText = makePrompt(history)
                    }
                    promptText
                }
                turn.contextNotice = buildList {
                    if (droppedCount > 0) add("已折叠 $droppedCount 条较早消息")
                    searchNotice?.let(::add)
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

                if (!addedAssistant) {
                    addedAssistant = true
                    emit(ChatEvent.AssistantStarted(turn.epoch))
                }
                turn.outcome = null
                turn.errorMessage = null
                turn.stats = null
                turn.output.setLength(0)
                active.generate(
                    genConfig.toRequest(
                        prompt = prompt,
                        imageRgb = rgb?.rgb,
                        imageWidth = rgb?.width ?: 0,
                        imageHeight = rgb?.height ?: 0,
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
                turn.imageFile?.delete()
                turn.imageFile = null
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
            _messages.value = _messages.value + ChatMessage(ChatMessage.ASSISTANT, reply)
            persist(turn)
        } else if (outcome == TurnOutcome.FINISHED) {
            persist(turn)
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
            ),
        )
    }

    private fun persist(turn: ActiveTurn) {
        try {
            val store = app.conversationStore
            var id = currentConversationId
            if (id == null) {
                val created = store.newConversation()
                id = created.id
                currentConversationId = id
                app.conversationScope.launch { store.select(id) }
            }
            val conversation = Conversation(id = id, title = "", messages = _messages.value.toList())
            app.conversationScope.launch {
                try {
                    store.save(conversation)
                } catch (t: Throwable) {
                    Log.e(TAG, "保存会话失败", t)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "保存会话失败", t)
            emit(
                ChatEvent.Status(
                    turn.epoch,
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
        imageAttachment: ChatAttachment? = null,
        history: List<ChatMessage> = _messages.value,
        searchContext: String? = null,
    ): List<PromptMessage> = buildList {
        if (systemPrompt.isNotBlank()) add(PromptMessage("system", systemPrompt))
        val lastUserIndex = history.indexOfLast { it.role == ChatMessage.USER }
        history.forEachIndexed { index, message ->
            val role = if (message.role == ChatMessage.USER) "user" else "assistant"
            var content = message.text
            if (imageAttachment != null && index == lastUserIndex) {
                val placeholder = "【图片：${imageAttachment.name}】"
                content = if (content.contains(placeholder)) {
                    content.replaceFirst(placeholder, MEDIA_MARKER)
                } else {
                    "$MEDIA_MARKER\n$content"
                }
            }
            if (searchContext != null && index == lastUserIndex) {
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
    }
}
