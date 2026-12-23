# Snapdragon NPU 预编译运行库准备

> 状态：实验性构建基础设施。本文只说明如何获取、校验和暂存 llama.cpp 官方
> Snapdragon 预编译包；真机功能与性能结论以实际构建和测试报告为准。

## 1. 固定上游版本

PocketMoE 不把几十到上百 MB 的原生二进制提交进 Git。NPU 构建前，由脚本从
llama.cpp 官方 release 下载固定资产，校验哈希后只暂存构建所需文件：

| 项目 | 固定值 |
|---|---|
| 上游 | `ggml-org/llama.cpp` |
| Release | `b13604` |
| Commit | `eab7ba7ffcc21ecc0ec05004cf14c7ebdfc3cb2d` |
| 资产 | `llama-b13604-bin-android-arm64-snapdragon.tar.gz` |
| 大小 | `76,607,053` bytes |
| SHA-256 | `3ba0f4f5b8dfae2a3592a82bfe482d9790effbcac4f59561710245ddd2c5cc2a` |
| 许可证 | llama.cpp 的 MIT 许可证；Qualcomm 专有组件另见第 5 节 |

URL：
`https://github.com/ggml-org/llama.cpp/releases/download/b13604/llama-b13604-bin-android-arm64-snapdragon.tar.gz`

脚本不接受任意 URL；离线可用 `--archive` / `-Archive` 指向本地归档，但该归档
仍必须匹配上表的 SHA-256。

## 2. 准备命令

Windows PowerShell（需要 Python 3.8+）：

```powershell
.\scripts\fetch-llama-snapdragon.ps1
```

Linux、macOS 或任意带 Python 3.8+ 的环境：

```bash
python3 scripts/fetch-llama-snapdragon.py
```

默认缓存下载归档到用户缓存目录，并把白名单文件暂存到：

```text
native/prebuilt/llama-b13604/
```

该目录已在 `.gitignore` 中排除。成功时脚本会打印可直接用于 Gradle 的路径：

```text
POCKETMOE_NPU_ROOT=<绝对路径>/native/prebuilt/llama-b13604
```

可选参数：

| PowerShell | Python | 作用 |
|---|---|---|
| `-Destination <dir>` | `--dest <dir>` | 修改暂存目录 |
| `-CacheDir <dir>` | `--cache-dir <dir>` | 修改下载缓存目录 |
| `-Archive <file>` | `--archive <file>` | 使用本地 `.tar.gz`，不联网 |
| `-Force` | `--force` | 即使目标已通过校验也重新生成 |

相同参数再次执行会校验并复用已完成的暂存目录，不重复下载或解包。

## 3. 暂存内容与校验

脚本只提取下列文件，不整包解压：

- `include/*.h`：匹配版本的 llama.cpp / ggml 头文件；
- `lib/libllama.so`、`libmtmd.so`、`libggml.so`、`libggml-base.so`、`libggml-cpu.so`、
  `libggml-opencl.so`、`libggml-rpc.so`、`libggml-hexagon.so`；
- `libggml-htp-v73.so`、`v75`、`v79`、`v81`、`v85` 各架构 HTP 骨架；
- `libadreno-opencl-kernels.so`；
- 上游 `LICENSE`；
- 自动生成的 `manifest.json` 与 `SHA256SUMS`。

说明：Qwen3.5 视觉看图需要 `libmtmd.so`。若上游归档未提供或本地暂存目录缺失该文件，可用
`native/llama/llama.cpp`（固定 commit，`LLAMA_BUILD_MTMD=ON`、`BUILD_SHARED_LIBS=ON`）
为 `arm64-v8a` / Android 31 构建后放入 `native/prebuilt/llama-b13604/lib/`。该文件与
llama.cpp 同许可证（MIT），不提交进仓库。

校验流程：

1. 对下载文件计算 SHA-256，必须与固定值逐字匹配；
2. 遍历 tar 全部成员，拒绝绝对路径、`..`、反斜杠/盘符、符号链接、硬链接、设备文件与超限
   大小，再按固定白名单选择成员；
3. 主机侧 `.so` 必须是小端 ELF64、`e_machine=183`（AArch64）；
4. `libggml-htp-v*.so` 是供 FastRPC 加载的 Hexagon DSP 骨架，必须是小端 ELF32、
   `e_machine=164`（QDSP6），不能按 Android AArch64 库检查；
