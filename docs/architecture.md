# PocketMoE 架构

> 状态：2026-12-22 当前实现说明，保留少量明确标注的 v0.1 目标设计。

本文定义 PocketMoE v0.1 的层间边界、RuntimePort 契约、线程规则与取消语义。本文不给出性能数字；凡未在真机测量过的值一律记「待真机测量」，测量方法见 [benchmark.md](benchmark.md)。

## 1. 当前模块与依赖边界

```text
MainActivity / Fragment / BenchmarkRunner
    ├── AppContainer：SettingsStore、ModelStore、ModelDownloadManager、ConversationStore、NativeLlamaRuntime
    ├── DeviceDetector / DeviceGovernor：设备预设、预算判断与状态建议
    └── RuntimePort / NativeLlamaRuntime
            ├── CPU：llama.cpp
            ├── GPU：Adreno OpenCL（npu flavor，实验性）
            └── NPU：Hexagon HTP0（npu flavor，实验性）
                    ↓
            LlamaJni → native/rust/pocketmoe_llama（Rust cdylib）→ llama.cpp
```

当前实现边界：

- 界面代码位于 `ui/`，聊天页直接持有并关闭 `RuntimeSession`；基准测试入口由
  `BenchmarkRunner` 管理自己的临时 Session。
- 业务代码依赖 `RuntimePort`，不直接持有 llama.cpp/ggml 指针；唯一 JNI 门面是
  `nativebridge/LlamaJni`。
- `core/data/` 负责 SAF 导入、应用内模型下载（`ModelDownloadManager`）、SHA-256、模型登记、会话与设置持久化；不调用推理。下载器只在用户明确点击后通过 HTTPS 访问模型站点，默认按国内偏好尝试 `ModelScope → hf-mirror/gh-proxy → 原站`，支持 HTTP Range 续传、单任务约束、存储预检、主模型 + mmproj 分别校验和 SHA-256 校验；下载完成的文件由 `ModelStore.importDownloadedFile` 登记为普通本地模型并保存 `mmProjPath`。`core/model/RemoteModel` 维护内置目录、视觉投影、无限制（abliterated）变体与镜像排序规则，纯 Kotlin、可单测。
- `core/chat/AttachmentStore` 负责把 SAF 选中的文本/代码/docx 文件复制到应用缓存并提取纯文本；`ChatFragment` 将附件块追加到用户消息后按原文本链路送入本地模型，发送/移除后删除缓存副本。
- 图片直观看图：`ChatFragment` 在添加图片时检查当前模型是否带 `mmProjPath`（下载 Qwen3.5 时随主模型保存）；发送时在 IO 线程用 `ImageRgbLoader` 解码为 RGB，并通过 `RuntimePort.load(mmProjPath=...)` 与 `GenerateRequest(imageRgb=..., imageWidth=..., imageHeight=...)` 调用 libmtmd（Rust JNI `nativeSetMmproj` / `nativeStartPromptWithImage`）。当前用户消息中的图片占位只在本轮提示词中替换为 `<__media__>` 标记，历史与持久化文本保留纯文本占位；若当前会话未挂载视觉投影，会先关闭并按同一模型重新加载。每条消息支持 1 张图片。
- `core/tts/VoiceModelDownloadManager` 负责 ZipVoice 两个固定文件的 HTTPS 下载、Range 续传、SHA-256 校验、`ZipVoiceArchive` 安全解压（Apache Commons Compress）和经 `TtsModelStore.importDirectory` 登记；声音模型卡片显示在模型页在线区域底部。
- `core/device/` 提供设备快照、12GB 预设、预算判断和热/内存建议，但当前没有全局装载
  许可器、自动热控制或跨页面 Session 管理器。
- v0.1 仍是单个 Android `app` 模块。`usecase/`、`session/`、`modelstore/` 等名称只是
  后续可选拆分方向，不是当前包结构。

### 1.1 当前后端选择与回退语义

- 默认设置是“自动：NPU → OpenCL → CPU，加载失败依次回退”。一次 `RuntimePort.load`
  依次检查候选后端；未注册/不可用或 native 模型加载失败时继续下一项，全部失败才返回合并错误。
