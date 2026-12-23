# PocketMoE 验收清单

> 适用：PocketMoE v0.1.0。验收条件照《PocketMoE 12G：开源端侧 AI 应用蓝图》第 7 节。
> 未真机测过的数字一律写「待真机测量」；没有证据的条目不得勾选。

## 0. 使用约定

- `- [ ]` = 未执行 / 待执行；`- [x]` = 已通过，**且**在「证据」列填了可打开的文件。
- 每条结果只能用：**通过 / 失败 / 未执行**。失败也要留档；未执行不算通过。
- 每条编号固定：`M1-01`、`M3-S01` 等。证据文件按第 8 节命名并存进 `evidence/v0.1.0/`。
- 前一里程碑全部勾选后才能开始下一里程碑；M1–M4 全绿才允许发布 v0.1.0。

## 1. M1 工程骨架

蓝图验收条件：Android 项目可构建出可启动 APK；展示设备内存、存储、ABI 和后端能力；CI 能完成 debug 构建与基础测试。

- [ ] **M1-01 Android 项目可构建出可启动 APK**：`gradlew :app:assembleCpuDebug` 退出码 0，`app/build/outputs/apk/cpu/debug/app-cpu-debug.apk` 存在；`adb install -r` 成功，冷启动进入主界面不崩溃。证据：构建日志、安装截图。
- [ ] **M1-02 展示设备内存、存储、ABI 和后端能力**：界面显示总内存、可用内存、存储余量、ABI（`arm64-v8a`）和后端能力（CPU，以及当前设备/flavor 是否提供 Hexagon NPU 与 Adreno OpenCL）。证据：截图 1 张。
- [ ] **M1-03 CI 能完成 debug 构建与基础测试**：CI 工作流运行 `:app:testCpuDebugUnitTest`、`:app:lintCpuDebug` 与 `:app:externalNativeBuildCpuDebug` 并成功，留下 commit 链接与测试报告。证据：CI 链接、日志。
- [ ] **M1-04 后端选择与回退语义可见**：默认“自动”按 `hexagon` → `opencl` → `cpu` 顺序加载，后端不可用或加载失败时依次回退并显示实际后端；手动“仅 Hexagon / 仅 OpenCL / 仅 CPU”只尝试指定后端，失败时不切换。报告和证据记录实际后端标识。证据：自动回退与手动失败各一份 logcat/截图。

## 2. M2 离线推理与后端验证

蓝图验收条件：导入小型 GGUF 后完成一次完整对话；支持流式输出、取消、错误提示和会话持久化；冷启动、加载和退出后内存都有可追踪记录。

- [ ] **M2-01 导入小型 GGUF 后完成一次完整对话**：经系统文件选择器（SAF）选 `.gguf` → 导入 → 加载 → 发送一条消息 → 得到完整回复，全程离线（飞行模式）。证据：截图、会话记录。
- [ ] **M2-02 流式输出**：首 token 在 `GenerationEvent.Finished` 前出现，增量按序追加，最终文本无缺字；记录实际后端（`cpu`/`opencl`/`hexagon`）。证据：录屏/事件日志，记 `ttftMs`（待真机测量）。
- [ ] **M2-03 取消**：生成中按「停止」→ 当前收集结束并收到 `GenerationEvent.Cancelled(stats)` 或由界面取消路径记录取消，之后不得再出现 `GenerationEvent.Token`；已生成文本保留并标「已取消」，可重新发送。证据：日志、截图。
- [ ] **M2-04 错误提示**：选择损坏/不支持的 GGUF 或超预算 → 出现可读的错误与可操作建议，应用不崩溃。证据：错误截图、日志。
- [ ] **M2-05 会话持久化**：杀进程后重开，会话列表与内容仍在；新建、重命名、清空会话可用。证据：重启前后截图。
- [ ] **M2-06 冷启动、加载和退出后内存都有可追踪记录**：分别记录冷启动、加载后、生成峰值、退出/释放后的 `totalPss`、`dumpsys meminfo` 输出（数值待真机测量）。证据：`meminfo.txt`、`benchmarkreport`。
- [ ] **M2-07 NPU 真机与自动回退**：在 Redmi K100 Pro Max 安装 `npu` flavor，确认 0.8B/4B 推理实际显示 `hexagon`；另验证后端不可用时按 `hexagon` → `opencl` → `cpu` 回退，手动模式失败不切换。证据：真机 logcat、测试输出、界面截图。
- [ ] **M2-08 对话语音回复与内存串行切换**：导入 ZipVoice 与参考音后，在对话页完成一轮文字回复并自动播放语音；验证单条「朗读」重播、播放中发送新消息会先停止语音，以及开关关闭后仅手动朗读。证据：录屏、logcat、`dumpsys meminfo` 前后读数和语音测试输出。

