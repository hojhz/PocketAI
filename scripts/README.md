# scripts

| 脚本 | 用途 |
|---|---|
| `bootstrap-toolchain.ps1` | 检查 JDK / Android SDK / NDK / CMake，打印缺失项的 sdkmanager 命令 |
| `build-apk.ps1` | 调 Gradle 构建 Cpu/Npu flavor 的 Debug/Release APK，打印产物路径与 SHA-256 |
| `build-rust-native.py` | 交叉编译并暂存 Rust JNI 桥 `libpocketmoe_llama.so`（Gradle `buildRustNative*` 任务调用；不打包 APK） |
| `verify-model.ps1` | 校验 GGUF 魔数、文件大小与 SHA-256（可选 --ExpectedSha256） |
| `download-model.ps1` | 从原发布方下载 GGUF 并调用 verify-model 校验 |
| `fetch-llama-snapdragon.ps1` | Windows 入口：下载、校验并暂存固定版本的 llama.cpp Snapdragon 预编译库 |
| `fetch-llama-snapdragon.py` | 跨平台实现：固定 SHA-256、防路径穿越、ELF 校验与白名单暂存 |
| `fetch-sherpa-onnx.ps1` | Windows 入口：下载、断点续传、校验并暂存固定版本的 sherpa-onnx Android AAR |
| `fetch-sherpa-onnx.py` | 跨平台实现：固定 v2.0.4 AAR 的大小、SHA-256 与 arm64 库清单 |
| `fetch-zipvoice-model.ps1` | Windows 入口：下载并准备可直接通过 SAF 导入的 ZipVoice FP32 模型目录 |
| `fetch-zipvoice-model.py` | 跨平台实现：固定模型包/vocoder 校验值、安全解压与清单验证 |
| `check-repo.ps1` | 发布前检查：必需文件、禁入文件、体积上限、Manifest 无 INTERNET |
| `benchmark-report.schema.json` | 内置基准导出的 JSON 报告 schema |

脚本不扫描用户目录。联网脚本只使用用户显式提供的 URL，或固定版本上游地址并校验固定
SHA-256；`fetch-*` 脚本支持通过 `--mirror-prefix` 指定可信镜像前缀，官方地址会作为
后备，下载内容仍必须通过本地哈希校验。Python 入口需要 Python 3.8+。

常用命令：

```powershell
.\scripts\fetch-sherpa-onnx.ps1 --help
.\scripts\fetch-sherpa-onnx.ps1
.\scripts\fetch-zipvoice-model.ps1 --help
.\scripts\fetch-zipvoice-model.ps1
```

`fetch-sherpa-onnx` 把 AAR 放入 `native/prebuilt/sherpa-onnx-v2.0.4/`；
`fetch-zipvoice-model` 默认把可导入目录放在
`models/zipvoice-distill-fp32-zh-en-emilia/`。两者都被 `.gitignore` 排除。
模型准备与安卓导入步骤见 `docs/zipvoice-tts.md`。