- 手动选项只有“仅 Hexagon NPU”“仅 Adreno OpenCL”“仅 CPU”。手动模式只尝试所选后端，
  **不静默回退**；失败直接向调用方报告。
- 成功会话记录实际使用的后端并显示在界面中。后端回退只发生在同一次模型加载内部，不等于
  复用或回退到上一个已释放的 `RuntimeSession`。
- `cpu` flavor 通常只有 CPU 后端；NPU 与 OpenCL 由 `npu` flavor 的实验性预编译运行库提供。

## 2. RuntimePort 的接口职责

`RuntimePort` 是业务层与推理后端之间的唯一接缝。当前接口位于
`app/src/main/kotlin/com/pocketmoe/app/core/runtime/RuntimePort.kt`，核心名称如下：

```kotlin
enum class RuntimeBackend(val displayName: String, val nativeId: Int?) {
    CPU("CPU · llama.cpp", 0),
    HEXAGON("Hexagon NPU · HTP0", 1),
    OPENCL("Adreno GPU · OpenCL", 2),
    VULKAN("Vulkan", null),
}

enum class BackendPreference { AUTO, HEXAGON, OPENCL, CPU }

data class LoadConfig(
    val contextSize: Int,
    val threads: Int,
    val batchSize: Int = 512,
    val maxParallel: Int = 1,
    val backendPreference: BackendPreference = BackendPreference.AUTO,
)

interface RuntimePort {
    val id: String
    val displayName: String
    fun capability(): RuntimeCapability
    fun capabilities(): List<RuntimeCapability>
    suspend fun load(model: ModelDescriptor, config: LoadConfig): RuntimeSession
}

interface RuntimeSession : AutoCloseable {
    val info: SessionInfo
    fun formatPrompt(messages: List<PromptMessage>, addAssistant: Boolean = true): String
    fun generate(request: GenerateRequest): Flow<GenerationEvent>
    suspend fun cancel()
    override fun close()
}

sealed interface GenerationEvent {
    data class Token(val text: String) : GenerationEvent
    data class Finished(val stats: GenerationStats) : GenerationEvent
    data class Cancelled(val stats: GenerationStats) : GenerationEvent
    data class Error(val message: String) : GenerationEvent
}
```

当前契约与边界：

- `capabilities()` 返回 `HEXAGON`、`OPENCL`、`CPU` 的可用性；`AUTO` 按
  **`hexagon` → `opencl` → `cpu`** 依次尝试，手动选项只尝试指定项，不回退。
- 基准报告中的规范后端标识是 `hexagon`、`opencl`、`cpu`；`vulkan` 为后续预留值。
  报告记录实际成功加载的后端，而不是用户选择的偏好。
- `load()` 在候选后端不可用或 `llama_model_load_from_file` 失败后继续下一项，全部失败才抛出
  `RuntimeUnavailableException`。
- 当前没有 `requestId`、`CancelReason` 或 `suspend release()`；`cancel()` 作用于当前会话，
  `close()` 是幂等的 `AutoCloseable` 释放入口。
- 接口与数据类型不暴露 `llama_model*`、`ggml_*` 等 native 指针。

## 3. JNI 层：薄且可测试

JNI 适配层是纯 Rust cdylib，位于 `native/rust/pocketmoe_llama`（零第三方 crate，
由 `scripts/build-rust-native.py` 交叉编译，经 `llama.h` C ABI 调用 llama.cpp）；Kotlin
门面是 `com.pocketmoe.app.nativebridge.LlamaJni`。当前导出入口为：

- `nativeVersion()`；
- `nativeLoadModel(path, contextSize, threads, batchSize, backend) -> Long`；
- `nativeIsBackendAvailable(backend) -> Boolean`；
- `nativeApplyChatTemplate(handle, roles, contents, addAssistant)`；
- `nativeStartPrompt(handle, prompt, temperature, topP)`；
- `nativeNextToken(handle, statusOut)` 与 `nativeCancel(handle)`；
- `nativeFree(handle)` 与 `nativeLastError()`。

后端编号为 `0=CPU`、`1=Hexagon HTP0`、`2=Adreno OpenCL`。原生层负责 llama.cpp/ggml
后端选择、聊天模板与 token 生成；Kotlin 层负责候选回退、取消状态、UTF-8 增量解码和
`GenerationEvent` 映射。`load` 取消时若 native 已返回 handle，会立即释放该 handle。