## 3. M3 K100 Pro Max 12GB 调优

蓝图验收条件：完成 Qwen3.5-4B 的 10 轮以上稳定性测试；验证后台切换、旋转屏幕、低电量、热状态和内存压力场景；产出可复现基准表，不出现 OOM 或 native 崩溃。

- [ ] **M3-01 完成 Qwen3.5-4B 的 10 轮以上稳定性测试**：按第 6 节分别完成 CPU 基线（实际 `cpu`）与 NPU 目标（实际 `hexagon`）两组；每组 10/10 轮通过并各留 10 份 `benchmarkreport`。若 NPU 组发生回退，必须按实际后端记录并另行说明，不能冒充 `hexagon`。证据：每组 `stability-10-rounds.md` + `round-01..10.json`。
- [ ] **M3-02 后台切换场景**：按第 5 节 S-01 执行并通过。证据：录屏、`meminfo`、logcat。
- [ ] **M3-03 旋转屏幕场景**：按 S-02 执行并通过。证据：录屏/截图、logcat。
- [ ] **M3-04 低电量场景**：按 S-03 执行并通过。证据：设置截图、日志。
- [ ] **M3-05 热状态场景**：按 S-04 执行并通过。证据：`dumpsys thermalservice` 输出、日志。
- [ ] **M3-06 内存压力场景**：按 S-05 执行并通过。证据：`am send-trim-memory` 输出、日志。
- [ ] **M3-07 产出可复现基准表**：CPU 与 NPU 至少各 3 次有效 run；每份报告含 `benchmark.md` 全部必填字段、六项属性和实际 `backend`，同后端数据才可计算中位数与 min~max；原始 JSON 在档。证据：benchmark 目录。
- [ ] **M3-08 不出现 OOM 或 native 崩溃**：10 轮与全部场景中 `adb logcat -b crash` 无 `FATAL EXCEPTION` / `SIGSEGV` / `SIGABRT` / `tombstone`，无 OOM 记录。证据：logcat 截取。
- [ ] **M3-09 预算达标**：`peakPssMb` 不超过 6.5GB~7GB 目标上限（实测值待真机测量），上下文默认 4096（8192 仅在 10 轮通过后开放）。证据：`benchmarkreport`。

## 4. M4 v0.1 公开预览

蓝图验收条件：GitHub 仓库具备许可证、README、贡献指南、隐私说明、发布包和校验值；新用户能按文档安装 APK、合法获取模型并完全离线使用；没有默认联网、遥测、商业追踪或隐藏下载。

- [ ] **M4-01 仓库材料齐全**：LICENSE（Apache-2.0）、README、CONTRIBUTING（贡献指南）、`docs/privacy.md`、release 包与 SHA-256 校验值都在。证据：链接、文件列表。
- [ ] **M4-02 新用户可照文档完全离线使用**：按 README 安装 APK → 记录 SHA-256 校验 → 从原发布方取得合法模型 → 飞行模式导入 → 对话成功。证据：全流程截图。
- [ ] **M4-03 没有默认联网、遥测、商业追踪或隐藏下载**：`AndroidManifest.xml` 无 `INTERNET` 权限；无统计/广告 SDK；无自动下载；抓包为空。证据：manifest 片段、网络检查记录。
- [ ] **M4-04 发布物一致**：源码 tag、APK、SHA-256、THIRD_PARTY_NOTICES、release notes 与当前提交一致（见 release-process.md）。证据：release 页面截图。

## 5. 场景测试操作卡

以下场景属于 M3，各做一次并记录。每张卡都要填「预期 / 实际 / 结论」。
其中 S-03～S-05 的自动省电、热策略和内存压力联动属于验收目标，当前 `DeviceGovernor`
尚未自动接入所有回调；执行前按 `implementation-status.md` 核对能力，未接入或未覆盖时写
「未执行」，不得记为通过。

### S-01 后台切换

1. 模型已加载并开始生成，至少已看到 1 个 token；立刻按 Home，等 30 秒。
2. 记录 `adb shell dumpsys meminfo com.pocketmoe.app`，再看 `adb logcat` 的取消记录。
3. 从最近任务回到应用。

预期：当前生成任务被取消，日志/界面不得把该轮记为 `Finished`；推理会话已释放、PSS 回落到加载前水平（待真机测量）；已生成文本保留并标「已取消」；不自动续跑、不崩溃。通过条件：以上全部 + 回前台可重新发送。

### S-02 旋转屏幕

