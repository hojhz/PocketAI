# PocketMoE v0.1 实现状态

状态日期：2026-12-23。对应蓝图《PocketMoE 12G：开源端侧 AI 应用蓝图》的 v0.1 范围。
2026-12-23 新增应用内在线模型下载、ZipVoice 声音模型在线下载、对话文本/docx 附件和 Qwen3.5 视觉看图；
该轮两个 flavor 单测各 71 项通过、Lint 各 0 error / 3 warning（剩余 ExifInterface ×1、UsableSpace ×2），未重新打包 APK。

## 已落地的代码

| 蓝图要求 | 实现位置 |
|---|---|
| 设备检测（内存、存储、CPU/ABI、GPU、Android 版本） | `app/src/main/kotlin/com/pocketmoe/app/core/device/DeviceDetector.kt` |
| 12GB 安全预设 / 内存预算 / 压力与热策略 | `.../core/device/DeviceGovernor.kt` |
| RuntimePort 抽象 | `.../core/runtime/RuntimePort.kt` |
| llama.cpp JNI 适配层（Rust cdylib） | `native/rust/pocketmoe_llama`、`scripts/build-rust-native.py`、`.../core/runtime/NativeLlamaRuntime.kt` |
| 后端自动选择与手动选择 | `.../core/runtime/RuntimePort.kt`、`NativeLlamaRuntime.kt`、`.../ui/SettingsFragment.kt` |
| CPU / Snapdragon NPU flavor 与预编译库校验 | `app/build.gradle`、`scripts/fetch-llama-snapdragon.ps1`、`docs/npu-snapdragon.md` |
| SAF 导入、SHA-256、GGUF 头解析、模型登记 | `.../core/data/ModelStore.kt`、`.../core/data/GgufReader.kt` |
| 应用内在线下载（HTTPS 目录/自定义链接、镜像、续传、SHA-256） | `.../core/data/ModelDownloadManager.kt`、`.../core/model/RemoteModel.kt`、`.../ui/ModelsFragment.kt` |
| 声音模型在线下载、安全解压与自动导入 | `.../core/tts/VoiceModelDownloadManager.kt`、`.../core/tts/ZipVoiceArchive.kt`、`.../core/tts/RemoteVoiceModel.kt` |
| 对话附件（文本/代码/docx 提取为上下文） | `.../core/chat/AttachmentStore.kt`、`.../ui/ChatFragment.kt` |
| 图片直接交 Qwen3.5 视觉模型（mmproj + libmtmd） | `.../core/chat/ImageRgbLoader.kt`、`.../ui/ChatFragment.kt`、`native/rust/pocketmoe_llama/...`、`native/llama/CMakeLists.txt` |
| 模型下载镜像（ModelScope 优先 / hf-mirror / gh-proxy）、视觉投影与无限制开关 | `.../core/model/RemoteModel.kt`、`.../core/data/ModelDownloadManager.kt`、`.../ui/ModelsFragment.kt` |
| 会话保存与清空 | `.../core/data/ConversationStore.kt` |
| 流式输出、停止生成、Markdown | `.../ui/ChatFragment.kt`、`.../core/text/MarkdownLite.kt` |
| 基准测试与 JSON 导出 | `.../core/benchmark/`、`.../ui/BenchmarkFragment.kt` |
| 仅 `INTERNET` 权限（仅用户主动模型下载使用） | `app/src/main/AndroidManifest.xml` |
| 0.1.1 本地知识库 / RAG（TXT/MD/DOCX/HTML、粘贴文本、切块、SQLite+FTS4 bigram、Top-K 引用） | `.../core/rag/`、`.../ui/KnowledgeFragment.kt`、`.../ui/ChatViewModel.kt` |
| 0.1.1 工具调用 / 快捷技能（计算器/日期时间/联网搜索/知识库检索） | `.../core/tools/`、`.../ui/ChatViewModel.kt`、`.../ui/ChatFragment.kt`、`SettingsFragment.kt` |
| 0.1.1 预设助手 / 提示词模板 | `.../core/presets/AssistantPreset.kt`、`.../core/data/PresetStore.kt`、`.../ui/PresetFragment.kt` |
| 0.1.1 对话体验（重生成/编辑重发/复制/代码块复制/折叠/多图+拍照/会话重命名置顶导出） | `.../ui/ChatViewModel.kt`、`.../ui/ChatFragment.kt`、`.../core/text/CodeFences.kt`、`.../core/runtime/RuntimePort.kt`、`native/rust/pocketmoe_llama/src/lib.rs` |
| 0.1.1 备份与恢复（ZIP + manifest、校验、合并/替换、回滚） | `.../core/backup/`、`.../ui/BackupFragment.kt`、`.../core/data/SettingsStore.kt` |
| 相机拍照 FileProvider（无新增权限） | `app/src/main/AndroidManifest.xml`、`app/src/main/res/xml/file_paths.xml` |

## 0.1.1 本地验证状态（2026-12-24）

