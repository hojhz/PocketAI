# PocketMoE 构建说明

> 适用：PocketMoE v0.1.0 的 `cpu` 与 `npu` runtime flavor。当前环境为 JDK 21 / Android SDK 35 / NDK 27.2.12479018 / CMake 3.22.1。下文所有命令都显式指定 flavor 与 build type。两种 flavor 都依赖固定版本的 sherpa-onnx AAR。

## 1. 目标平台与工具链要求

目标约束：Android 12+（minSdk 31）、arm64、targetSdk 35、build-tools 35.0.0、Android SDK Platform 35、JDK 17+（本机可用 21）。

| 项目 | 要求 | 说明 |
|---|---|---:|
| 最低系统 | Android 12+（minSdk 31） | 低于 API 31 不支持 |
| CPU 架构 | arm64（arm64-v8a） | 仅 arm64 发布；x86_64 模拟器不在支持范围 |
| targetSdk | 35 | |
| compileSdk | 35 | Android SDK Platform 35 |
| JDK | 17 及以上（本机可用 21） | 设好 `JAVA_HOME` |
| Android SDK Platform | 35 | `platforms;android-35` |
| Android SDK Build-Tools | 35.0.0 | |
| NDK | 27.x | 精确补丁号以 SDK Manager 列表为准 |
| CMake | 3.22.1 | `cmake;3.22.1` |
| Gradle | 仓库自带 Gradle Wrapper（8.11.1） | 不另装 Gradle，用 `gradlew` |

以上 SDK 包安装前需运行 `sdkmanager --licenses` 并接受许可证。

## 2. 一次性准备

### 2.1 安装 JDK、Android SDK 与工具链

1. 安装 JDK 17 及以上（本机可用 JDK 21）。验证：`java -version` 应显示 17+。
2. 安装 Android SDK Command-line Tools，然后安装指定组件：

```powershell
sdkmanager --licenses
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.0.12077973" "cmake;3.22.1" "platform-tools"
```

`27.0.12077973` 是 NDK 27.x 的一个示例补丁号，请换成 SDK Manager 列出的实际 27.x 版本。

### 2.2 设置环境变量

```powershell
$env:JAVA_HOME    = "C:\Program Files\Eclipse Adoptium\jdk-21"
$env:ANDROID_HOME = "C:\Users\<你的用户名>\AppData\Local\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"
```

| 环境变量 | 必填 | 值 |
|---|---:|---|
| `JAVA_HOME` | 是 | JDK 17+ 的安装根目录 |
| `ANDROID_HOME` | 是 | Android SDK 根目录（也可用未提交的 `local.properties` 的 `sdk.dir=`） |
| `ANDROID_SDK_ROOT` | 否 | 旧名，与 `ANDROID_HOME` 一致（已弃用） |
| `PATH` | 建议 | 追加 `%JAVA_HOME%\bin` 和 `%ANDROID_HOME%\platform-tools`（adb） |

也可以不用环境变量，在仓库根目录新建 `local.properties`（**不要提交**）并写 `sdk.dir=...`。

### 2.3 拉取源码与 llama.cpp 子模块

```bash
git clone --recurse-submodules <REPO_URL> PocketMoE
cd PocketMoE
git submodule update --init --recursive
git submodule status
```

- llama.cpp 是 `native/llama/` 下的 git submodule。**克隆后没有 `llama.cpp` 源码或目录为空，构建会失败**；补执行 `git submodule update --init --recursive`。
- 用 GitHub 的 ZIP 下载不会包含子模块，不要用 ZIP 构建。
- 子模块 commit 由仓库固定（用 `git submodule status` 核对），不要自行升级到更新的提交；升级需要按蓝图自动跑提示词回归和内存测试。

### 2.4 准备 sherpa-onnx Android AAR（必需）

`cpu` 与 `npu` flavor 都把 ZipVoice TTS 运行库编入构建产物。仓库不提交这个
58,117,176 bytes 的第三方 AAR，首次构建前必须运行：

```powershell
.\scripts\fetch-sherpa-onnx.ps1
```

Linux/macOS 或直接使用 Python：

```bash
python3 scripts/fetch-sherpa-onnx.py
```

固定上游与校验值：

