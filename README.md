# PocketAI

PocketAI是一个面向小内存 Android 旗舰手机的本地大模型运行时：推理完全在设备本地运行，模型既可离线导入，也可由用户在应用内手动在线下载；联网用于启动时检查 GitHub 更新，以及你主动操作时的模型下载、联网搜索、远程知识库绑定，无账号、无遥测、无模型捆绑，并为 8GB–16GB 内存设备提供可复现的稳定推理体验。主要验证设备是 Redmi K100 Pro Max（12GB）。

**English abstract.** PocketAI (formerly PocketMoE) is an open-source, on-device LLM and speech runtime for Android phones with 8–16 GB of RAM. v0.1 targets Android 12+ arm64 devices, runs GGUF models through llama.cpp with a CPU build and an experimental Snapdragon NPU/OpenCL build, and adds experimental ZipVoice synthesis through sherpa-onnx on the CPU/ONNX Runtime path. Models can be imported through the Storage Access Framework or downloaded on explicit user action from a curated HTTPS catalog or custom HTTPS link; the only network permission is INTERNET, with no accounts, no telemetry, and no bundled model weights.

## 当前状态

`v0.1.9` 开发预览（`versionCode 10`）。在 v0.1.8（**KV Cache 量化 / 前缀缓存 / 上下文压缩**、应用内在线更新、远程知识库、Skill 导入）基础上，新增
**「知渊 ZHIYUAN」远程知识库原生适配**：地址填服务根地址，自动通过 `GET /api/kbs` 把知识库名称解析为 `kb_id`，检索走 `POST /api/search`；修复使用通用 HTTP JSON 绑定知渊时出现的 `HTTP 405 该接口不支持 POST 方法`。
详细说明见 [docs/remote-knowledge.md](docs/remote-knowledge.md)、[docs/cache-and-context.md](docs/cache-and-context.md)、[docs/online-update.md](docs/online-update.md) 与 [docs/skill-import.md](docs/skill-import.md)；
JVM 单测与构建结果见 [docs/implementation-status.md](docs/implementation-status.md)，真机验证尚未执行。

| 能力 | 状态 |
|---|---|
| 设备检测：内存 / 存储 / CPU / ABI / GPU / Android 版本 | 已实现 |
| Java 层设备预算与 12GB 安全预设（4096 上下文、单并发） | 已实现 |
| SAF 导入 GGUF、应用内在线下载（ModelScope 优先 / 镜像回退 / 断点续传）、主模型 + 视觉投影（mmproj）、SHA-256、GGUF 头解析 | 已实现 |
| 模型卡片「无限制（Abliterated）」开关：切换 Huihui-Qwen3.5 无限制 GGUF 变体（含 mmproj） | 已实现 |
| 对话页附件：文本/代码/JSON/CSV、`.docx` 与图片（Qwen3.5 + mmproj 直接看图，mtmd） | 已实现 |
| ZipVoice 声音模型在线下载、校验、安全解压与自动导入 | 已实现|
| `RuntimePort` 抽象与 llama.cpp JNI 适配层（Rust cdylib） | 已实现；桥接源码在 `native/rust/pocketmoe_llama`，CPU flavor 需 `git submodule update --init` 后构建 |
| 自动后端选择（NPU → OpenCL → CPU，加载失败依次回退） | 已实现；手动后端只尝试指定项，不回退到其他后端 |
| 实验性 Hexagon NPU / Adreno OpenCL flavor | 已实现，需先下载固定版本预编译库 |
| 流式输出、停止生成、轻量 Markdown、会话保存与清空 | 已实现 |
| ZipVoice-Distill FP32 本地语音与对话语音回复（实验性） | 对话页声音设置及自动播报/逐条重播已接入；CPU/ONNX Runtime，尚未使用 Hexagon NPU |
| 实时解码速度、内存压力、电量、温度状态 | 已实现 |
| 内置基准测试与 JSON 报告导出 | 已实现 |
| 推理本地运行、无账号、无遥测、无模型捆绑 | 推理不联网；仅启动时检查 GitHub 更新、用户主动下载模型/联网搜索/绑定并调用远程知识库时使用 INTERNET |
| 预设助手 / 提示词模板（内置 7 个 + 自定义增删改、按会话应用；支持「导入预设」导入提示词型 Skill：SKILL.md / ZIP） | v0.1.6 已实现，待真机验证；仅提示词型，不执行脚本 |
| 知识库 / RAG（TXT/MD/DOCX/HTML、粘贴文本、SQLite + FTS4 bigram、Top-K 引用；可绑定 Dify / FastGPT / RAGFlow / 知渊 ZHIYUAN / 通用 HTTP JSON 远程知识库，统一检索+加权 RRF 融合+调优面板） | 本地部分 v0.1.1 已实现；远程绑定与检索调优 v0.1.6 已实现；知渊原生适配 v0.1.9 已实现，见 [docs/remote-knowledge.md](docs/remote-knowledge.md)，均待真机验证；PDF 与 embedding 模型未实现 |
| 工具调用 / 快捷技能（计算器、日期时间、联网搜索、知识库检索，每轮最多 3 次） | v0.1.1 已实现，待真机验证；联网搜索保持默认关闭 |
| 对话体验：重生成/编辑重发、复制、代码块复制、长消息折叠、多图与拍照、会话重命名/置顶/导出 | v0.1.1 已实现，待真机验证 |
| 备份与恢复（ZIP + manifest 校验、合并/替换、自动回滚，不含模型权重） | v0.1.1 已实现，待真机验证 |
| 应用内在线更新（启动检查 GitHub Release、发现新版本弹窗、显示进度下载、SHA-256 校验、系统安装器） | v0.1.7 已实现，待真机验证；见 [docs/online-update.md](docs/online-update.md) |
| MTP 投机解码（设置开关、Qwen3.5-4B MTP 目录、Rust MTP 草稿/验证循环） | v0.1.4 已实现，待真机验证 |
| KV Cache 量化 / 前缀缓存 / 上下文压缩（设置 → 缓存与上下文：自动/F16/Q8_0/Q4_0、前缀缓存开关与缓存键隔离、超预算提取式摘要压缩） | v0.1.8 已实现，待真机验证；见 [docs/cache-and-context.md](docs/cache-and-context.md) |
| Vulkan GPU、9B 实验档 | v0.2 计划，未实现 |
| Qwen4-35B-A3B MoE 流式加载 | 研究轨道，未实现 |

