# PocketMoE 基准测试方法学

> 适用于 PocketMoE v0.1，`benchmarkreport` schemaVersion `1.0`。
> 本文中的数字只作格式示例；未在真机上测过的值一律写「待真机测量」，不得写成实测结论。

## 1. 硬性规则

1. 一次完整基准必须**同时记录**：**TTFT、decode tok/s、峰值 PSS、存储读取、温度、降频时间**。缺任意一项的记录不视为完整报告。
2. 对外引用任何速度数据，必须同时注明：**模型、量化、上下文、后端、输入长度、温度状态**。六项缺一不可，否则不得发布。
3. 没测过就写「待真机测量」；不得把估计、模拟或别人的数据写成自己的实测。
4. 报告保留原始 JSON 与设备信息，可复现；只挑最好的一次公布视为违规。
5. 报告的结构与字段以本文第 3 节为准，不做字段改名或删减。

## 2. 指标定义

| 指标（JSON 字段） | 定义 | 测量窗口与采集方式 |
|---|---|---|
| TTFT（`ttftMs`） | `t_first − t_submit`，单位毫秒 | 当前实现由 `NativeLlamaSession.generate()` 在 `nativeStartPrompt` 前开始计时，把首个 token 原始字节从 `nativeNextToken` 返回前的耗时写入 `GenerationStats.ttftMs`；含 prompt 处理与 prefill，不含应用冷启动与模型加载。模型加载时间另记为 `loadMs`（可选），不得混进 TTFT |
| decode tok/s（`decodeTokensPerSecond`） | 目标口径：`(outputTokens − 1) × 1000 ÷ (t_last − t_first)`，单位 token/s | 只算首 token 之后的 decode 段，`t_last` 为 `GenerationEvent.Finished` 到达时刻；`outputTokens < 2` 时记 `null` 并在 `notes` 说明。当前 `GenerationStats.tokensPerSecond` 仍按 `generatedTokens × 1000 ÷ decodeMs` 计算，正式对外对比前需把代码与该目标口径对齐 |
| 峰值 PSS（`peakPssMb`） | 本次 run 的 `totalPss` 最大值，单位 MB（1 MB = 1024 KB） | 从 `t_submit` 前一秒到收到终止事件：`ActivityManager.getProcessMemoryInfo(...).totalPss` 每 250 ms 采样一次取最大，并用 `dumpsys meminfo <pid>` 的 TOTAL PSS 前后核对 |
| 存储读取（`storageReadBytes`） | 本次 run 进程 `/proc/self/io` 的 `read_bytes` 增量，单位字节（≥0） | `t_submit` 前读一次、终止后读一次，后者减前者。含模型加载产生的读取；如果内核不提供该文件写 `-1` 并在 `notes` 说明，该次不参与排名 |
| 温度（`batteryTempC`） | 全程最高电池温度，单位 °C | `Intent.ACTION_BATTERY_CHANGED` 的 `EXTRA_TEMPERATURE ÷ 10`，每秒采样，取全程最大值。不要用环境温度替代 |
| 降频时间（`throttledMs`） | 全程 `PowerManager.getCurrentThermalStatus() != THERMAL_STATUS_NONE` 的累计毫秒 | 每 ≤1 s 读一次 `PowerManager.getCurrentThermalStatus()`，对非 NONE 的采样区间累加，单位 ms。采样不足必须写实际值并在 notes 说明 |

补充：`inputTokens` 是 tokenizer 对实际提示词（含系统提示）的 token 数，不是字符数；`outputTokens` 是本次生成的 token 总数（不含输入）。两者都由同一 tokenizer 实现计数并在报告中如实填写。

## 3. benchmarkreport JSON 字段表

一个 `benchmarkreport` 是一个 UTF-8 的 JSON 对象，文件名建议 `benchmark-<UTC时间>-<设备名>.json`。字段名区分大小写，不得用别名。

