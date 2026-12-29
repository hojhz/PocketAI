# PocketMoE 实现状态

状态日期：2026-12-29。对应蓝图《PocketMoE 12G：开源端侧 AI 应用蓝图》的 v0.1 范围，
当前版本 0.1.9（versionCode 10）。

## 已落地的代码

| 能力 | 实现位置 |
|---|---|
| 设备检测 / 12GB 预设 / 内存压力 | `app/src/main/kotlin/com/pocketmoe/app/core/device/` |
| RuntimePort 抽象、llama.cpp Rust JNI 适配 | `.../core/runtime/`、`native/rust/pocketmoe_llama/` |
| 模型下载/导入、GGUF 头解析、视觉投影（mmproj） | `.../core/data/ModelStore.kt`、`.../core/model/RemoteModel.kt`、`.../ui/ModelsFragment.kt` |
| 对话、附件、图片（mtmd）、多图输入 | `.../ui/ChatFragment.kt`、`.../ui/ChatViewModel.kt`、`.../core/chat/` |
| ZipVoice TTS | `.../core/tts/`、`.../ui/TtsFragment.kt` |
| 0.1.1 预设助手 / 本地知识库 RAG / 工具调用 / 对话体验 / 备份恢复 | `.../core/presets/`、`.../core/rag/`、`.../core/tools/`、`.../core/backup/`、`.../ui/*Fragment.kt` |
| 0.1.2 MTP 投机解码（设置开关、Qwen3.5-4B MTP 目录、Rust MTP） | `core/data/SettingsStore.kt`、`ui/SettingsFragment.kt`、`core/model/RemoteModel.kt`（mtpModels）、`native/rust/pocketmoe_llama/src/{lib.rs,ffi.rs}` |

## 0.1.4 本地验证状态（2026-12-25）

- 版本：`versionName 0.1.4`、`versionCode 5`。
- JVM 单测：`testCpuDebugUnitTest` / `testNpuDebugUnitTest` 各 206 项通过；Lint 各 0 error / 3 warning。
- Rust：cargo check --target aarch64-linux-android 通过；两 flavor buildRustNative 成功，libpocketmoe_llama.so 604,016 B。
- 已构建：`app/build/outputs/apk/unified/release/PocketAI.apk`，35,802,260 字节，SHA-256
  `02379aa9f5d3b53a08aa547d6d182a2330cfb2b87a211c603eb9d0d2251b95cd`，v3 签名 + zipalign -P 16 通过。
- 0.1.4：`BenchmarkRunner` 的 `LoadConfig` 补 `mtpEnabled = settings.mtpEnabled`；基准 notes 标注 MTP 开关。
- 0.1.3 修复：`mtp_draft` 成功后对 ctx_dft 调 `llama_memory_seq_rm(..., base_pos, -1)`，清掉草稿 KV
  再进验证（此前重复解码报 `decode: failed to initialize batch` → `MTP draft process failed with code -1`）。
- 未执行：真机安装与回归（adb 无设备）；MTP 在 Hexagon/OpenCL 上的行为未验证。
- 相关研究：`docs/speculative-decoding-mtp-feasibility.md`、`docs/mtp-abliterated-merge-test.md`。

## 0.1.1 本地验证状态（2026-12-24）

- 版本：`versionName 0.1.1`、`versionCode 2`；JVM 单测 206 项；Lint 0 error / 3 warning；已打包 35,789,972 B
  SHA-256 `9c4e9b7833fef7bc092cd71c7f8be652f50cf4776cf4835954a20209b200e5be`，已上传 GitHub Release v0.1.1。
- 未执行真机回归（多图/拍照、知识库、工具、预设、备份导出/导入/回滚待真机验证）。
- 已知限制：PDF 与 embedding 未实现；知识库 FTS4+bigram；相机原图 >16MB 拒绝。

## 本地构建与验证状态（2026-12-22 基线）

- 两 flavor JVM 单测（当时各 25 项）通过；Lint 通过；clean build；Redmi K100 Pro Max NPU 5/5 与 CPU 回退冒烟。
- JNI 桥为纯 Rust cdylib（native/rust/pocketmoe_llama）；cargo check 0 error / 0 warning。
- 上述为构建与冒烟验证；10 轮稳定性、完整 PSS/温度/降频基准与正式 Release 门禁不自动通过。
- 旧单 flavor APK 路径不再作当前产物。