底层仍保留 `cpu` 与 `npu` 两个 runtime flavor，用于隔离原生库并在许可受限时提供纯 CPU
构建；面向用户的单文件统一包由 `assembleUnifiedDebug` / `assembleUnifiedRelease` 生成。
2026-12-22 的单 flavor 历史构建数字和 APK 不再对应当前构建任务或输出路径；当前验证命令与
记录见 [docs/build.md](docs/build.md)。

## 快速开始

1. 从 Releases 页面按需下载并核对 SHA-256：
- 统一包：`PocketAI-<version>-arm64-unified.apk`，包含 Hexagon NPU、Adreno OpenCL 与 CPU
     回退（仅在该 Release 明确提供且已完成 Qualcomm 组件再分发核查时下载）；
- 纯 CPU 包：`PocketAI-<version>-arm64-cpu.apk`，仅在无法再分发 Qualcomm 组件的发布中提供。
2. 准备 GGUF 模型（首推 `Qwen3.5-4B Q4_K_M`，文本对话），二选一：
- 在线下载：应用内「模型」→「在线模型」→ 点击「下载」。默认优先使用国内镜像
  `ModelScope → hf-mirror.com → huggingface.co`（GitHub 文件为 `gh-proxy.com → github.com`），
  可在「模型」页关闭「优先使用国内镜像」改用原站；Qwen3.5 会连同 `mmproj-F16` 视觉投影一起下载并校验。
  每张卡片带「无限制（Abliterated）」开关，开启后下载对应的 Huihui-Qwen3.5-abliterated 变体
  （主模型 + 其 mmproj）；也可粘贴自定义 HTTPS 直链并可选填写官方 SHA-256；
   - 离线导入：把模型复制到手机后，应用内「模型」→「导入 GGUF」→ 用系统文件选择器选中文件；
3. 下载或导入完成后应用会解析 GGUF 头、计算 SHA-256，并自动登记为当前模型；
4. 底部导航为「对话 / 模型 / 设备 / 基准 / 设置」五页；回到「对话」发送消息。默认 4096 上下文，可随时停止生成。
5. 如需本地语音合成，可在「模型 → 在线模型」底部直接下载 ZipVoice 声音模型（约 507 MB），
   也可按 [docs/zipvoice-tts.md](docs/zipvoice-tts.md) 准备模型目录后在「声音设置」中手动导入。
   配置完成后回到「对话」，AI 文字回复会自动播放为语音，也可点每条回复下的「朗读」重播；
   该链路当前使用 CPU/ONNX Runtime。
6. 对话输入框左侧的「＋」可添加附件：文本/代码/Markdown/JSON/CSV 等文件和 `.docx` 会提取为
   纯文本并随用户消息一并送入本地模型；图片会直接交给当前带视觉投影（mmproj）的 Qwen3.5
   模型识别与回答。请先在「模型 → 在线模型」下载含视觉投影的 Qwen3.5 模型（模型卡片显示
   “含视觉投影”），每条消息目前支持 1 张图片；图片只在本机解码并通过 `mtmd` 送入模型。

模型权重的许可由原发布方规定，请自行核对；仓库不包含任何模型文件。

