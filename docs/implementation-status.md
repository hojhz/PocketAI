# PocketMoE 实现状态

状态日期：2026-12-25。对应蓝图《PocketMoE 12G：开源端侧 AI 应用蓝图》的 v0.1 范围，
当前版本 0.1.4（versionCode 5）。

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
