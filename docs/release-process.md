# PocketMoE v0.1.0 发布流程

> 适用于 PocketMoE v0.1.0 首次公开发布。发布的前置条件是 [testing.md](testing.md) 的 M1–M4 验收全部勾选并有证据；本页本身不代表任何验证结果。

## 1. 发布物清单

| 发布物 | 文件名 | 说明 |
|---|---|---|
| 源码 tag | `v0.1.0` | 指向发布 commit，附注签名 tag |
| 统一 APK | `PocketMoE-v0.1.0-arm64-unified.apk` | arm64，release 签名，Hexagon/OpenCL/CPU 自动回退；仅在 Qualcomm 组件再分发门禁通过后发布 |
| 纯 CPU 备选 APK | `PocketMoE-v0.1.0-arm64-cpu.apk` | 可选，arm64，release 签名，仅 CPU；仅用于不能再分发 Qualcomm 组件的发布 |
| 统一包校验值 | `PocketMoE-v0.1.0-arm64-unified.apk.sha256` | 一行：`<64位小写 SHA-256>  PocketMoE-v0.1.0-arm64-unified.apk` |
| CPU 校验值 | `PocketMoE-v0.1.0-arm64-cpu.apk.sha256` | 一行：`<64位小写 SHA-256>  PocketMoE-v0.1.0-arm64-cpu.apk` |
| 第三方声明 | `THIRD_PARTY_NOTICES.md` | 与仓库根一致 |
| Release notes | `release-notes-v0.1.0.md` | 与 GitHub Release 正文一致 |

## 2. 发布前检查单

逐项在 `checklist-v0.1.0.md` 打勾并签名。全部为 `- [x]` 才能开始发布。

### 2.1 代码与许可

- [ ] `LICENSE` 是 Apache-2.0 全文，`NOTICE` 存在；发布物附一份许可证副本。
- [ ] `THIRD_PARTY_NOTICES.md` 覆盖全部第三方组件（含 llama.cpp 的 commit 与许可证），每条都指向 `licenses/` 下的许可证文本。
- [ ] `git ls-files` 无模型权重（`*.gguf`、`*.ggml`、`*.safetensors`、`*.onnx`）及任何 `*.bin`。
- [ ] 无签名密钥、个人配置、本机路径、`.env`、`local.properties` 进入 git。
- [ ] ADR-0001 的合规检查全部通过：没有 MobiInfer-Android 的代码、素材、图标或商标。
- [ ] **Qualcomm 再分发门禁**：若发布统一 APK，已逐项核对实际打包的 HTP 骨架、`libggml-hexagon.so`、Adreno OpenCL kernel 及其他 Qualcomm 工具链组件的再分发条款；记录核查负责人、日期、库清单、结论与证据路径，并更新 `THIRD_PARTY_NOTICES.md`。未通过时不得上传统一 APK，只发布 CPU APK。
- [ ] 若同时发布统一包与纯 CPU 备选包，二者使用同一 release 签名密钥。由于二者 `applicationId` 相同，用户不能并行安装，升级或切换必须使用相同签名。
- [ ] 若本次明确只发布 CPU APK，将 Qualcomm 门禁项标记为 `N/A（本次不发布统一包）`，并在 release notes 写明；不得留下会让人误以为 NPU 可用的链接或文件名。

### 2.2 质量门

- [ ] `gradlew :app:testCpuDebugUnitTest :app:testNpuDebugUnitTest` 通过，日志留存。
- [ ] `gradlew :app:lintCpuDebug :app:lintNpuDebug` 通过（无 error）。
- [ ] 干净 clone（含子模块）下 `assembleCpuDebug` 与 `assembleUnifiedDebug` 成功；如发布 instrumentation 测试包，同时构建 NPU flavor 的 androidTest APK。
- [ ] 统一包在目标 Snapdragon 设备上通过 `RealDeviceInferenceTest`（实际后端断言为 `hexagon`），并验证自动回退可落到 `cpu`。
- [ ] 发布 commit 的 CI 全绿（含许可证检查与文件体积检查）。
- [ ] [testing.md](testing.md) 的 M1–M4 全部勾选并附证据；CPU 基线与 NPU 目标各完成 10 轮稳定性，无 OOM、无 native 崩溃。

### 2.3 文档