## 构建

 环境要求：JDK 17+、Android SDK Platform 35、build-tools 35.0.0、NDK 27.2.12479018、CMake 3.22.1、Rust 工具链（构建 JNI 桥，通过 `CARGO_HOME` / `RUSTUP_HOME` 或 `POCKETMOE_RUST_HOME` 指定工具链位置）。

```powershell
git submodule update --init --recursive
./scripts/fetch-sherpa-onnx.ps1
./scripts/fetch-llama-snapdragon.ps1
./gradlew :app:assembleUnifiedDebug
./gradlew :app:testNpuDebugUnitTest :app:lintNpuDebug

# 可选：不含 Qualcomm 预编译库的纯 CPU 构建
./gradlew :app:assembleCpuDebug
./gradlew :app:testCpuDebugUnitTest :app:lintCpuDebug
```

`assembleUnifiedDebug` 是单包交付入口：它把 `npu` flavor 的 Hexagon、OpenCL 和 CPU 原生库
打进 `app-unified-debug.apk`，默认自动选择 NPU → GPU → CPU。构建“仅 CPU”的 `cpu` flavor
不需要 Qualcomm 预编译包，适合无可再分发组件的源码构建。两种构建都需要先运行
`fetch-sherpa-onnx.ps1` 准备固定版本的 ZipVoice 运行库，该 AAR 由 `preBuild` 校验且不提交
进仓库。语音模型本身不参与 APK 构建。

### 推理后端与回退

“设置 → 推理后端”默认是 **自动（NPU → OpenCL → CPU）**：加载时依次尝试 Hexagon NPU、
Adreno OpenCL 和 CPU；某一后端不可用或模型加载失败时，继续尝试下一项。界面状态会显示实际
使用的后端。手动选择“仅 Hexagon NPU”“仅 Adreno GPU”或“仅 CPU”时，只尝试指定后端；不可用
或加载失败就直接报错，不会静默切到其他后端。`cpu` flavor 通常只提供 CPU，因此自动模式会
跳过不可用的 NPU/OpenCL 并落到 CPU。

基准报告中的规范后端标识为 `hexagon`、`opencl`、`cpu`，记录的是实际成功加载的后端，不是
“自动”偏好。`unified`/`npu` 构建包含 Hexagon、OpenCL 与 CPU 运行库；`cpu` flavor 仅含 CPU。
公开上传统一包前必须通过 [docs/npu-snapdragon.md](docs/npu-snapdragon.md) 的 Qualcomm
组件再分发门禁；无法满足时只发布 CPU APK，不把 NPU 二进制直接附到 Release。

详细步骤、输出路径与环境变量见 [docs/build.md](docs/build.md)；NPU 预编译库与许可证说明见
[docs/npu-snapdragon.md](docs/npu-snapdragon.md)。

## 仓库结构

```text
PocketMoE/
├── app/                         Android 应用与界面
├── native/llama/                llama.cpp 子模块与仅构建 llama.cpp 的 CMake
├── native/rust/                 Rust JNI 桥（pocketmoe_llama）与后续 MoE 原生组件
├── docs/                        架构、基准、隐私、模型说明
├── scripts/                     下载、构建、校验与基准脚本
├── licenses/                    第三方许可证与归属
├── .github/                     CI、Issue 模板、发布流程
├── LICENSE                      Apache-2.0
├── NOTICE
├── THIRD_PARTY_NOTICES.md
└── README.md                    中文为主，附英文摘要
```

## 文档

- [docs/architecture.md](docs/architecture.md) — 分层架构与 `RuntimePort`
- [docs/device-compat.md](docs/device-compat.md) — 12GB 设备资源策略
- [docs/models.md](docs/models.md) — 模型说明与获取
- [docs/privacy.md](docs/privacy.md) — 隐私说明
- [docs/build.md](docs/build.md) — 构建说明
- [docs/npu-snapdragon.md](docs/npu-snapdragon.md) — Snapdragon 预编译库、校验与许可证
- [docs/zipvoice-tts.md](docs/zipvoice-tts.md) — ZipVoice 模型准备、SAF 导入、CPU 边界与许可证
- [docs/release-process.md](docs/release-process.md) — v0.1.0 发布流程
- [docs/remote-knowledge.md](docs/remote-knowledge.md) — 远程知识库绑定、统一检索、召回调优与实测指标
- [docs/skill-import.md](docs/skill-import.md) — 预设助手导入提示词型 Skill（SKILL.md / ZIP）格式与字段
- [docs/online-update.md](docs/online-update.md) — 应用内在线更新：检查、弹窗、下载校验与系统安装器流程
- [docs/cache-and-context.md](docs/cache-and-context.md) — KV Cache 量化、前缀缓存与上下文压缩的设计、开关与验证

## 许可证

项目代码采用 Apache License 2.0，见 [LICENSE](LICENSE)。第三方组件各自保留原许可证，见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
