# PocketMoE 设备兼容与资源策略

> 适用：PocketMoE v0.1。主验证设备：Redmi K100 Pro Max（12GB RAM、Snapdragon 8 Elite Gen 5）。
> **下文所有数字都是开发用初始预算，不是真机结论；未测的项一律「待真机测量」，须用真机 PSS、温升与帧率数据校准。**
> **实现状态：第 3、4 节的自动压力/热联动是目标策略。** 当前 `DeviceGovernor` 提供预设、
> 预算判断与文字建议；`onStop`/`onDestroyView` 会取消并关闭会话，但自动监听和逐级执行尚未
> 完整接入，验收时必须按 [implementation-status.md](implementation-status.md) 标明“未执行”。

## 1. 12GB 主验证设备的资源预算

| 项目 | 初始预算 |
|---|---:|
| 为 Android / HyperOS 预留 | 3GB~3.5GB |
| 应用推理、KV、缓存目标上限 | 6.5GB~7GB |
| 默认上下文 | 4096 token |
| 确认稳定后开放 | 8192 token（手动实验选项） |
| 安全档模型 | Qwen3.5-4B Q4_K_M |
| 实验档模型 | Qwen3.5-9B Q4_K_M |

- 预算口径：**应用预算占用 = 模型权重常驻 + KV Cache + 计算缓冲区 + 临时分配 + tokenizer/框架开销**。上限以实测 `peakPssMb` 为准，不把「物理内存减系统占用」直接当安全预算。
- 模型加载前检查剩余存储和可用内存；不满足时给出可操作建议（减上下文、换 4B、关闭其他应用），不得硬载。
- `ActivityManager.MemoryInfo.availMem` 只能作为前置提示，不能当作安全余量；安全与否以同设备 `benchmarkreport.peakPssMb` 的证据为准。
- **12GB 默认 4K 上下文（4096 token）**。**只有完成 10 轮以上稳定性测试、确认无 OOM/native 崩溃后**，才允许开放 8192（标为实验选项）；回归即收回。
- 生成结束后释放临时缓冲区；离开应用或收到强内存压力时卸载推理会话。

## 2. 内存档位表（8GB / 12GB / 16GB）

> 除 12GB 外均为按 12GB 外推的**初始草案，未在真机验证，不得宣传**；全部数值待真机测量校准。

| RAM 档 | 系统预留 | 应用推理/KV/缓存上限 | 默认上下文 | 安全档 | 实验档 |
|---|---:|---:|---:|---|---|
| 8GB | 2.5GB~3GB | 4GB~4.5GB | 2048 | Qwen3.5-4B Q4_K_M（须先过内存预检） | 无 |
| 12GB | 3GB~3.5GB | 6.5GB~7GB | 4096（稳定后 8192） | Qwen3.5-4B Q4_K_M | Qwen3.5-9B Q4_K_M |
| 16GB | 4GB~5GB | 10GB~10.5GB | 4096（可试 8192） | Qwen3.5-4B Q4_K_M | Qwen3.5-9B Q4_K_M |

8GB 档不承诺 Qwen3.5-4B 稳定运行：只有内存预检通过才可尝试，默认只作 2K 上下文。16GB 档同样待真机确认。任何一档超预算都按第 3、4 节降级，而不是忽略。

## 3. 内存压力分级响应

监听 `ComponentCallbacks2.onTrimMemory(int)` 与 `ActivityManager.MemoryInfo.lowMemory`（每 5 秒轮询一次并在每次转场时复查）：

| 级别 | 触发信号 | 初始响应 |
|---|---|---:|
| 正常 | 无信号 | 按预算正常推理 |
| 收敛 | `TRIM_MEMORY_RUNNING_MODERATE`（5） | 清非当前会话的可重建缓存；暂停预取队列；当前生成继续 |
| 低 | `TRIM_MEMORY_RUNNING_LOW`（10） | 停止接收新请求；上下文上限压到 2048；禁用基准测试 |
| 危急 | `TRIM_MEMORY_RUNNING_CRITICAL`（15）或 `lowMemory == true` | 取消当前生成并关闭 Session（`cancel()` / `close()`）→ 清缓存 |
| 不可见 | `TRIM_MEMORY_UI_HIDDEN`（20）或 `onStop` | 取消生成并释放推理会话（**后台时释放推理会话**） |
| 彻底 | `TRIM_MEMORY_COMPLETE`（80） | 释放剩余可清内存；不再重载直到用户主动回前台 |

- 压力解除后**不自动重载**；用户再次进入对话并手动发送时才重新加载。
- 每次响应记录级别、时间、动作与前后 PSS（不含提示词正文）；用于 [testing.md](testing.md) 的 S-05 证据。

## 4. 热状态与功耗分级响应

用 `PowerManager.getCurrentThermalStatus()`（并注册 `addThermalStatusListener`）作为热信号，每秒采样 `batteryTempC`：

| thermalStatus | 值 | 初始响应 |
|---|---:|---:|
| `NONE` | 0 | 正常 |
| `LIGHT` | 1 | 暂停基准测试与预取；线程数减 1（至少留 2 条）；当前生成继续 |
| `MODERATE` | 2 | 不再接受新请求；上下文上限 2048；禁止加载实验档；当前请求完成后卸载 |
| `SEVERE` | 3 | 取消当前生成并关闭会话；只保留界面并提示降温 |
| `CRITICAL` / `EMERGENCY` / `SHUTDOWN` | 4~6 | 同 `SEVERE`，并停止一切推理与基准，直到回到 `NONE` |

- **缓慢调节**：降级立即执行；恢复要连续 60 秒 `thermalStatus == NONE` 且无内存压力，一次只恢复一级；30 秒内不得反复升降。
- 低电量（省电模式，或电量 ≤15%）按 `MODERATE` 的收敛策略处理：提示电量、上下文压到 2048、禁止 9B 与基准测试；不申请任何电池优化豁免。
- 任何状态变化写一条不含正文的本地日志，作为 [testing.md](testing.md) S-04 的证据。

## 5. 不提供的能力

v0.1 **不提供**：

- 常驻后台保活（不使用前台服务或 wakelock 维持推理）；
- 绕过系统电池限制（不引导关闭电池优化，不申请 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）；
- 静默自启动（不监听 `BOOT_COMPLETED`，不用 JobScheduler 拉起推理）；
- 后台自动续跑：`onStop` 即取消并释放推理会话，回前台由用户重新触发。

## 6. 预算校准方法

1. 按 [benchmark.md](benchmark.md) 的 10 轮模板在真机跑 `benchmarkreport`，取 `peakPssMb`、`batteryTempC`、`thermalStatus`、`throttledMs`。
2. 把实测峰值与上表对比：超过 6.5GB~7GB 或出现 OOM/native 崩溃，就下调该档上下文或降档。
3. 校准值写回本表并在旁边注明日期与报告文件；**没有报告的文件只能写「待真机测量」**。
4. 不要用「总内存减已用」的估算替代 PSS 实测；调整后的档位需重跑 10 轮验证。