- [ ] 仓库有：`docs/architecture.md`、`benchmark.md`、`privacy.md`、`models.md`、`build.md`、`device-compat.md`、`testing.md`、`npu-snapdragon.md`、`implementation-status.md`、`adr/0001-independent-implementation.md`、`release-process.md`。
- [ ] README 有「已实现 / 实验项」状态表，状态与验收证据一致（见第 7 节）。
- [ ] README 明确写：35B-A3B MoE 属研究轨道，不是 v0.1 功能；无「支持 35B」式模糊宣传。
- [ ] `docs/privacy.md` 与 `AndroidManifest.xml` 一致：仅 `INTERNET` 用于用户主动模型下载、不自动联网、无账号、无遥测、无广告、无默认崩溃上传。
- [ ] release notes 与第 6 节模板一致，含 SHA-256 与已知限制。

### 2.4 产物与发布

- [ ] `versionName = "0.1.0"`、`versionCode = 1`（提交里改）。
- [ ] 每个要发布的 APK 都从该 tag 的干净 clone 构建、已用 release 密钥签名，`apksigner verify --print-certs` 通过。
- [ ] 每个 APK 通过 16 KB 页兼容门禁：`zipalign -P 16 -c -v 4` 通过，且所有会由 Android 加载的 arm64 ELF `PT_LOAD` 对齐满足 16 KB；Hexagon DSP 骨架按其 ELF32/FastRPC 规则单独核对。
- [ ] 每个 APK 的文件体积检查通过（第 8 节）。
- [ ] 每个 APK 的 SHA-256 文件算好并核对；Release notes 中的文件名、大小与哈希一一对应。
- [ ] tag 打在该 commit 上；GitHub Release 上传全部发布物。
- [ ] 另一台机器重新下载每个已发布 APK → 对应 `sha256sum -c` 通过 → 安装成功 → 飞行模式下完成一次对话；统一包还需确认实际后端为 `hexagon` 或如实记录回退。

## 3. 版本号、提交与 tag

1. 改 `app/build.gradle` 的 `versionName = "0.1.0"`，`versionCode = 1`。
2. 提交：`release: PocketMoE v0.1.0`；记录 commit SHA。
3. 在确认为发布 commit 后创建并推送带签名的 tag：

```bash
git tag -s v0.1.0 -m "PocketMoE v0.1.0"
git push origin v0.1.0
```

- tag 名固定小写 `v0.1.0`；tag 必须指向构建 APK 的那个 commit（`git rev-parse v0.1.0^{commit}` 与构建 commit 一致）。
- 不移动已发布的 tag。发错了就发 `v0.1.1`，在 notes 说明。

## 4. 构建 APK 与 SHA-256

从 tag 的干净 clone 构建（发布人环境，不是本机）：

```powershell
git clone --recurse-submodules <REPO_URL> PocketMoE
cd PocketMoE
git checkout v0.1.0
.\gradlew.bat clean :app:assembleCpuRelease
.\scripts\fetch-llama-snapdragon.ps1
.\gradlew.bat :app:assembleUnifiedRelease
```

- CPU 未签名产物位于 `app/build/outputs/apk/cpu/release/app-cpu-release-unsigned.apk`。
- 统一包未签名产物位于 `app/build/outputs/apk/unified/release/app-unified-release-unsigned.apk`；只有第
  2.1 节的 Qualcomm 再分发门禁通过后才允许签名并上传。
- 签名密钥只在发布人本地/CI secret 里，不入库。若同时发布统一包与 CPU 包，二者必须使用同一 release 密钥；示例环境变量为
  `POCKETMOE_KEYSTORE`、`POCKETMOE_KEY_ALIAS`，密码由 `apksigner` 交互输入或通过受保护的
  CI secret 提供：

```powershell
$cpuIn = '.\app\build\outputs\apk\cpu\release\app-cpu-release-unsigned.apk'
$unifiedIn = '.\app\build\outputs\apk\unified\release\app-unified-release-unsigned.apk'
$cpuApk = '.\PocketMoE-v0.1.0-arm64-cpu.apk'
$unifiedApk = '.\PocketMoE-v0.1.0-arm64-unified.apk'

zipalign -p -f 4 $cpuIn '.\PocketMoE-v0.1.0-arm64-cpu-aligned.apk'
apksigner sign --ks $env:POCKETMOE_KEYSTORE --ks-key-alias $env:POCKETMOE_KEY_ALIAS `
  --out $cpuApk '.\PocketMoE-v0.1.0-arm64-cpu-aligned.apk'