真机测试位于 `app/src/androidTest/kotlin/com/pocketmoe/app/RealDeviceInferenceTest.kt`。
当前覆盖 0.8B 两轮对话、4B 冒烟、长提示词分块、生成取消、生成中关闭会话，以及
`npu` flavor 的 Hexagon 实际后端断言；`cpu` flavor 另做自动回退到 CPU 的冒烟验证。

## 4. 线程模型与线程规则

**当前实现没有每 Session 专用推理线程或线程亲和。** `NativeLlamaRuntime` 在
`Dispatchers.IO` 上执行 native 加载；`NativeLlamaSession.generate()` 使用冷 Flow，并通过
`flowOn(Dispatchers.IO)` 在 IO 调度器执行。具体规则如下：

| 执行环境 | 允许 | 禁止 |
|---|---|---|
| Android 主线程 | 更新 Views、发起协程任务 | 同步模型加载、文件哈希、native 推理 |
| `Dispatchers.IO` | 模型加载、prompt 格式化、native token 循环、文件哈希与元数据 I/O | 直接更新 Views |
| `ChatFragment` 生命周期协程 | 串行化 Session 关闭与下一次加载、更新界面状态 | 绕过关闭队列并发释放同一 handle |
| `ZipVoiceTtsRuntime` | `OfflineTts` 加载、合成、停止与释放全部经同一把锁串行化 | 并发调用 `OfflineTts` 或在合成线程直接改 View |
| 取消调用方 | 调用线程安全的 `session.cancel()` 或取消收集协程 | 假设取消会立即返回或强杀 native 线程 |

- `NativeLlamaSession` 用 `ReentrantLock` 串行化 `nativeApplyChatTemplate`、
  `nativeStartPrompt`、`nativeNextToken` 与 `nativeFree`。
- `nativeCancel()` 可在锁外调用，由 native 取消状态机与下一次 token 边界协作退出；因此当前
  保证是“native 调用被串行化”，不是“所有调用必须来自同一线程”。
- `close()` 用 `AtomicBoolean` 保证幂等：先请求取消，再取得锁并释放 handle。若 native token
  调用正在执行，`close()` 会等待该调用退出锁。
- `load()` 的 native 调用使用 `NonCancellable` 完成所有权交接；调用方已取消时，返回的
  handle 会立即释放，不会泄漏半成品 Session。
- `ChatFragment.onStop()` 与 `onDestroyView()` 调用 `releaseSession()`；取消当前生成、
  保留已产生文本，并把 Session 关闭排入 `AppContainer.ioScope`。
- ZipVoice 的停止标志由原子布尔值传递；合成回调返回 `0` 后，等待当前 native 调用退出，
  再由同一把锁释放 `OfflineTts`。播放由 `AudioTrack` 的静态 PCM 模式完成，使用合成结果
  返回的采样率而不是硬编码 24 kHz。

## 5. 每次只激活一个主模型

- 当前没有全局 `ModelSessionManager`。聊天页由 `ChatFragment` 持有至多一个活动
  `RuntimeSession`；基准测试由 `BenchmarkRunner` 在单次 run 内加载并在 `finally` 关闭。
- 对话语音回复采用显式串行切换：文字回复完成后先关闭并等待 llama session 释放，再加载
  `ZipVoiceTtsRuntime`；播报期间发送新消息会取消语音任务、等待 ZipVoice 释放，再加载 Qwen。
  因此 `ChatFragment` 内最多同时激活一个大型 native 模型，代价是自动语音后下一轮文字需重载
  Qwen。
- 聊天页用 companion 级 `sessionLifecycleMutex` 串行化“等待旧会话关闭 → 加载新会话”，
  `lastCloseJob` 保证旧 Session 的 `close()` 先于下一次 `load()`。
- 切换/清空会话时先取消当前任务并把旧 Session 排入关闭队列；加载完成后若任务已取消或
  会话代次已变化，则关闭刚加载的 Session，不把它挂到界面状态。
- `onStop()` 或 `onDestroyView()` 会释放聊天 Session，因此回到前台后需要用户再次发送，
  当前不会自动续跑或自动重载。
