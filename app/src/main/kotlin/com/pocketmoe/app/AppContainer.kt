package com.pocketmoe.app

import android.content.Context
import com.pocketmoe.app.core.chat.AttachmentStore
import com.pocketmoe.app.core.backup.BackupManager
import com.pocketmoe.app.core.data.ConversationStore
import com.pocketmoe.app.core.data.PresetStore
import com.pocketmoe.app.core.data.ModelDownloadManager
import com.pocketmoe.app.core.data.ModelStore
import com.pocketmoe.app.core.data.CacheFileMeta
import com.pocketmoe.app.core.data.PromptCachePolicy
import com.pocketmoe.app.core.data.SettingsStore
import com.pocketmoe.app.core.device.DeviceDetector
import com.pocketmoe.app.core.device.DeviceGovernor
import com.pocketmoe.app.core.device.RuntimePreset
import com.pocketmoe.app.core.runtime.NativeLlamaRuntime
import com.pocketmoe.app.core.runtime.InferenceSessionManager
import com.pocketmoe.app.core.runtime.RuntimePort
import com.pocketmoe.app.core.model.DeviceProfile
import com.pocketmoe.app.core.rag.KnowledgeStore
import com.pocketmoe.app.core.rag.RemoteKnowledgeClient
import com.pocketmoe.app.core.rag.RemoteKnowledgeStore
import com.pocketmoe.app.core.rag.RetrievalTuningStore
import com.pocketmoe.app.core.rag.UnifiedKnowledgeRetriever
import com.pocketmoe.app.core.tts.TtsModelStore
import com.pocketmoe.app.core.tts.VoiceModelDownloadManager
import com.pocketmoe.app.core.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors

/** Manual dependency container; small enough that no DI framework is justified for v0.1. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settings: SettingsStore = SettingsStore(appContext)
    val modelStore: ModelStore = ModelStore(appContext)
    val ttsModelStore: TtsModelStore = TtsModelStore(appContext)
    val conversationStore: ConversationStore = ConversationStore(appContext)
    val presetStore: PresetStore = PresetStore(appContext)
    val knowledgeStore: KnowledgeStore = KnowledgeStore(appContext)
    /** 远程知识库连接与本地库绑定关系（API Key 单独加密存放，不进备份）。 */
    val remoteKnowledgeStore: RemoteKnowledgeStore = RemoteKnowledgeStore(appContext)
    /** 检索调优参数（覆盖率/短语/标题权重、RRF、缓存 TTL 等）。 */
    val retrievalTuningStore: RetrievalTuningStore = RetrievalTuningStore(appContext)
    val remoteKnowledgeClient: RemoteKnowledgeClient = RemoteKnowledgeClient()
    /** 统一检索：本地库 + 绑定的远程库并行召回、融合、多样性重排与缓存。 */
    val knowledgeRetriever: UnifiedKnowledgeRetriever = UnifiedKnowledgeRetriever(
        localStore = knowledgeStore,
        remoteStore = remoteKnowledgeStore,
        remoteClient = remoteKnowledgeClient,
        tuningStore = retrievalTuningStore,
    )
    /** 应用自更新：检查 GitHub Releases、下载并校验新版 APK。 */
    val updateManager: UpdateManager = UpdateManager(appContext)
    val attachmentStore: AttachmentStore = AttachmentStore(appContext)
    val backupManager: BackupManager = BackupManager(
        context = appContext,
        appVersion = BuildConfig.VERSION_NAME,
        settings = settings,
        conversationStore = conversationStore,
        presetStore = presetStore,
        knowledgeStore = knowledgeStore,
        remoteKnowledgeStore = remoteKnowledgeStore,
        retrievalTuningStore = retrievalTuningStore,
    )
    val runtime: RuntimePort = NativeLlamaRuntime()
    val sessionManager: InferenceSessionManager = InferenceSessionManager()

    /** Session the chat screen currently holds; null while no model is loaded. Read by the settings screen. */
    @Volatile
    var activeSession: com.pocketmoe.app.core.runtime.RuntimeSession? = null
    internal val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init {
        // Seed presets.json off the main thread so the first chat render only reads.
        ioScope.launch { runCatching { presetStore.list() } }
    }
    internal val conversationDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    internal val conversationScope = CoroutineScope(SupervisorJob() + conversationDispatcher)
    val modelDownloadManager: ModelDownloadManager =
        ModelDownloadManager(appContext, modelStore, settings, ioScope)
    val voiceModelDownloadManager: VoiceModelDownloadManager =
        VoiceModelDownloadManager(appContext, ttsModelStore, settings, ioScope)

    fun deviceProfile(): DeviceProfile = DeviceDetector.snapshot(appContext)
    fun promptCachePath(
        model: com.pocketmoe.app.core.model.ModelDescriptor,
        conversationId: String? = null,
    ): String {
        val dir = File(appContext.cacheDir, "runtime-cache").also { it.mkdirs() }
        val base = "prompt-${model.id}-${conversationId ?: "default"}.bin"
        prunePromptCaches(dir, base)
        return File(dir, base).absolutePath
    }

    /** Removes all KV cache variants (any backend/context) for one conversation. */
    fun deletePromptCachesForConversation(conversationId: String) {
        val dir = File(appContext.cacheDir, "runtime-cache")
        if (!dir.isDirectory) return
        dir.listFiles { file ->
            file.isFile && file.name.startsWith("prompt-") && file.name.contains("-$conversationId.bin")
        }?.forEach { it.delete() }
    }

    private fun prunePromptCaches(dir: File, keepBase: String) {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("prompt-")
        }?.map { CacheFileMeta(it.name, it.length(), it.lastModified()) } ?: return
        val toDelete = PromptCachePolicy.filesToDelete(
            files,
            keepBase,
            MAX_PROMPT_CACHE_FILES,
            MAX_PROMPT_CACHE_BYTES,
        )
        toDelete.forEach { File(dir, it).delete() }
    }

    private companion object {
        const val MAX_PROMPT_CACHE_FILES = 3
        const val MAX_PROMPT_CACHE_BYTES = 96L * 1024 * 1024
    }
    fun preset(profile: DeviceProfile = deviceProfile()): RuntimePreset {
        val tier = settings.presetTier
        return if (tier.isBlank() || tier == "auto") {
            DeviceGovernor.presetFor(profile)
        } else {
            DeviceGovernor.presetForTier(profile, tier)
        }
    }
}

class PocketMoeApplication : android.app.Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

val Context.appContainer: AppContainer
    get() = (applicationContext as PocketMoeApplication).container