zipalign -p -f 4 $unifiedIn '.\PocketMoE-v0.1.0-arm64-unified-aligned.apk'
# 仅在 Qualcomm 再分发门禁通过后执行以下签名与发布步骤。
apksigner sign --ks $env:POCKETMOE_KEYSTORE --ks-key-alias $env:POCKETMOE_KEY_ALIAS `
  --out $unifiedApk '.\PocketMoE-v0.1.0-arm64-unified-aligned.apk'

apksigner verify --print-certs $cpuApk
apksigner verify --print-certs $unifiedApk

foreach ($name in @('PocketMoE-v0.1.0-arm64-unified.apk', 'PocketMoE-v0.1.0-arm64-cpu.apk')) {
  $hash = (Get-FileHash ".\$name" -Algorithm SHA256).Hash.ToLower()
  "$hash  $name" | Out-File -Encoding ascii ".\$name.sha256"
}
```

- 别处验证：分别运行 `sha256sum -c PocketMoE-v0.1.0-arm64-unified.apk.sha256` 与
  `sha256sum -c PocketMoE-v0.1.0-arm64-cpu.apk.sha256`（应显示 OK）。哈希没有现成值，必须由
  实际产物算出后填，**不得编造或预填**。若 Qualcomm 门禁未通过，删除统一包与对应 SHA 文件，不发布半成品。

## 5. THIRD_PARTY_NOTICES.md

- 必须列出全部第三方组件：组件名 | 版本或 commit | 许可证 | 许可证文本（`licenses/` 下路径） | 用途。
- 至少覆盖 llama.cpp（附所固定子模块 commit 与它的许可证）以及全部 Kotlin/Android 依赖；每条版权声明照录。
- CPU APK 的声明覆盖 llama.cpp CPU 运行库；统一包另需列出实际打包的 Snapdragon 预编译库与 Qualcomm
  组件核查结论，不能把 llama.cpp 的 MIT 文本当作 Qualcomm 组件已获再分发的证明。
- 每次发布前与上一版 diff；CI 的许可证检查必须通过。第三方保留原许可证，不能被本项目的 Apache-2.0 覆盖。
- 发布物附 `THIRD_PARTY_NOTICES.md`；仓库根同名文件为准。

## 6. Release notes 模板

```markdown
# PocketMoE v0.1.0

发布日期：<YYYY-MM-DD>
源码：v0.1.0 @ <commit>
APK：
- PocketMoE-v0.1.0-arm64-unified.apk（<bytes> 字节，仅在 Qualcomm 再分发门禁通过后列出）
  SHA-256：<64 位小写>
- PocketMoE-v0.1.0-arm64-cpu.apk（可选，<bytes> 字节）
  SHA-256：<64 位小写>

## 安装
1. Redmi K100 Pro Max 等 Snapdragon 设备安装统一包；纯 CPU 包仅在统一包因许可受限而未提供时
   作为备选。对照对应 SHA-256 校验值核对；统一包与纯 CPU 包的 `applicationId` 相同，不能同时安装。
2. 在 Android 12+（arm64）设备上安装。
3. 从原发布方获取 GGUF 模型，在应用内用系统文件选择器导入。

## 本版已实现
- 本地 GGUF 导入/应用内在线下载与 CPU 文本对话：Qwen3.5-4B Q4_K_M，默认 4096 上下文
- 流式输出、停止生成、Markdown、会话保存与清空
- 设备检测、12GB 安全预设、内置小型基准与 JSON 导出

## 实验项
- Qwen3.5-9B Q4_K_M：实验档，需自备模型，不保证稳定
- Hexagon HTP0 / Adreno OpenCL：统一包内置；自动顺序为
  `hexagon` → `opencl` → `cpu`，实际后端与回退情况以日志/报告为准

## 已知限制
- 仅 Android 12+ / arm64；`cpu` flavor 仅提供 `cpu` 后端
- `hexagon` 后端为实验性，仅支持部分 Snapdragon 设备/量化；统一包是否提供以本 Release 为准
- 仅申请 `INTERNET` 用于用户主动下载模型；推理不联网，无账号、无遥测、无广告
- Qwen4-35B-A3B Q2_K 属研究轨道，不在 v0.1.0 中提供

## 许可证与隐私
- 代码 Apache-2.0；第三方声明见 THIRD_PARTY_NOTICES.md
- 隐私说明见 docs/privacy.md
```