- `DeviceGovernor` 当前提供设备预设、预算判断和热/内存建议；它尚未作为全局装载许可器
  或自动压力控制器接入所有入口。

## 6. 取消语义

- `RuntimeSession.cancel()` 调用 `nativeCancel(handle)`，不携带请求编号或原因；当前会话同一时刻
  只应有一个活动生成收集者。
- native 在 token 边界检查取消状态。生成流在正常取消路径发出
  `GenerationEvent.Cancelled(stats)`；关闭会话期间可能直接结束而不发终止事件，之后再次
  `generate()` 会返回 `GenerationEvent.Error("会话已关闭")`。
- `close()` 是幂等释放路径；即使取消调用重复或与 `onStop()` 并发，也只会释放一次 native
  handle。取消延迟以当前 native 调用/单个 token 步长为边界，不是毫秒级强杀承诺。
- 聊天页取消或离开页面时保留已生成的部分文本；`GenerationStats` 记录已产生的 token。
- 装载取消通过协程取消 + native handle 所有权交接处理；不会返回半成品 Session。

## 7. 协议生成与界面渲染解耦

当前数据路径如下：

```text
List<ChatMessage>
  → ChatFragment 构造 List<PromptMessage>
  → RuntimeSession.formatPrompt() / nativeApplyChatTemplate()
  → nativeStartPrompt() / nativeNextToken()
  → IncrementalUtf8Decoder 输出 GenerationEvent.Token
  → ChatFragment / BenchmarkRunner 消费
  → Android View 或 JSON 报告
```

- `NativeLlamaSession` 通过 JNI 调用模型聊天模板；Rust 桥接对 Qwen3.5 模板做兼容处理，
  并在模板不可用时提供回退拼接。
- `IncrementalUtf8Decoder` 在 Kotlin 侧跨 token 处理 UTF-8 边界，避免汉字被切成无效字符。
- 聊天界面使用 Android Views，而不是 Compose；`ChatFragment` 直接消费流式事件并更新文本，
  同时保存部分回复和统计信息。
- 自动语音回复把最终文字交给 `SpeechText` 清理 Markdown 与代码块，再由
  `ZipVoiceTtsRuntime` 合成、`TtsAudioPlayer` 播放；原回复文本不会被改写。
- 基准测试复用同一 `RuntimeSession.generate()` 流，并校验 `Finished` 后不得再出现 token、
  不得出现多个终止事件。

## 8. 当前包结构与目标设计

```text
app/src/main/kotlin/com/pocketmoe/app/
├── ui/                  Activity/Fragment、聊天、模型、设备、设置与基准页面
├── nativebridge/        LlamaJni 薄门面
├── core/runtime/        RuntimePort、NativeLlamaRuntime、Session 与事件类型
├── core/device/         DeviceDetector、DeviceGovernor
├── core/data/           ModelStore、ConversationStore、SettingsStore、GGUF 解析
├── core/tts/            ZipVoice 文件校验、模型注册表、sherpa-onnx 封装、WAV 与播放器
├── core/benchmark/      基准采样、报告与 JSON 导出
├── core/model/          模型与设备数据类
└── core/text/           MarkdownLite
native/llama/            llama.cpp 子模块与仅构建 llama.cpp 的 CMake
native/rust/             Rust JNI 桥（pocketmoe_llama）与后续 MoE 原生组件
```

以下是**尚未全部实现的目标设计**，不得当作当前接口或保证：

- 用例层/`usecase/` 与统一 `ModelSessionManager` 的全局单 Session 准入控制；
- 每请求 `requestId`、`CancelReason` 枚举与带原因的结构化取消事件；
- 每 Session 独立命名推理线程及严格线程亲和；
- `DeviceGovernor` 自动接入内存压力/热状态回调并强制取消或卸载；
- Compose、`StateFlow`、`TranscriptReducer` 与约 33 ms 的采样渲染管线；
- 所有入口统一经过同一预算许可器，以及跨 Activity 重建自动续跑。

对应验收见 [testing.md](testing.md)；资源数字见 [device-compat.md](device-compat.md)；基准字段见 [benchmark.md](benchmark.md)。