- `https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar`
- SHA-256：`1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc`
- 默认目标：`native/prebuilt/sherpa-onnx-v2.0.4/sherpa-onnx-2.0.4.aar`

脚本支持断点续传；网络较慢时可重复传入 `--mirror-prefix`。下载内容仍必须匹配固定大小与
SHA-256。已有可信本地文件可通过 `--aar <路径>` 传入，完整选项见
`python scripts/fetch-sherpa-onnx.py --help`。`native/prebuilt/` 已被 `.gitignore` 排除。

Gradle 的 `verifySherpaOnnxAar` 任务挂在所有 `preBuild` 之前；缺少 AAR 时不会继续构建，
从而避免生成运行时在启动后才发现缺少 `libonnxruntime.so` 或 `libsherpa-onnx-jni.so`。

### 2.5（可选）准备 Snapdragon NPU 预编译库

CPU flavor 不需要此步骤。构建实验性 Hexagon NPU flavor 前运行：

```powershell
.\scripts\fetch-llama-snapdragon.ps1
```

脚本会下载 llama.cpp `b13604` 官方 Snapdragon 资产、强制校验 SHA-256，并只提取
白名单头文件、库与许可证到 `native/prebuilt/llama-b13604`。该目录不入库。Windows
入口需要 Python 3.8+；Linux/macOS 对应命令为
`python3 scripts/fetch-llama-snapdragon.py`。

完整校验流程、许可证限制和离线用法见 [npu-snapdragon.md](npu-snapdragon.md)。

### 2.6（可选）准备 ZipVoice 模型

模型不参与 APK 构建，只在真机「语音」页通过 SAF 导入；导入后可回到「对话」使用自动语音
回复与逐条重播。需要测试或自用时运行：

```powershell
.\scripts\fetch-zipvoice-model.ps1
```

脚本会校验模型包与 `vocos_24khz.onnx` 的固定 SHA-256，并生成
`models/zipvoice-distill-fp32-zh-en-emilia/`。目录结构、断点续传选项、ADB/SAF 导入流程与
CPU-only 后端边界见 [zipvoice-tts.md](zipvoice-tts.md)。

## 3. 构建与测试命令

在仓库根目录执行（Windows PowerShell 用 `.\gradlew.bat`，等价 POSIX 用 `./gradlew`）：

```powershell
.\gradlew.bat :app:assembleUnifiedDebug
.\gradlew.bat :app:assembleCpuDebug
.\gradlew.bat :app:testCpuDebugUnitTest
.\gradlew.bat :app:lintCpuDebug
```