| 字段 | 类型 | 必填 | 单位 / 取值 | 说明 |
|---|---|---|---|---|
| `schemaVersion` | string | 是 | 固定 `"1.0"` | 本文档定义的 schema 版本；不兼容改动必须升版 |
| `timestamp` | string | 是 | RFC 3339 UTC，如 `2026-12-22T08:00:00Z` | 本次 run 的开始时刻 |
| `device` | object | 是 | 见下方子字段 | 设备描述，至少含 `manufacturer`、`model`、`soc`、`ramGb`、`androidApi` |
| `model` | string | 是 | 如 `Qwen3.5-4B` | 模型名（含参数量），不写路径；用 `modelSha256`（可选）记模型文件哈希 |
| `quantization` | string | 是 | 如 `Q4_K_M` | 与文件名中的量化标签一致，不得改写 |
| `contextSize` | integer | 是 | token，如 `4096` | 实际生效的上下文窗口大小（`n_ctx`） |
| `backend` | string | 是 | `cpu` / `opencl` / `hexagon` / `vulkan` | 记录本次实际成功加载的后端，不记录“自动”偏好；v0.1 当前使用 `cpu`、`opencl`、`hexagon`，`vulkan` 为后续预留值 |
| `inputTokens` | integer | 是 | token 数 | 提示词的 token 数（含系统提示） |
| `outputTokens` | integer | 是 | token 数 | 生成 token 总数，不含输入 |
| `ttftMs` | number | 是 | 毫秒，≥0，保留 1 位小数 | 见第 2 节定义 |
| `decodeTokensPerSecond` | number | 是 | token/s，保留 1 位小数；`outputTokens<2` 时 `null` | 见第 2 节定义 |
| `peakPssMb` | number | 是 | MB，≥0 | 全程 `totalPss` 最大值 |
| `storageReadBytes` | integer | 是 | 字节，≥0（不可测写 `-1`） | `/proc/self/io` `read_bytes` 的增量 |
| `batteryTempC` | number | 是 | °C，保留 1 位小数 | 全程最高电池温度 |
| `thermalStatus` | string | 是 | `NONE` / `LIGHT` / `MODERATE` / `SEVERE` / `CRITICAL` / `EMERGENCY` / `SHUTDOWN` | 全程出现过的最高 `PowerManager` 热状态 |
| `throttledMs` | integer | 是 | 毫秒，≥0 | 热状态非 NONE 的累计毫秒 |

`device` 子字段：`manufacturer`（string，厂商）、`model`（string，机型）、`soc`（string，SoC 名）、`ramGb`（number，物理内存 GB）、`androidApi`（integer，API 级别）。建议再加 `buildFingerprint`（string）。所有必填字段不得留空；不能测的量写 `-1` 或 `null` 并在 `notes` 写明原因。

可选附加字段（不能替代必填字段）：`modelSha256`、`appVersion`、`appBuildSha`、`runId`、`loadMs`、`notes`。

示例骨架（所有数字为占位，**不是实测**；`null` 表示待真机测量）：

```json
{
  "schemaVersion": "1.0",
  "timestamp": "2026-12-22T08:00:00Z",
  "device": {
    "manufacturer": "Xiaomi",
    "model": "Redmi K100 Pro Max",
    "soc": "Snapdragon 8 Elite Gen 5",
    "ramGb": 12,
    "androidApi": 35
  },
  "model": "Qwen3.5-4B",
  "quantization": "Q4_K_M",
  "contextSize": 4096,
  "backend": "hexagon",
  "inputTokens": null,
  "outputTokens": null,
  "ttftMs": null,
  "decodeTokensPerSecond": null,
  "peakPssMb": null,
  "storageReadBytes": null,
  "batteryTempC": null,
  "thermalStatus": "NONE",
  "throttledMs": null
}
```

## 4. 公平对比规则

两次结果只有在下面各项一致时才叫「可比」，否则只能写「不可比」，并写明差在哪一项：

1. **同一设备与同一系统**：同机型、同 RAM 档、同 Android build / buildFingerprint；跨设备不得直接宣称谁更快。
2. **同一模型文件**：同 `modelSha256`、同 `quantization`。
3. **同一配置**：同 `contextSize`、同 `backend`、同线程数、同采样参数（默认 temperature=0 / greedy）。任何一档改了就不能放在同一张对比表里。
4. **同一输入长度**：`inputTokens` 相差不超过 1%，用同一段提示词、同输出 token 上限。
5. **同一热基线**：起始 `thermalStatus` 均为 `NONE`、起始 `batteryTempC` 相差不超过 2°C；同室温、同充电状态、飞行模式、固定屏幕亮度、清空后台并静置。测试全程不得充电。
6. **同一种冷热状态**：冷启动（冷启动含加载时间）与热态（模型已加载）分开列，不混算。
7. **样本数**：每种条件至少 3 次有效 run，报**中位数 + 最小值~最大值**，不得只报最好的一次。所有原始 JSON 一并留档。
8. **全部六项一起报**：TTFT、decode tok/s、峰值 PSS、存储读取、温度、降频时间缺一项就不完整；不得只挑快的数据说。
9. 任何一次 `thermalStatus` 非 `NONE` 的 run 都如实保留并标注；不能以「不好看」为由删。无效 run 只能因为技术原因作废并写明原因。

每条对外宣传/文档里的速度句必须包含这六项属性——**模型、量化、上下文、后端、输入长度、温度状态**。合规模板：

> 在 [设备+内存] 上，[模型] [量化]，[上下文] 上下文，[后端] 后端，[输入长度] token 输入，[温度状态]（电池 [温度] °C）：TTFT [待真机测量] ms，decode [待真机测量] tok/s，峰值 PSS [待真机测量] MB，存储读取 [待真机测量] bytes，降频 [待真机测量] ms。