5. `manifest.json` 记录每个文件的路径、大小和 SHA-256，写入后再逐项复核。

在仓库根目录构建同时包含 NPU、OpenCL 与 CPU 回退的单文件统一包（Windows PowerShell）：

```powershell
.\gradlew.bat :app:syncNpuJniLibs
.\gradlew.bat :app:assembleUnifiedDebug
```

CPU flavor 不需要准备这些二进制：

```powershell
.\gradlew.bat :app:assembleCpuDebug
```

默认暂存目录与 Gradle 的默认 `pocketmoeNpuRoot` 一致，无需额外传参。若脚本使用自定义
`-Destination`，把 `-PpocketmoeNpuRoot=<该目录的绝对路径>` 传入；路径应同时包含
`include/` 和 `lib/`。`syncNpuJniLibs` 会把白名单库同步到 NPU 构建目录，CMake 则从该
根目录读取匹配版本的头文件。

### 构建产物与后端

- `npu` flavor 打包 Hexagon、OpenCL 与 CPU 原生库，可提供 Hexagon NPU / Adreno OpenCL
  / CPU 三种后端。
- `assembleUnifiedDebug` 将该 flavor 复制为 `app/build/outputs/apk/unified/debug/app-unified-debug.apk`；
  用户只需安装这一个文件，默认按 NPU → OpenCL → CPU 自动尝试。
- 基准报告和设置证据使用规范标识 `hexagon` 表示 `ggml-hexagon`/HTP0；它不是
  Qualcomm QNN SDK 后端，本项目当前也没有接入 QNN。
- “设置 → 推理后端”默认是 **自动：NPU → OpenCL → CPU，加载失败依次回退**；只有自动
  模式会在某后端不可用或模型加载失败后继续尝试下一项。
- 手动选择“仅 Hexagon NPU”“仅 Adreno GPU”或“仅 CPU”时只尝试指定后端；不可用或
  加载失败就报错，不会回退。
- `cpu` flavor 不依赖本文预编译包，通常只提供 CPU；自动模式尝试 NPU/OpenCL 后落到 CPU。

## 4. 发布与安全注意事项

- 不要把 `native/prebuilt/`、下载缓存、`libllama*.so` 或其他大二进制提交到仓库；
- 不要把脚本改成下载 `latest` 或跳过 SHA-256 校验；升级 llama.cpp 时应同时更新
  release、commit、资产名、大小、SHA-256、白名单与回归测试；
- APK 打包时应启用原生库解压（legacy packaging），让 FastRPC 能从真实文件路径加载
  HTP 骨架；同时设置 `ADSP_LIBRARY_PATH` 指向应用的 `nativeLibraryDir`；
- `b13604` 是实验性 Hexagon 后端，不是所有 Snapdragon 设备或所有量化类型都受支持；
  必须保留 CPU 回退并逐机型验证。

## 5. 许可证尽职调查

llama.cpp 上游使用 MIT 许可证，对应文本为 `licenses/llama.cpp-MIT.txt`。MIT 许可
允许使用、复制、修改和再分发，但保留版权与许可声明。

该官方资产还包含 HTP 骨架、Hexagon 后端以及 Adreno OpenCL kernel 等原生组件。
它们可能由 Qualcomm Hexagon SDK 或其他 Qualcomm 工具链生成。llama.cpp 的 MIT
许可证不会自动授予 Qualcomm SDK、工具链或固件组件的额外再分发权。

因此：

- 个人构建和在仓库中保留下载/校验脚本，不等同于已获得公开分发这些二进制的全部许可；
- 在发布包含这些 `.so` 的公开 APK 前，必须核对所用 Qualcomm SDK/组件条款，并保留
  上游 LICENSE、版本、源码对应关系及适用声明；
- 发布记录必须写明核查负责人、日期、实际打包库清单、结论与证据路径；未完成该门禁时，
  GitHub Release 只能上传 `PocketMoE-<version>-arm64-cpu.apk`，不得上传统一包；
- 将 `THIRD_PARTY_NOTICES.md` 更新为实际打包的版本；如条款无法满足，应发布不含这些
  二进制的 CPU 包，或改由用户在本机自行下载/构建；
- 本说明记录工程尽职调查，不构成法律意见。