| 命令 | 作用 | 主要产物 |
|---|---|---:|
| `gradlew :app:assembleUnifiedDebug` | 打包单文件 debug APK（Hexagon NPU + Adreno OpenCL + CPU 回退） | `app/build/outputs/apk/unified/debug/app-unified-debug.apk` |
| `gradlew :app:assembleUnifiedRelease` | 打包单文件 unsigned release APK（需通过 Qualcomm 再分发门禁） | `app/build/outputs/apk/unified/release/app-unified-release-unsigned.apk` |
| `gradlew :app:assembleCpuDebug` | 编译 CPU flavor debug APK（含 CMake/native） | `app/build/outputs/apk/cpu/debug/app-cpu-debug.apk` |
| `gradlew :app:syncNpuJniLibs` | 从默认目录同步 Snapdragon 预编译库 | `app/build/generated/npuJniLibs/arm64-v8a/` |
| `gradlew :app:assembleNpuDebug` | 编译实验性 Hexagon NPU flavor debug APK | `app/build/outputs/apk/npu/debug/app-npu-debug.apk` |
| `gradlew :app:assembleCpuDebugAndroidTest` | 编译 CPU flavor 的 instrumentation 测试 APK | `app/build/outputs/apk/androidTest/cpu/debug/app-cpu-debug-androidTest.apk` |
| `gradlew :app:assembleNpuDebugAndroidTest` | 编译 NPU flavor 的 instrumentation 测试 APK | `app/build/outputs/apk/androidTest/npu/debug/app-npu-debug-androidTest.apk` |
| `gradlew :app:testCpuDebugUnitTest` | 运行 CPU debug 的 JVM 单元测试 | `app/build/reports/tests/testCpuDebugUnitTest/index.html` |
| `gradlew :app:testNpuDebugUnitTest` | 运行 NPU debug 的 JVM 单元测试 | `app/build/reports/tests/testNpuDebugUnitTest/index.html` |
| `gradlew :app:lintCpuDebug` | 运行 CPU debug 的 Android Lint | `app/build/reports/lint-results-cpuDebug.html` |
| `gradlew :app:lintNpuDebug` | 运行 NPU debug 的 Android Lint | `app/build/reports/lint-results-npuDebug.html` |
| `gradlew :app:externalNativeBuildCpuDebug` | 只构建 CPU flavor 的 llama.cpp（JNI 桥已迁至 Rust） | CMake 构建目录 / `libllama.so`、`libggml*.so` |
| `gradlew :app:externalNativeBuildNpuDebug` | NPU flavor 仅校验预编译包（无 C++ 编译产物） | CMake 配置日志 |
| `gradlew :app:buildRustNativeCpuDebug` | 交叉编译 Rust JNI 桥并暂存（依赖 `externalNativeBuildCpuDebug`） | `app/build/generated/rustJni/cpuDebug/arm64-v8a/libpocketmoe_llama.so` |
| `gradlew :app:buildRustNativeNpuDebug` | 交叉编译 NPU flavor 的 Rust JNI 桥 | `app/build/generated/rustJni/npuDebug/arm64-v8a/libpocketmoe_llama.so` |
| `gradlew :app:installCpuDebug` | 安装 CPU flavor debug APK 到已连接设备 | 设备上的 `com.pocketmoe.app` |
| `gradlew :app:installNpuDebug` | 安装 NPU flavor debug APK 到已连接设备 | 设备上的 `com.pocketmoe.app` |
| `gradlew :app:connectedCpuDebugAndroidTest` | 在已连接设备运行 CPU debug 仪器测试 | 设备测试结果与报告 |
| `gradlew :app:connectedNpuDebugAndroidTest` | 在已连接设备运行 NPU debug 仪器测试 | 设备测试结果与报告 |

- 成功标准是 Gradle 退出码 0，并能在上述路径找到对应 flavor 的产物。
- 首次构建可能下载 Gradle 依赖；失败可加 `--stacktrace` 查看。
- 手动安装统一包：`adb install -r app/build/outputs/apk/unified/debug/app-unified-debug.apk`。
- 手动安装纯 CPU flavor：`adb install -r app/build/outputs/apk/cpu/debug/app-cpu-debug.apk`。
- 手动安装 NPU flavor：`adb install -r app/build/outputs/apk/npu/debug/app-npu-debug.apk`。
- `unified` 是 `npu` flavor 的单包复制入口，不是另一套原生库组合；它与 `cpu`、`npu` 使用相同
  `applicationId`，切换安装会覆盖设备上的同类应用。
- 发布构建与签名另见 [release-process.md](release-process.md)。

### 3.1 统一包与 NPU flavor 构建顺序