## 2026-12-26 新增（已纳入 v0.1.6）

- 知识库：新增远程知识库绑定（Dify / FastGPT / RAGFlow / 通用 HTTP JSON），每个本地知识库可绑定多个远程源；
  `UnifiedKnowledgeRetriever` 统一本地与远程检索（并行调用、单源超时/失败降级、加权 RRF + MMR、LRU/TTL 缓存），
  自动检索与 `knowledge_search` 工具共用；知识库页新增连接/绑定管理、检索测试、检索调优面板。
- 检索调优：`QueryRewriter` 边界改写扩召回、`RetrievalScorer` 覆盖率/词频饱和/短语/文档名/长度评分、
  `ResultFusion`、`RetrievalTuningStore`；备份包含 `remote.json` 与 `retrieval-tuning.json`，不含 API Key 密钥文件。
- 验证：`testCpuDebugUnitTest` 275 项通过（新增 69 项：远程协议 33、检索核心 35、调参实验 1）；
  `lintCpuDebug` 0 error / 16 warning；主源码编译通过。用户确认后已构建统一 Release APK
  `dist/PocketAI-0.1.5-release.apk`（arm64-v8a，35,998,924 B，v3 签名，
  SHA-256 `a3d288bad80cf0359b97e5c603e56978b85419ee7a13797ed5df7770c3a0449c`）；未真机验证。
  之后补充 `network_security_config.xml` 允许用户配置的 `http://` 远程知识库端点（修复 Android
  `Cleartext HTTP traffic ... not permitted`）并重新打包。

## 2026-12-27 新增（已纳入 v0.1.6）

- 预设助手：顶部「＋ 新建预设」右侧新增「导入预设」按钮，支持导入别人做好的提示词型 Skill：
  单个 `.md`/`.markdown`/`.txt`（`SKILL.md`，可选 YAML frontmatter：`name`/`description`/`temperature`/
  `max_tokens`/`default_tools`）或 `.zip` 技能包（导入其中全部 `SKILL.md`，无 `SKILL.md` 且仅一个文本文件时回退）。
  仅导入提示词与推荐参数，不执行脚本、不读取 references；重名自动加后缀；超过 4000 字拒绝导入。
- 新增 `core/presets/SkillImporter.kt`、`SkillImporterTest.kt`（19 项）与 `docs/skill-import.md`；
  修改 `ui/PresetFragment.kt`（按钮/文件选择/导入摘要）。
- 验证：`testCpuDebugUnitTest` 全量 294 项通过，0 失败；未真机验证文件选择器。
- 评测：小语料 19 条查询上 Recall@3 基线已饱和 1.0，调优后全部查询 MRR 0.9242→0.9773、nDCG@3 0.9387→0.9782；
  192 组网格最优与默认一致。详见 [remote-knowledge.md](remote-knowledge.md)。

## 0.1.6 发布状态（2026-12-27）

- 版本：`versionName 0.1.6`、`versionCode 7`；`CHANGELOG.md` 已同步。
- 内容：远程知识库绑定（Dify / FastGPT / RAGFlow / 通用 HTTP JSON）、统一检索与调优、局域网 HTTP 明文端点支持、预设助手导入提示词型 Skill（SKILL.md / ZIP）。
- 验证：`testCpuDebugUnitTest` 294 项通过，0 失败；`assembleUnifiedRelease` 成功；`zipalign -P 16` 与 `apksigner verify` 通过（v3 签名，证书 SHA-256 `395462bd…0e8e6`）。
- 发布包：`dist/PocketAI-0.1.6.apk`（arm64-v8a，36,023,500 B，SHA-256 `0d68002eaf841245dfd745ea08a56a6e69d6e59000724c61248823d613154c26`）；GitHub Release `v0.1.6` 上传 `PocketAI-0.1.6.apk` 与 `SHA256SUMS.txt`。
- 未执行真机回归（远程知识库、文件选择器导入、局域网 HTTP 连接待真机验证）。

## 2026-12-28 新增（已纳入 v0.1.7）