1. 生成进行中把设备旋转 90° 再转回（也可用 `adb shell settings put system user_rotation 1`）。
2. 观察界面文本、会话状态与日志中的取消/关闭记录。
3. 另测一次「加载中旋转」。

当前实现预期：旋转触发视图重建时会取消并释放会话，重建后不保留正在进行的 native 生成；用户可重新加载/发送，进程不崩溃且不会重复释放同一 handle。跨重建续跑属于目标设计，未实现前不得写成通过。

### S-03 低电量

1. 把电量调到 ≤15% 或打开系统省电模式（`adb shell dumpsys battery set level 15`，记录触发方式）。
2. 进入应用：看是否有提示；尝试开始新请求、基准测试、加载 9B。

预期：显示低电量提示；上下文上限压到 2048；新请求被暂停；基准测试禁用；9B 禁选；不出现「关闭电池优化」引导，不申请豁免。通过条件：各项符合且无崩溃。

### S-04 热状态

1. 记录初始 `adb shell dumpsys thermalservice` 的 Thermal Status（应为 NONE）。
2. 持续生成或跑基准至状态升到 LIGHT / MODERATE / SEVERE（每 10 秒记录一次）。
3. 逐级观察响应；回到 NONE 后再等 60 秒观察恢复。

目标预期（照 [device-compat.md](device-compat.md) §4）：LIGHT 线程减 1 停预取；MODERATE 停新请求、上下文 2048；SEVERE 取消并卸载；恢复一次只升一级、60 秒后。当前未完整接入时写「未执行」；若长时间加热仍到不了某级，写「未覆盖」。证据：`thermalservice.txt`、日志。

### S-05 内存压力

1. `adb shell pidof com.pocketmoe.app` 取 pid。
2. 生成中依次执行 `adb shell am send-trim-memory <pid> RUNNING_MODERATE`、`RUNNING_LOW`、`RUNNING_CRITICAL`（每级间隔 5 秒）。
3. 观察日志和下发的动作。

目标预期（照 device-compat.md §3）：MODERATE 清缓存/停预取；LOW 停新请求、上下文 2048、禁基准；CRITICAL 取消当前任务并关闭会话；解除后可手动重新加载，无崩溃。当前未接入自动回调时写「未执行」。证据：命令输出、日志、前后 `meminfo`。

### S-06 ZipVoice 对话语音回复

1. 在「对话」页右上角打开「声音设置」，确认 ZipVoice 模型、参考 WAV 和参考文本均就绪。
2. 回到「对话」，开启「AI 回复生成后自动播放语音」，发送一句会得到较长中文回复的问题。
3. 记录文字完成时间、语音开始时间、RTF、播放完成状态，以及期间 `dumpsys meminfo com.pocketmoe.app`。
4. 点该回复下方「朗读」验证重播；在语音播放时发送下一条消息，确认语音立即停止且 Qwen 能继续回答。
5. 关闭自动语音开关后重复一轮，确认只显示文字，点击「朗读」仍可播放。
6. 播放中回到桌面，确认音频停止且进程不崩溃。

预期：文字内容不因语音处理而改变；对话中最多一个大型 native 模型驻留；播放中发送新消息不会出现两个模型同时加载或互相释放导致的崩溃。

## 6. 无 OOM / native 崩溃的 10 轮稳定性测试步骤

**准备（每组只做一次）**：设备 Redmi K100 Pro Max（12GB），记录系统 build、App commit 与 APK SHA-256；已导入 Qwen3.5-4B Q4_K_M 并确认 `modelSha256`；飞行模式、不充电、屏幕亮度固定、清后台；重启手机静置 ≥10 分钟且 `thermalStatus = NONE`；固定提示词（每轮相同，`inputTokens` 记入报告）、输出上限 256 token、temperature=0、`contextSize` 4096。分别执行 CPU 基线组（实际 `backend`=`cpu`）与 NPU 目标组（预期实际 `hexagon`）；每组开始前记录期望/实际后端。

**第 1～10 轮，每轮重复：**

1. `adb shell am force-stop com.pocketmoe.app` → 等 10 秒 → `adb logcat -c`。
2. 记录起始 `batteryTempC`、`thermalStatus`、电量。
3. 冷启动 App → 加载 Qwen3.5-4B Q4_K_M → 记 `loadMs`。
4. 发送固定输入，采集 `ttftMs`、`decodeTokensPerSecond`、`outputTokens` 与实际后端，直到 `GenerationEvent.Finished`；不得收到 `Error` 后仍记完成。
5. 记录 `peakPssMb`、`storageReadBytes`、`batteryTempC` 最大值、`thermalStatus` 最高值、`throttledMs`。
6. `adb shell dumpsys meminfo com.pocketmoe.app` → 保存；`adb logcat -d -b crash > logcat-round-N.txt` → 查 `FATAL EXCEPTION`、`SIGSEGV`、`SIGABRT`、`tombstone`。
7. 卸载模型并退出 App，记录退出后的 PSS；填 [benchmark.md](benchmark.md) §5.3 的模板表该轮一行。