统一包与 NPU flavor 依赖 `native/prebuilt/llama-b13604` 中的匹配头文件和预编译库。首次构建先执行
[第 2.5 节](#25可选准备-snapdragon-npu-预编译库)的脚本，再运行：

```powershell
.\gradlew.bat :app:assembleUnifiedDebug
.\gradlew.bat :app:testNpuDebugUnitTest :app:lintNpuDebug
```

`:app:assembleUnifiedDebug` 依赖 `:app:assembleNpuDebug`；后者再依赖 `:app:syncNpuJniLibs`，
把 13 个白名单库放入生成的
`arm64-v8a/` 目录并打包。不要直接把预编译库复制到仓库源码目录。

### 3.2 推理后端的默认行为与手动选择

默认设置是 **自动：NPU → OpenCL → CPU，加载失败依次回退**。一次模型加载会按以下顺序尝试：

1. `hexagon`（Hexagon NPU / HTP0，`ggml-hexagon`）；
2. `opencl`（Adreno GPU）；
3. `cpu`（llama.cpp）。

任一后端未在当前安装包/设备注册、不可用，或 `llama_model_load_from_file` 失败，就记录失败原因并
继续下一候选；成功后界面显示实际后端。若全部失败，才向用户返回合并后的错误。
基准报告与日志使用上述规范标识；`hexagon` 不是 QNN 后端，`vulkan` 仅为后续预留值。

在“设置 → 推理后端”中手动选择“仅 Hexagon NPU (HTP0)”“仅 Adreno GPU (OpenCL)”或“仅 CPU”
时，候选列表只有所选项：该后端不可用或加载失败就立即报错，**不会回退到其他后端**。因此，若
要验证 NPU/OpenCL，应安装 `unified` 包并手动选择对应后端（也可使用调试用 `npu` flavor）；
`cpu` flavor 通常只提供 CPU。

### 3.3 Rust JNI 桥

JNI 桥是 `native/rust/pocketmoe_llama` 中的纯 Rust cdylib（零第三方 crate，手写 JNI 函数表与
`llama.h` FFI）。Gradle 变体任务 `buildRustNative<Flavor><BuildType>` 调用
`scripts/build-rust-native.py`：`cpu` flavor 链接 CMake 构建出的 `libllama.so` + `libmtmd.so`，`npu` flavor
链接 `native/prebuilt/llama-b13604/lib/libllama.so` + `libmtmd.so`（Qwen3.5 视觉看图必需）；产物暂存到
`app/build/generated/rustJni/<variant>/arm64-v8a/libpocketmoe_llama.so`，再经生成的 jniLibs
合入 APK。构建用 Rust 工具链通过 `CARGO_HOME` / `RUSTUP_HOME` 或 `POCKETMOE_RUST_HOME` 指定
（可用 `POCKETMOE_RUST_HOME` 或 `CARGO_HOME` 覆盖），脚本以 `--offline` 运行。
旧的 C++ 桥 `native/llama/src/pocketmoe_llama.cpp` 仅作参考保留，不再参与构建。

## 4. 常见报错与处理

| 报错（关键字） | 原因 | 处理 |
|---|---|---|
| `SDK location not found` | 没有设置 SDK 路径 | 设 `ANDROID_HOME` 或在 `local.properties` 写 `sdk.dir=` |
| `Android Gradle plugin requires Java 17` / `Unsupported class file major version` | `JAVA_HOME` 指向旧/不匹配的 JDK | 指向 JDK 17+ 的根目录（本机可用 21），重开终端 |
| `NDK not configured` / `No version of NDK matched` | NDK 缺失或版本不符 | `sdkmanager "ndk;27.<补丁号>"`，确认 `ndkVersion` 与 27.x 一致 |
| `CMake '3.22.1' was not found` | 未装 CMake 3.22.1 | `sdkmanager "cmake;3.22.1"`；检查 `local.properties` 的 `cmake.dir` |
| `fatal error: 'llama.h' file not found` / llama.cpp 源文件缺失 | 没初始化子模块 | `git submodule update --init --recursive`；确认 `native/llama/` 有内容 |
| `Failed to install ... some licences have not been accepted` | SDK 许可证未接受 | `sdkmanager --licenses` 逐项接受后重试 |
| `OutOfMemoryError: Java heap space` | Gradle daemon 堆不足 | 在 `gradle.properties` 设 `org.gradle.jvmargs=-Xmx4g -Dfile.encoding=UTF-8` 后重跑 |
| `Unable to locate ADB` | platform-tools 不在 PATH | `sdkmanager "platform-tools"` 并把它加入 PATH |
| `No such file or directory: ./gradlew` | Windows 下用了 POSIX 写法 | 改用 `.\gradlew.bat :app:assembleCpuDebug` |
| `Task ... not found`（未带 flavor 的单元测试或安装任务） | flavor 拆分后未指定 CPU 或 NPU | 改用带 flavor 的 `testCpuDebugUnitTest`、`installCpuDebug` 等任务 |
| `Missing sherpa-onnx Android AAR` | 尚未准备 ZipVoice 运行库 | 运行 `scripts/fetch-sherpa-onnx.ps1`，或用 `--aar` 校验已有文件 |
| `Missing Snapdragon llama.cpp package` | NPU flavor 未准备预编译包 | 运行 `scripts/fetch-llama-snapdragon.ps1`，或用 `-PpocketmoeNpuRoot=<绝对路径>` 指定包根目录 |
| `cargo not found` | 未安装 Rust 工具链或未设置路径 | 安装 Rust，或设置 `CARGO_HOME` / `POCKETMOE_RUST_HOME` |
| `INSTALL_FAILED_INSUFFICIENT_STORAGE` | 手机存储不足 | 释放空间（模型导入另需 ≥ 文件大小 + 1GB） |
| `INSTALL_FAILED_NO_MATCHING_ABIS` | 设备/模拟器不是 arm64 | 使用 arm64 真机或 arm64 系统镜像 |

## 5. 验证状态记录

| 日期 | 环境 | 命令 | 结果 | 证据 |
|---|---|---|---|---|
| 2026-12-22 | JDK 21 / Android SDK 35 / NDK 27.2.12479018 / CMake 3.22.1 | `:app:tasks --all` | 通过；已确认 `assembleCpuDebug`、`assembleNpuDebug` 及对应 test/lint/install 任务存在 | 构建任务列表 |
| 2026-12-22 | 同上 | `:app:testCpuDebugUnitTest :app:testNpuDebugUnitTest` | 通过；两个 flavor 各 25 项单元测试 | `app/build/reports/tests/testCpuDebugUnitTest/`、`app/build/reports/tests/testNpuDebugUnitTest/` |
| 2026-12-22 | 同上 | `:app:lintCpuDebug :app:lintNpuDebug` | 通过；两个 flavor 均为 0 error / 35 warning | `app/build/reports/lint-results-cpuDebug.txt`、`app/build/reports/lint-results-npuDebug.txt` |
| 2026-12-22 | 同上 | `:app:assembleCpuDebug :app:assembleNpuDebug :app:assembleCpuDebugAndroidTest :app:assembleNpuDebugAndroidTest` | 通过；两个 debug APK 与两个 androidTest APK 均生成 | `app/build/outputs/apk/cpu/debug/`、`app/build/outputs/apk/npu/debug/`、`app/build/outputs/apk/androidTest/` |
| 2026-12-22 | Redmi K100 Pro Max（SM8850，Android 17） | `RealDeviceInferenceTest`（`npu` flavor） | 通过 5/5；实际后端为 `hexagon`（Hexagon NPU · HTP0），覆盖 0.8B 两轮、4B、长提示词、取消与生成中关闭 | 2026-12-22 真机测试日志 |
| 2026-12-22 | 同上 | `smokeAndSecondTurn`（`cpu` flavor） | 通过；自动模式从不可用的 NPU/OpenCL 回退并实际加载 `CPU · llama.cpp` | 2026-12-22 真机测试日志 |
| 2026-12-22 | JDK 21 / Android SDK 35 / NDK 27.2.12479018 / Rust 1.100.1 | `cargo check --offline --locked --target aarch64-linux-android`（Rust JNI 桥） | 通过：0 error / 0 warning；`libpocketmoe_llama.so` 导出 10 个符号，NEEDED 为 `libc.so`、`libdl.so`、`libllama.so` | `native/rust/pocketmoe_llama/` |
| 2026-12-22 | 同上 | `:app:buildRustNativeCpuDebug :app:buildRustNativeNpuDebug :app:mergeCpuDebugJniLibFolders :app:mergeCpuDebugNativeLibs` | 通过；`merged_native_libs/cpuDebug` 中 `libpocketmoe_llama.so` 为 Rust 产物（548,560 bytes） | `app/build/intermediates/merged_native_libs/cpuDebug/` |
| 2026-12-22 | 同上 | prebuilt `b13604` 与 pinned 子模块的 `include/llama.h` SHA-256 比对 | 一致（`159CBE46...E457`）；结构体布局探针对两者均一致 | `native/rust/pocketmoe_llama/tools/layouts.txt` |

以上记录是 2026-12-22 的工程构建与冒烟证据，不代表 10 轮稳定性、完整 PSS/温度基准或
公开发布验收已经完成；这些项目仍须按 [testing.md](testing.md) 与
[benchmark.md](benchmark.md) 单独留档。以后变更源码时应追加新记录，不覆盖历史结果。