- 应用内在线更新：冷启动异步检查 GitHub 最新 Release，有新正式版本时弹窗显示版本与更新说明；
  「下载并安装」按需申请“安装未知应用”权限，弹窗内显示下载进度/可取消，流式写入并校验 SHA-256 与大小后，
  通过 FileProvider 交给系统安装器。离线/限流/无更新静默；草稿与预发布版本忽略；仅信任 GitHub HTTPS 资产地址。
- 新增 `core/update/AppUpdate.kt`（版本比较、Release 解析、SHA-256 校验值/URL 白名单）与 `core/update/UpdateManager.kt`
  （GitHub API 检查、下载、流式校验）；`MainActivity` 接入启动检查、更新弹窗、权限返回后续装与系统安装器；
  Manifest 新增 `REQUEST_INSTALL_PACKAGES`、`file_paths.xml` 新增 `updates` 缓存路径；`docs/online-update.md` 记录流程与限制。
- 验证：`AppUpdateParserTest` 11 项通过；全量 `testCpuDebugUnitTest` 305 项通过，0 失败；`lintCpuDebug` 0 error / 21 warning；
  主源码编译通过。未真机验证（更新弹窗、权限页返回、系统安装器、覆盖安装）。

## 0.1.7 发布状态（2026-12-28）

- 版本：`versionName 0.1.7`、`versionCode 8`；`CHANGELOG.md` 与 README 已同步。
- 内容：应用内在线更新（冷启动检查 GitHub Release、有新正式版本弹窗、显示进度/可取消下载、SHA-256 与大小校验、系统安装器安装）；其余功能继承 0.1.6。
- 验证：`testCpuDebugUnitTest` 305 项通过（新增 `AppUpdateParserTest` 11 项），0 失败；`lintCpuDebug` 0 error / 21 warning；`assembleUnifiedRelease` 成功；`zipalign -P 16` 与 `apksigner verify` 通过（v3 签名，证书 SHA-256 `395462bd…0e8e6`）。
- 发布包：`dist/PocketAI-0.1.7.apk`（arm64-v8a，36,056,268 B，SHA-256 `d08f8b7112aaf2f5973762a704daeb7ed6cefc1a1f495db183068361cff55def`）；GitHub Release `v0.1.7` 上传 `PocketAI-0.1.7.apk` 与 `SHA256SUMS.txt`。
- 在线更新从 `0.1.7` 起生效：`0.1.6` 及更早版本没有检查逻辑，需手动安装 `0.1.7`；之后发布 `0.1.8+` 时，`0.1.7` 用户冷启动会收到更新弹窗；更新弹窗、安装权限页、系统安装器与覆盖安装待真机验证。

## 2026-12-29 新增（已纳入 v0.1.8）

- KV Cache 量化：设置 → 缓存与上下文新增「自动 / F16 / Q8_0 / Q4_0」选择；原生层按模式设置 `type_k/type_v`（量化模式启用 Flash Attention、`offload_kqv`），初始化失败回退 F16/AUTO，记录实际 KV 类型；JNI `nativeLoadModel` 追加 `kvCacheMode`。
- 前缀缓存：新增「启用前缀缓存」开关（控制内存前缀复用与磁盘 prompt cache 读写，默认开）；prompt cache 文件名加入后端、上下文长度与实际 KV 类型，切换量化模式不再误用旧缓存；MTP 仍保持禁用前缀缓存。
- 上下文压缩：新增 `ContextCompressor`（提取式摘要、预算校验、放不下回退直接折叠，不调用模型、不修改原始会话）；`ChatViewModel` 超预算分支在开关开启时改用压缩，并更新上下文提示。
- 设置项 `kv_cache_mode`、`prefix_cache_enabled`、`context_compression_enabled` 自动保存并随备份恢复；`BenchmarkRunner` 同步使用新 LoadConfig 参数。
- 验证：`ContextCompressorTest` 17 项、`KvCacheModeTest` 2 项通过；全量 `testCpuDebugUnitTest` **324 项通过**，0 失败；`lintCpuDebug` 0 error / 21 warning；Rust `cargo check --offline --target aarch64-linux-android` 通过（host `cargo test` 因本机缺 MSVC 链接器未能执行）。真机量化推理与长对话压缩质量待验证。详见 [cache-and-context.md](cache-and-context.md)。

## 0.1.8 发布状态（2026-12-29）