**通过**：10/10 轮「结论=通过」，OOM=0，native 崩溃=0，10 份报告必填字段完整。任一轮 OOM 或 native 崩溃即整组不通过，留档并修后从第 1 轮重跑。

| 轮次 | 完成 | OOM（无/有） | native 崩溃（无/有） | 结论（通过/失败） |
|---:|:---:|:---:|:---:|:---:|
| 1 | [ ] |  |  |  |
| 2 | [ ] |  |  |  |
| 3 | [ ] |  |  |  |
| 4 | [ ] |  |  |  |
| 5 | [ ] |  |  |  |
| 6 | [ ] |  |  |  |
| 7 | [ ] |  |  |  |
| 8 | [ ] |  |  |  |
| 9 | [ ] |  |  |  |
| 10 | [ ] |  |  |  |

## 7. 基准报告导出步骤

1. 设备静置，确认 `thermalStatus = NONE`、不充电、飞行模式；记录起始电量与 `batteryTempC`。
2. App → 「基准测试」→ 选模型（Qwen3.5-4B Q4_K_M）、`contextSize` 4096；分别执行 CPU 与 NPU 目标配置 → 「开始」。完成后核对界面和 JSON 中的实际 `backend`（`cpu`/`opencl`/`hexagon`），自动回退时按实际值留档。
3. 点「导出 JSON」→ 屏幕**先显示完整报告预览**（逐字段）→ 确认 → 系统文件选择器选 `Documents/PocketMoE/` → 保存。
4. 用命令检查，`$r.schemaVersion` 必须为 `"1.0"`，16 个必填字段无缺：

```powershell
$r = Get-Content .\benchmark-2026-12-22T08-00-00Z-Redmi-K100-Pro-Max.json -Raw | ConvertFrom-Json
$required = @('schemaVersion','timestamp','device','model','quantization','contextSize','backend',
  'inputTokens','outputTokens','ttftMs','decodeTokensPerSecond','peakPssMb','storageReadBytes',
  'batteryTempC','thermalStatus','throttledMs')
$missing = $required | Where-Object { $null -eq $r.$_ }
if ($missing) { $missing } else { 'OK: all required fields present' }
```

5. 从设备拉取并留档：`adb shell ls /sdcard/Documents/PocketMoE/` → `adb pull /sdcard/Documents/PocketMoE/<file>.json .\evidence\v0.1.0\M3\benchmarks\`。
6. 记录该报告文件的 SHA-256（`Get-FileHash -Algorithm SHA256`），写入 INDEX.md 的「证据路径」与「SHA-256」栏。
7. 导出流程本身是**待真机验证**步骤：在有人实际完成前，只写步骤、不写「已通过」。

## 8. 证据与记录格式

目录（相对仓库根，`evidence/v0.1.0/`）：

```text
evidence/v0.1.0/
├── INDEX.md
├── M1/
├── M2/
├── M3/
│   ├── stability-10-rounds.md
│   ├── round-01.json ... round-10.json
│   └── benchmarks/
└── M4/
```

- 文件名：`<编号>_<短描述>_<yyyymmdd-hhmm>.<ext>`，如 `M3-S01_background_20261222-1830.mp4`。不用空格与中文文件名。
- 每条记录（Markdown）必须含：编号、日期时间、设备型号与系统 build、App commit 与 APK SHA-256、模型名+量化+`modelSha256`、配置（context/backend）、步骤、**预期**、**实际**、结论（通过/失败/未执行）、附件路径、记录人。
- 客观附件至少一项：截图/录屏、logcat 摘录、`benchmarkreport` JSON、`dumpsys` 文本。没有附件的「通过」无效。
- 原文要保留：logcat 摘录不得剪掉失败行；数字由 `benchmarkreport` 抄录，不改。**未测的数值写「待真机测量」，不得编造。**
- `INDEX.md` 每行：`编号 | 验收项 | 结果 | 证据路径 | 记录人 | 日期 | commit`。

单条记录模板：

```text
## M3-S01 后台切换
- 日期时间：
- 设备 / 系统 build：
- App commit / APK SHA-256：
- 模型 / 量化 / modelSha256：
- 配置：contextSize=4096, backend=hexagon|opencl|cpu（记录实际值；回退时注明）
- 步骤：
- 预期：
- 实际：
- 结论：通过 / 失败 / 未执行
- 附件：
```