`已实现` 的每一条必须对应 [testing.md](testing.md) 的通过证据；未通过的不能写成「已实现」。不得出现没有限定语的「支持 35B」。

## 7. README 的「已实现 / 实验项」状态表

README 靠前位置必须放此表。状态只用五种：**已实现**（有验收证据）｜**实验项**（可试、不承诺）｜**计划中**｜**研究轨道**｜**未验证**（有代码但无证据，不得写已实现）。

| 项目 | 状态 | 说明 |
|---|---|---|
| 本地 GGUF 导入/在线下载、Qwen3.5-4B Q4_K_M 文本对话、流式输出、停止生成、Markdown、会话保存/清空 | 按验收结果填写 | v0.1 核心，M2/M3 通过后才可写「已实现」 |
| 12GB 安全预设（默认 4096 上下文） | 按验收结果填写 | 见 device-compat.md |
| 内置小型基准测试与 JSON 导出 | 按验收结果填写 | 见 benchmark.md |
| Qwen3.5-9B Q4_K_M 实验档 | 实验项 | 需自备模型，不保证稳定 |
| Adreno OpenCL GPU 后端 | 实验项（统一包/`npu` flavor） | 自动模式按 NPU → OpenCL → CPU 尝试，OpenCL 为第二候选；需预编译包与真机证据 |
| Vulkan GPU 后端 | 计划中（v0.2） | |
| 文档导入与本地知识库 | 计划中（v0.2） | |
| 本地 OpenAI 兼容 API | 计划中（v0.3） | |
| Hexagon HTP NPU 后端 | 实验项（统一包/`npu` flavor） | 规范标识 `hexagon`，实现为 `ggml-hexagon`/HTP0；自动模式依次回退 `opencl`/`cpu`，手动模式不回退；公开统一包需先通过 Qualcomm 再分发门禁 |
| Qwen4-35B-A3B Q2_K 流式加载 | 研究轨道 | 不是 v0.1 功能 |

「按验收结果填写」必须在发布前改成五种状态之一；没有证据就写「未验证」。

## 8. 文件体积检查

v0.1.0 的初始门禁（首次构建后按实测校准，不声称已通过）：APK ≤ 80,000,000 字节，APK 内单个条目 ≤ 20,000,000 字节，且**不得包含模型权重**。

```powershell
$artifacts = @('.\PocketMoE-v0.1.0-arm64-unified.apk', '.\PocketMoE-v0.1.0-arm64-cpu.apk') |
  Where-Object { Test-Path $_ }
Get-Item $artifacts | Select-Object Name, Length
Add-Type -AssemblyName System.IO.Compression.FileSystem
foreach ($apk in $artifacts) {
  $z = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $apk))
  $z.Entries | Sort-Object Length -Descending | Select-Object -First 20 FullName, Length
  $z.Dispose()
}
git ls-files | Select-String -Pattern '\.(gguf|ggml|safetensors|onnx|bin)$'
```

- 最后一条应无输出（仓库无权重）。`unzip -l` 也可；把实际 APK 字节数与最大条目写进 release notes。
- 超标先停下修小，不得只写一句「已知」放行；没有阈值依据的数值不要自定。

## 9. 执行顺序

1. 冻结：记录基线 commit；确认 M1–M4 全部通过（[testing.md](testing.md)）。
2. 按 2 节逐项填 `checklist-v0.1.0.md` 并签名；任一未勾先修。
3. 改版本号并提交；在发布 commit 上打并推 tag（第 3 节）。
4. 从 tag 干净 clone 构建、完成 NPU 再分发门禁、分别签名、算 SHA-256、确认体积检查（第 4、8 节）。
5. 生成 THIRD_PARTY_NOTICES，写 release notes，更新 README 状态表（第 5、6、7 节）。
6. 建 GitHub Release：填 notes；Qualcomm 门禁通过时上传统一包及其 SHA-256，否则只上传 CPU 包及其 SHA-256，并附 `THIRD_PARTY_NOTICES.md`。发布前逐个核对哈希。
7. 从另一台机器下载验证每个已发布 APK 的 `sha256sum -c`、安装、飞行模式对话成功；发布后若发现错误，不删记录、不移动 tag，发 `v0.1.1`。