- 版本：`versionName 0.1.8`、`versionCode 9`；`CHANGELOG.md` 与 README 已同步。
- 内容：可配置 KV Cache 量化（自动/F16/Q8_0/Q4_0，初始化失败回退 F16）、前缀缓存开关与按后端/上下文/实际 KV 类型隔离的 prompt cache 键、超预算提取式上下文压缩；继承 0.1.7 的在线更新与 0.1.6 的远程知识库/Skill 导入。
- 验证：`testCpuDebugUnitTest` 324 项通过（新增 `ContextCompressorTest` 17 项、`KvCacheModeTest` 2 项），0 失败；`lintCpuDebug` 0 error / 21 warning；Rust `cargo check --offline --target aarch64-linux-android` 通过并重新构建原生库；`assembleUnifiedRelease` 成功；`zipalign -P 16` 与 `apksigner verify` 通过（v3 签名，证书 SHA-256 `395462bd…0e8e6`）。
- 发布包：`dist/PocketAI-0.1.8.apk`（arm64-v8a，36,076,748 B，SHA-256 `66442325e8791217eee8d8b28a1c625c2b59f61247be94aef7a997d372ef8960`）；GitHub Release `v0.1.8` 上传 `PocketAI-0.1.8.apk` 与 `SHA256SUMS.txt`。
- 已安装 0.1.7 的用户：打开应用会通过内置在线更新检查到 `v0.1.8` 并弹窗提示更新；0.1.6 及更早版本不含在线更新逻辑，需手动安装 0.1.7 或更高版本。量化推理与长对话压缩质量待真机验证。

## 2026-12-29 后续修复（已纳入 v0.1.9）— 知渊 ZHIYUAN 远程知识库适配

- 新增 `RemoteProvider.ZHIYUAN`（知渊 ZHIYUAN）适配器：`POST {base}/api/search`（请求 `{kb_id, query, top_k}`，响应 `results[].{chunk_id, doc_title, seq, content, score}`）；`GET {base}/api/kbs` 把知识库名称/空值解析为 `kb_id`（默认 `kb_default`，按 baseUrl+输入缓存），未找到时列出可选知识库；根地址可容忍粘贴 `/api/search`、`/api/kbs`。
- 针对用户反馈的知渊 `HTTP 405 该接口不支持 POST 方法`：选择「知渊 ZHIYUAN」并填写服务根地址即可（此前用通用 HTTP JSON 填根地址/GET 接口导致 POST 到不支持的方法）；通用适配器遇 405 增加改用知渊的提示，并补充解析 `doc_title`、`seq`。
- 验证：`RemoteKnowledgeProtocolTest` 42 项通过（新增知渊端点/请求/响应/库列表/客户端解析与缓存/通用 405 提示等 10 项）；全量 `testCpuDebugUnitTest` **333 项通过**，0 失败。真机验证待完成。

## 0.1.9 发布状态（2026-12-29）

- 版本：`versionName 0.1.9`、`versionCode 10`；`CHANGELOG.md`、README、`docs/remote-knowledge.md` 已同步。
- 内容：知渊 ZHIYUAN 远程知识库原生适配与 405 修复；保留 0.1.8 的 KV Cache 量化、前缀缓存、上下文压缩与在线更新；`design/pocketai-app/` 新增设计工作台用全页面 HTML 原型。
- 验证：`testCpuDebugUnitTest` 333 项通过，0 失败；`RemoteKnowledgeProtocolTest` 42 项通过；`assembleUnifiedRelease` 成功；`zipalign -P 16` 与 `apksigner verify` 通过（v3 签名，证书 SHA-256 `395462bd…0e8e6`）。
- 发布包：`dist/PocketAI-0.1.9.apk`（arm64-v8a，36,084,940 B，SHA-256 `f301e4c7cb3a930273a656910b8e6b1eea789811c8262ab29d83db0b71b37462`）；GitHub Release `v0.1.9` 上传 `PocketAI-0.1.9.apk` 与 `SHA256SUMS.txt`。
- 已安装 0.1.7/0.1.8 的用户会通过内置在线更新收到 0.1.9 弹窗；0.1.6 及更早版本仍需手动安装 0.1.7 或更高版本。知渊真实路由器检索与界面回归待真机验证。