## 5. 10 轮稳定性测试模板

### 5.0 后端覆盖规则

- 同一组稳定性数据只允许一种**实际后端**；JSON 的 `backend` 必须是成功加载后实际使用的值。
- 至少分别建立 CPU 基线与 NPU 目标两组：CPU 基线实际值应为 `cpu`；NPU 目标在 K100 Pro Max 上应实际为
  `hexagon`。若需要比较 Adreno GPU，再单独建立实际值为 `opencl` 的组。
- 自动模式发生回退时，按实际后端记录并注明“回退”；回退结果不能写成 `hexagon`。回退正确性应另有
  logcat/测试证据，不混入 `hexagon` 的吞吐表。
- CPU 与 NPU 组必须使用同一模型、量化、上下文、输入与采样参数；不能把两组数据合并成一张中位数表。

### 5.1 固定条件（整组开始前记录）

- 设备：Redmi K100 Pro Max（12GB；主验证设备）；系统 build、App commit、APK SHA-256：填写。
- 模型：Qwen3.5-4B，Q4_K_M，`modelSha256`：填写；`contextSize`=4096；分别记录 CPU 基线组
  （实际 `backend`=`cpu`）与 NPU 目标组（预期实际 `backend`=`hexagon`）；线程数填写。
- 输入：固定提示词（同一条，逐轮相同），`inputTokens` 填入 `benchmarkreport`；输出上限 256 token，temperature=0（greedy）。
- 环境：飞行模式，不充电，固定屏幕亮度/自动亮度关，清后台；整组开始前重启手机并静置 ≥10 分钟，`thermalStatus`=NONE；电量 50%~80% 并记录。
- 每轮开始：`adb shell am force-stop com.pocketmoe.app`，等 10 秒，`adb logcat -c`。
- 每轮结束：保存该轮 `benchmarkreport`；`adb shell dumpsys meminfo com.pocketmoe.app`；`adb logcat -d -b crash` 搜索 `FATAL EXCEPTION`、`SIGSEGV`、`SIGABRT`、`tombstone`。

### 5.2 每轮步骤（第 1～10 轮重复）

1. 记录起始 `batteryTempC`、`thermalStatus`、电量、时间。
2. 冷启动 App → 加载 Qwen3.5-4B Q4_K_M（context 4096）→ 记 `loadMs` 和实际后端；CPU 组与 NPU 组分别执行。
3. 发送固定输入，开始计时；流式读取全部输出到结束；记录 `ttftMs`、`decodeTokensPerSecond`、`outputTokens`。
4. 读取并记录 `peakPssMb`、`storageReadBytes`、`batteryTempC` 最大值、`thermalStatus` 最高值、`throttledMs`。
5. 卸载模型并退出 App；记录结束后的 PSS；确认回到聊天页无残留。
6. 检查 `adb logcat -d -b crash` 无 `FATAL EXCEPTION`/`SIGSEGV`/`SIGABRT`/`tombstone`，记录 OOM 情况。
7. 填写下表该轮一行；进入下一轮。**不得跳过、不得更换输入、不得只报成功的轮次。**

### 5.3 模板表（复制使用，空白为待填）

| 轮次 | 实际 backend | 开始时间 | 起始电池温度 °C | 最高电池温度 °C | 最高 thermalStatus | TTFT ms | decode tok/s | peakPssMb | storageReadBytes | throttledMs | OOM（有/无） | native 崩溃（有/无） | 结论（通过/失败） |
|---:|---|---|---:|---:|---|---:|---:|---:|---:|---:|---|---|---|
| 1 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 2 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 3 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 4 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 5 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 6 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 7 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 8 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 9 |  |  |  |  |  |  |  |  |  |  |  |  |  |
| 10 |  |  |  |  |  |  |  |  |  |  |  |  |  |

**通过判定**：10/10 轮「结论=通过」，OOM 次数为 0，native 崩溃次数为 0，且 10 份 `benchmarkreport` 必填字段完整。任一轮 OOM 或 native 崩溃即整组不通过，保留失败记录，修复后从第 1 轮重跑。连续 10 轮只是最低要求（蓝图 M3 为「10 轮以上」）；要写更高轮次，沿用同一模板追加。

## 6. 存档与复现

- 每轮 JSON 原样保存，不改数值；命名
  `benchmark-<UTC>-<device>-<backend>-round-<nn>.json`，同一实际后端各轮及汇总表放同一目录。
- 汇总时只做转写：`min / median / max` 可直接算，但不能覆盖原始文件。
- 报告须附：App commit、APK SHA-256、`modelSha256`、测试日期、测试人、设备 buildFingerprint。
- 复现所需命令和导出步骤见 [testing.md](testing.md) 第 7 节；设备预算见 [device-compat.md](device-compat.md)。