- 版本：`versionName 0.1.1`、`versionCode 2`；`CHANGELOG.md`、`README.md`、`HANDOFF.md` §13 已同步。
- JVM 单测：`testCpuDebugUnitTest` 与 `testNpuDebugUnitTest` 各 206 项全部通过
  （覆盖新增的预设校验/提示词合并、计算器/工具协议/时间、RAG 切块/文本提取/分词打分、
  备份 ZIP 安全校验/清单校验/往返、多图请求数据类、代码围栏拆分、多图预算与内存档位）。
- Lint：`lintCpuDebug` / `lintNpuDebug` 各 0 error / 3 warning（与 0.1.0 基线一致：
  ExifInterface ×1、UsableSpace ×2）。
- Rust 多图 JNI 桥：`buildRustNativeCpuDebug` / `buildRustNativeNpuDebug` 均成功链接
  `libpocketmoe_llama.so`（587,360 字节，aarch64，依赖 libllama/libmtmd）；`cargo check` 通过。
- 仓库检查：`scripts/check-repo.ps1` 输出 `ALL CHECKS PASSED`（同步移除了脚本中对已删除的
  `docs/benchmark.md`、`docs/testing.md` 的必需项要求，与 `docs/release-process.md` 的既有修改一致）。
- 未执行：真机安装与回归（`adb devices` 无设备）；
  多图/拍照、知识库导入与 SQLite FTS 检索/删除、工具卡片与工具循环、预设切换、
  备份导出/导入/回滚均标为**待真机验证**，不能视为已在设备上通过。
- 2026-12-24 用户确认后已打包：`assembleUnifiedRelease` 成功；`zipalign -P 16` 对齐与
  `apksigner` v3 签名通过；产物 `app/build/outputs/apk/unified/release/PocketAI.apk`
  （35,789,972 字节，SHA-256
  `9c4e9b7833fef7bc092cd71c7f8be652f50cf4776cf4835954a20209b200e5be`，versionName 0.1.1 / versionCode 2）。
- 已知限制：PDF 文本提取与本地 embedding 模型未实现；知识库检索首版为 FTS4 + 中文 bigram；
  相机照片为 FileProvider 原图（>16MB 拒绝）；重生成/编辑重发不恢复已发送的历史图片附件。

## 本地构建与验证状态（2026-12-22）

- `:app:tasks --all` — 通过；当前 flavor 的 `assembleCpuDebug` / `assembleNpuDebug`、
  `testCpuDebugUnitTest` / `testNpuDebugUnitTest`、`lintCpuDebug` / `lintNpuDebug`、
  `externalNativeBuildCpuDebug` / `externalNativeBuildNpuDebug` 与对应安装任务均已注册。
- 两个 flavor 的 JVM 单元测试均通过，各 25 项。
- `lintCpuDebug` 与 `lintNpuDebug` 均通过：各 0 error / 35 warning；详细报告路径见
  [build.md](build.md) §5。
- `assembleCpuDebug`、`assembleNpuDebug`、`assembleCpuDebugAndroidTest` 与
  `assembleNpuDebugAndroidTest` 均通过。
- Redmi K100 Pro Max 真机上，`npu` flavor 的 `RealDeviceInferenceTest` 通过 5/5，实际后端为
  `hexagon`（Hexagon NPU · HTP0）；`cpu` flavor 的自动回退冒烟实际落到 `CPU · llama.cpp`。
- 2026-12-22 晚：JNI 桥已迁移为纯 Rust cdylib（`native/rust/pocketmoe_llama`）；`cargo check`
  0 error / 0 warning；`:app:buildRustNativeCpuDebug`、`:app:buildRustNativeNpuDebug`、
  `:app:mergeCpuDebugJniLibFolders` 与 `:app:mergeCpuDebugNativeLibs` 通过，合并后的
  `libpocketmoe_llama.so`（548,560 bytes）为 Rust 产物；prebuilt `b13604` 与 pinned 子模块的
  `llama.h` SHA-256 一致。迁移后的真机回归尚未执行。
- 以上是构建与冒烟验证；10 轮稳定性、完整 PSS/温度/降频基准与正式 Release 门禁尚未因此
  自动通过，仍按 [testing.md](testing.md)、[benchmark.md](benchmark.md) 与
  [release-process.md](release-process.md) 单独验收。
- 旧单 flavor 的 APK 路径和构建产物不再作为当前产物使用。

## 当前后端语义

- 默认“自动”按 **NPU → OpenCL → CPU** 顺序加载；后端不可用或模型加载失败时继续下一项。
- 手动“仅 Hexagon NPU”“仅 Adreno OpenCL”“仅 CPU”只尝试指定后端，不静默回退。
- 报告使用规范标识 `hexagon` / `opencl` / `cpu`，记录实际加载成功的后端；自动回退不写成
  原偏好。
- `cpu` flavor 使用固定的 llama.cpp 源码子模块，通常只提供 CPU；`npu` flavor 需要按
  `docs/npu-snapdragon.md` 准备并校验官方 `b13604` 预编译包，提供实验性 NPU/OpenCL 与 CPU。

## 尚未完成

- Vulkan GPU、9B 实验档、本地 API 与 Qwen4-35B-A3B MoE 流式加载尚未实现。
- 完整稳定性验收与公开发布证据按 [testing.md](testing.md) 和实际真机报告记录。
