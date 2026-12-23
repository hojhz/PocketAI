# 第三方组件与许可声明

本文件汇总 PocketMoE 仓库及其发布物中使用的第三方组件。各组件的版权归其各自作者所有，
并分别适用下表所列许可证；项目自身的代码适用根目录 `LICENSE` 中的 Apache License 2.0。

| 组件 | 固定版本 | 许可证 | 许可证文本 / 说明 | 用途 |
|---|---|---|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | commit `5f5071831712a1c0b640eaba4223707a25300aec` | MIT | `licenses/llama.cpp-MIT.txt` | native CPU 推理运行时（git 子模块） |
| [llama.cpp Snapdragon 预编译运行库](https://github.com/ggml-org/llama.cpp/releases/tag/b13604) | release `b13604` / commit `eab7ba7ffcc21ecc0ec05004cf14c7ebdfc3cb2d` | MIT；Qualcomm 组件另行核查 | `licenses/llama.cpp-MIT.txt` + `docs/npu-snapdragon.md` §5 | 可选实验性 `hexagon`/`opencl` 后端；构建前下载，不入库 |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Android AAR `v2.0.4` | Apache-2.0 | `licenses/Apache-2.0.txt` | ZipVoice TTS Java/JNI 与 C/C++ 运行库；构建前下载，不入库 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | 随 sherpa-onnx `v2.0.4` AAR 固定打包 | MIT | `licenses/onnxruntime-MIT.txt` | ZipVoice 在 Android 上进行 CPU ONNX 推理 |
| [ZipVoice](https://github.com/k2-fsa/ZipVoice) / ZipVoice-Distill FP32 | `sherpa-onnx` `tts-models` 固定资产 | 上游项目 Apache-2.0；模型包内数据需另行核对 | `licenses/Apache-2.0.txt` + `licenses/eSpeak-NG-NOTICE.md` | 可选本地语音合成模型；不随仓库或 APK 分发 |
| Huihui-Qwen3.5-abliterated GGUF（mradermacher） | `Huihui-Qwen3.5-{0.8B,4B,9B}-abliterated` 的 Q4_K_M 与 mmproj | Apache-2.0（模型卡）；abliterated 为社区修改版 | 模型卡与上游许可证 | 可选「无限制」变体；应用内按需下载，不随仓库或 APK 分发 |
| AndroidX Core KTX | 1.15.0 | Apache-2.0 | `licenses/Apache-2.0.txt` | Android 基础库 |
| AndroidX AppCompat | 1.7.0 | Apache-2.0 | `licenses/Apache-2.0.txt` | 界面兼容层 |
| AndroidX Activity KTX | 1.9.3 | Apache-2.0 | `licenses/Apache-2.0.txt` | Activity 与 Activity Result API |
| AndroidX Fragment KTX | 1.8.4 | Apache-2.0 | `licenses/Apache-2.0.txt` | 界面分片 |
| AndroidX Lifecycle Runtime KTX | 2.6.2 | Apache-2.0 | `licenses/Apache-2.0.txt` | lifecycle-aware 协程作用域 |
| Kotlin stdlib | 1.9.24 | Apache-2.0 | `licenses/Apache-2.0.txt` | Kotlin 运行时 |
| kotlinx.coroutines | 1.9.0 | Apache-2.0 | `licenses/Apache-2.0.txt` | 协程 |
| Apache Commons Compress | 1.21 | Apache-2.0 | `licenses/Apache-2.0.txt` | 声音模型 tar.bz2 安全解压 |
| AndroidX Test Ext JUnit | 1.2.1 | Apache-2.0 | `licenses/Apache-2.0.txt` | instrumentation 测试集成（仅测试） |
| AndroidX Test Runner | 1.6.2 | Apache-2.0 | `licenses/Apache-2.0.txt` | instrumentation 测试运行器（仅测试） |
| JUnit | 4.13.2 | EPL-1.0 | `licenses/EPL-1.0.txt` | JVM 与 instrumentation 测试框架（仅测试） |
| Hamcrest Core | 1.3 | BSD-3-Clause | `licenses/BSD-3-Clause-Hamcrest.txt` | JUnit 4 匹配器依赖（仅测试） |
| Gradle | 8.11.1 | Apache-2.0 | `licenses/Apache-2.0.txt` | 构建工具（仅构建期） |
| Android Gradle Plugin | 8.7.2 | Apache-2.0 | `licenses/Apache-2.0.txt` | 构建工具（仅构建期） |

AndroidX 表中的直接依赖及其解析出的同系列 AndroidX 传递模块采用 Apache-2.0；实际构建时由
Gradle 解析具体版本。测试依赖只进入测试配置，不随 CPU/NPU 应用 APK 分发。发布前仍须用解析后的
依赖图核对版本与声明是否变化。

## 测试依赖

- JUnit 4.13.2 使用 Eclipse Public License 1.0，全文见 `licenses/EPL-1.0.txt`；
  instrumentation 测试 APK 会包含测试框架，应用 APK 不包含。
- Hamcrest Core 1.3 是 JUnit 4 的传递依赖，使用 BSD 3-Clause 许可证，全文见
  `licenses/BSD-3-Clause-Hamcrest.txt`。
- AndroidX Test Ext JUnit 1.2.1 与 AndroidX Test Runner 1.6.2 使用 Apache-2.0，全文见
  `licenses/Apache-2.0.txt`；其解析出的 AndroidX Test 传递模块采用同一许可证。

## llama.cpp

- 上游仓库：https://github.com/ggml-org/llama.cpp
- 固定 commit：`5f5071831712a1c0b640eaba4223707a25300aec`
- 源码归档 SHA-256：`ec0808f689ba988cd4435d50f91a554a5a604b5cae6a4a2b1ba8a3c936b44c4c`
- 许可证全文：`licenses/llama.cpp-MIT.txt`
- 集成方式：`native/llama/llama.cpp` 为只读 git 子模块，不做修改。

## llama.cpp Snapdragon 预编译运行库（可选、不入库）

- 上游资产：`llama-b13604-bin-android-arm64-snapdragon.tar.gz`
- 资产 SHA-256：`3ba0f4f5b8dfae2a3592a82bfe482d9790effbcac4f59561710245ddd2c5cc2a`
- 获取脚本：`scripts/fetch-llama-snapdragon.py`（Windows 入口为同名 `.ps1`）
- 暂存位置：`native/prebuilt/llama-b13604`，由 `.gitignore` 排除
- 许可证全文：`licenses/llama.cpp-MIT.txt`（覆盖 llama.cpp 上游代码）

该资产中的 HTP 骨架、Hexagon 后端和 Adreno OpenCL kernel 可能由 Qualcomm 工具链
生成。MIT 许可证不自动授予 Qualcomm SDK 或固件的额外再分发权；公开分发含这些二进制的
APK 前，必须依据实际打包内容另行核对适用条款。尽职调查清单见
`docs/npu-snapdragon.md`。

## 模型权重

PocketMoE 不随仓库或 APK 分发任何模型权重。用户通过系统文件选择器导入的 GGUF 模型由
用户自行从原发布方获取，模型本身的许可证由发布方规定，需另行核对。

ZipVoice-Distill FP32、其参考音频和 vocoder 同样不在仓库或 APK 中。固定下载脚本从
`k2-fsa/sherpa-onnx` Release 获取后只在本地缓存和用户设备中保存；脚本校验公开的大小与
SHA-256，但这不等于 PocketMoE 获得模型、参考音频或语音数据的再分发许可。

## sherpa-onnx 与 ONNX Runtime

- 固定 AAR：`sherpa-onnx-2.0.4.aar`
- 大小：`58,117,176` bytes
- SHA-256：`1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc`
- 获取脚本：`scripts/fetch-sherpa-onnx.py`（Windows 入口为同名 `.ps1`）
- 暂存位置：`native/prebuilt/sherpa-onnx-v2.0.4/`，由 `.gitignore` 排除
- sherpa-onnx 许可证：Apache License 2.0，全文见 `licenses/Apache-2.0.txt`
- ONNX Runtime 许可证：MIT，全文见 `licenses/onnxruntime-MIT.txt`

AAR 实际包含 `libonnxruntime.so`、`libsherpa-onnx-c-api.so`、
`libsherpa-onnx-cxx-api.so` 与 `libsherpa-onnx-jni.so` 的 `arm64-v8a` 版本。构建脚本校验
AAR 的固定摘要和这四个库是否存在；公开发布 APK 前仍应对最终解析到的依赖图与上游源码树中的
许可证文件进行一次审计。

## ZipVoice-Distill 模型包与 eSpeak NG 数据

- 模型归档：`sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2`
- 大小：`477,800,463` bytes
- SHA-256：`3b6729d03bf4ba64deeec113048bdbbe55dbc30580b609be76342e0099fd23a8`
- Vocoder：`vocos_24khz.onnx`
- 大小：`54,157,409` bytes
- SHA-256：`bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0`
- 获取脚本：`scripts/fetch-zipvoice-model.py`（Windows 入口为同名 `.ps1`）

ZipVoice 项目代码采用 Apache-2.0。模型权重、训练/参考语音、词典和上游归档中的
`espeak-ng-data/` 可能适用各自的数据许可证，不能仅凭项目代码许可证推定可以不受限制地公开
再分发。eSpeak NG 上游采用 GPL-3.0（或更新版本）；公开打包或托管模型目录前应完成独立核查。
本仓库不包含这些数据，详见 `licenses/eSpeak-NG-NOTICE.md` 与 `docs/zipvoice-tts.md`。

## 未使用的项目

MobiInfer-Android 仅作为公开竞品与设计参考，本项目不复制其源码、素材、图标或商标。
