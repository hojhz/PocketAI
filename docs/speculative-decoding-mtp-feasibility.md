# 投机解码与 MTP 可行性研究

日期：2026-12-25  
范围：PocketAI（`D:\aiphone`）0.1.1 之后的推理加速路线评估，未改产品代码。  
关联：`native/llama/llama.cpp` submodule `5f50718`、预编译 `native/prebuilt/llama-b13604`（commit `eab7ba7`）、
Qwen3.5 模型目录（`core/model/RemoteModel.kt`）。

## 0. 结论（TL;DR）

- **MTP 可行，推荐为第一优先路线。** Qwen3.5 全系（0.8B / 2B / 4B / 9B）原生带 MTP 头
  （`mtp_num_hidden_layers: 1`），当前 llama.cpp（submodule 与 b13604 预编译库）已有
  `draft-mtp` 的完整实现（Qwen3.5 dense 单 MTP block）。不需要第二个模型。
- **宿主 CPU 实测（Qwen3.5-4B Q4_K_M，llama.cpp b13604，6 线程，128 token，greedy）：**
  13.8–14.0 tok/s → 18.9–22.5 tok/s，**+37% ~ +61%，平均 +46%**；首 token 接受率
  72%–92%，平均接受 2.7–3.4 个 draft token。默认采样温度 0.7 下 11.4 → 15.3 tok/s，+34%。
- **前提：现有 App 目录里的 Qwen3.5-*-Q4_K_M.gguf 都不含 MTP 张量。** `unsloth/Qwen3.5-4B-GGUF`
  的主模型是 block_count 32、426 个张量、无 nextn 层（0.8B 同样 320 张量无 nextn）。
  需要新目录项：`unsloth/Qwen3.5-*-MTP-GGUF`（block_count 33，`nextn_predict_layers = 1`），
  4B Q4_K_M 2,834,975,040 B，比现用 2,740,937,888 B 只大 94 MB。或 ggml-org 的独立
  `mtp-Qwen3.5-4B-Q4_0.gguf`（436 MB，单独的 MTP-only 文件，作 draft 模型路径）。
- **成本：** 内存约 +40–50 MiB（宿主 CPU 实测；加 94 MB 权重 + MTP 上下文 8 MiB KV@2048 +
  同量级 compute buffer），远低于 0.8B 独立 draft 方案（约 +0.5 GB 权重 + 独立上下文）。
- **零成本的 n-gram 自投机无效**：`ngram-simple` 0 次 draft，13.9 tok/s 与 baseline 相同；
  `ngram-cache` 12.7 tok/s，反而更慢。不建议作为主路线。
- **非贪心采样也能用**（llama-cli temp 0.7 实测 +34%，接受率 90/71/46%），但 PocketAI 的
  自定义 sampler 链要按 common_speculative 的 rejection sampling 重写一圈。
- **最大不确定性在设备端**：以上全部是 Windows CPU 实测（宿主机 Ryzen 5 5600），
  Hexagon HTP / Adreno OpenCL 上的 `graph_mtp` 是否能跑、内存与收益如何，**尚未真机验证**。

## 1. 效果预估（场景口径）

| 场景 | 预期 decode 加速 |
|---|---:|
| 代码 / 格式化 / 模板化输出（高可预测） | 1.4–1.8× |
| 普通中文问答（本机实测） | 1.3–1.6× |
| 自由创作 / 高温采样 / 短回答 | 1.0–1.2×，可能无收益 |
| 12GB 档 4B Q4_K_M 的直观感受（假设原 14 tok/s） | 18–22 tok/s |

加速比 = 1 + 平均接受长度 / (1 + draft 成本)；实际取决于接受率与后端（NPU 算力越强，
draft 开销越小，但验证一次多 token 的收益也取决于算子效率）。GPU 上已有负收益的公开案例
（llama.cpp PR #20700：9B Q4_K_M 在 RTX 5060 Ti 上 30→28.1 tok/s、接受率 82%），所以
**必须按后端分别测**。

## 2. 宿主 CPU 实测（2026-12-25）

环境：AMD Ryzen 5 5600（6C/12T）、Windows、`llama-cli` **b13604 (eab7ba7ff)** Windows CPU
构建（llama-b13604-bin-win-cpu-x64）。模型：`unsloth/Qwen3.5-4B-MTP-GGUF/Qwen3.5-4B-Q4_K_M.gguf`
（2,834,975,040 B，block_count 33，`nextn_predict_layers=1`）。参数：`-c 2048 -t 6 --temp 0
--top-k 1 --seed 42 -st -n 128`。

### 2.1 MTP（`--spec-type draft-mtp --spec-draft-n-max 3`）对 baseline

| Prompt | baseline tok/s | MTP tok/s | 加速 | #gen/#acc drafts | #gen/#acc tokens | mean acc len | acc rate/pos |
|---|---:|---:|---:|---:|---:|---:|---|
| 写一个 Python 快速排序函数，包含注释 | 13.8 | 18.9–19.2 | +37–39% | 47 / 34 | 139 / 79 | 2.68 | .723/.553/.404 |
| 请用三句话解释什么是量子纠缠 | 14.0 | 22.5 | +61% | 37 / 34 | 110 / 90 | 3.43 | .919/.865/.649 |
| 用 Python 写一个质数判断函数并给出 100 以内质数 | 13.9 | 19.5 | +40% | 46 / 33 | 138 / 80 | 2.74 | .717/.609/.413 |

三题平均：41.7 → 60.9 tok/s，**+46%**。同上，接受率（按位置）随位置迅速衰减
（第 1 位 72–92%，第 3 位 40–65%）——这是 n_max=3 最优的原因。

### 2.2 n_max 扫描（`写一个 Python 快速排序函数，包含注释` 同一题）

| n_max | tok/s | 相对 baseline | mean acc len |
|---:|---:|---:|---:|
| 1 | 17.1 | +24% | 1.76 |
| 2 | 18.3 | +33% | 2.40 |
| 3 | 19.2 | +39% | 2.68 |
| 4 | 17.2 | +25% | 3.02 |
| 5 | 13.8 | 0% | 3.02 |
| 6 | 13.2 | −4% | 3.15 |

结论：**默认 n_max = 3**（llama.cpp 默认也是 3）；n_max 4 开始 draft 开销大于收益。
应把 `--spec-draft-n-max` 做成设置项（建议 2–4）。

### 2.3 非贪心采样（temp 0.7 / top-p 0.9 / min-p 0.05 / repeat-penalty 1.1）

`请用三句话解释什么是量子纠缠。`：baseline 11.4 → MTP 15.3 tok/s，**+34%**；
#acc drafts 37/41，mean acc len 3.07，per-pos .902/.707/.463，#acc tokens 85/123。

说明 common_speculative 的 rejection sampling 在非贪心分布下也工作，但需要 PocketAI 的
rust 采样链实现对应接口；MVP 可先做 greedy/`top-k=1` 路径。

### 2.4 零成本替代：n-gram 自投机

| 配置 | tok/s | 注 |
|---|---:|---|
| baseline | 13.8 | |
| `--spec-type ngram-simple` | 13.9 | #gen drafts = 0，无效果 |
| `--spec-type ngram-cache` | 12.7 | #acc drafts 12，更慢 |

### 2.5 内存与磁盘

- 模型文件：4B Q4_K_M 2,740,937,888 → MTP 版 2,834,975,040，**+94 MB**。
- 官方 safetensors 里 MTP 共 15 个张量、120,599,552 个元素（BF16 约 241 MB）:
  `mtp.layers.0.*`（q/k/v/o、q_norm/k_norm、mlp、输入/后 norm）+ `mtp.fc` +
  `mtp.pre_fc_norm_embedding/hidden` + `mtp.norm`。
- MTP 版 Q4_K_M GGUF 的 `blk.32.*` 共 15 个张量（4 个 nextn：eh_proj / enorm / hnorm /
  shared_head_norm）。
- 宿主 CPU 实测总内存 1376 → 1415 MiB（+39），CPU_REPACK 1434 → 1478（+44）；
  MTP 上下文 KV 8.00 MiB @2048（1 layer），基线 KV 64 MiB。整体约 +40–50 MiB。
  12GB 档 4096 上下文按比例约 +15–25 MiB KV，不会挤爆 12GB 预算。
- 对比：0.8B Q4 draft 模型 532,517,120 B（+0.5GB），还要独立上下文和预填，量级完全不同。

## 3. 模型侧事实（已核实）

- `Qwen/Qwen3.5-4B/config.json`：`text_config.mtp_num_hidden_layers = 1`，
  `mtp_use_dedicated_embeddings = false`，32 层、hidden 2560、vocab 248320（gpt2 BPE）、
  `tie_word_embeddings = true`。
- 官方 safetensors 索引里有 15 个 `mtp.*` 张量（见 §2.5）→ 模型本身确有 MTP 权重。
- `unsloth/Qwen3.5-4B-GGUF`（0.1.1 的目录源，`Q4_K_M` 2,740,937,888 B）：block_count 32、
  426 张量、无 nextn → **无 MTP**。0.8B 的 Q4_K_M 也 320 张量/无 nextn。
- `unsloth/Qwen3.5-4B-MTP-GGUF`：Q4_K_M 2,834,975,040 B、block_count 33、441 张量、
  `qwen35.nextn_predict_layers = 1`；同 repo 还有 BF16/Q8_0/UD 系列。
- `ggml-org/Qwen3.5-4B-GGUF`：主模型（32 块，Q4_K_M 3,032,091,584 B，比 unsloth 大）+
  独立 `mtp-Qwen3.5-4B-Q4_0.gguf` 436,417,984 B、`mtp-...-Q8_0.gguf` 814,560,704 B、
  `mtp-...-BF16.gguf` 1,523,578,304 B（独立 MTP-only draft，作为 draft 模型路径）。
- `unsloth/Qwen3.5-0.8B-MTP-GGUF`、`Qwen3.5-2B-MTP-GGUF`、`Qwen3.5-9B-MTP-GGUF` 等在
  hf-mirror 的模型搜索结果中存在（未逐个下载验证）。
- 当前 App 目录（`core/model/RemoteModel.kt` 的 `Qwen3.5-0.8B/4B/9B Q4_K_M` + mmproj）都是
  non-MTP 文件。要启用 MTP 必须新增目录项（新 URL/SHA-256），**不能直接拿现有文件开 MTP**。

## 4. llama.cpp 能力现状（源码 + 预编译）

- submodule `5f50718`：`common/speculative.h` 的 `common_speculative_type` 已有
  `COMMON_SPECULATIVE_TYPE_DRAFT_MTP`（还有 draft-simple/eagle3/dflash/dspark/dfash2/
  lilicorr/ngram-*）；`common/speculative.cpp:1982` 起是 `common_speculative_impl_draft_mtp`
  实现，明确注释 "neither (qwen35 / qwen35moe): a single trained MTP head"。
- `src/models/qwen35.cpp` 有 `llama_model_qwen35::graph_mtp`（v0.1.1 里已读到），
  用一个 full-attention 的 MTP block（`n_layer_nextn == 1`），
  有 `create_memory` 的 MTP 分支（单独 attn KV）。`common_speculative_types_from_gguf`
  通过 `blk.{block_count-1}.nextn.eh_proj.weight` 是否在 GGUF 里自动识别 MTP。
- **b13604 预编译 libllama.so 也带**：`llvm-nm` 可见
  `llama_model_qwen359graph_mtp` 及 `llama_context::get_embeddings_nextn` 等符号；头文件
  `llama.h` 有 `llama_model_params.load_mtp`、`llama_context_params.ctx_type` /
  `ctx_other`、`llama_set_embeddings_nextn`、`llama_get_embeddings_nextn_ith`、
  `llama_set_embeddings_nextn_dev`、`llama_set_ctx_state_src`、`llama_batch_ext_set_embd_state`
  等新 API。**宿主实测用的正是 b13604，已能跑通 `--spec-type draft-mtp`。**
- 但 **libcommon（common_speculative）没有打进 App**：`native/llama/CMakeLists.txt` 对
  CPU flavor 设 `LLAMA_BUILD_COMMON OFF`；NPU 预编译包也只有 libllama/libggml/libmtmd。
  所以不能直接在 Android 调 `common_speculative_init` 等，要把它搬进 Rust 或另编 C++ shim。

## 5. 要落地到 PocketAI 的改动清单（评估）

### 5.1 需要动的地方

| 层面 | 需改 | 说明 |
|---|---|---|
| 模型目录 | `core/model/RemoteModel.kt` | 新增 Qwen3.5 MTP 变体目录项（4B 优先；0.8B/2B/9B 可选）；当前条目不动 |
| Rust FFI | `native/rust/pocketmoe_llama/src/ffi.rs` | 声明上述 nextn / ctx_other / batch_embd_state 的 C API（`llama_model_params.load_mtp`、`llama_context_params.n_rs_seq`/`ctx_type`/`ctx_other` 字段已在现有 FFI 结构里） |
| 模型加载 | `native/rust/pocketmoe_llama/src/lib.rs` | `load_mtp = true`；target context 的 `n_rs_seq = n_max`（Qwen3.5 是 hybrid DeltaNet + attention，需要 recurrent state 快照才能在拒绝时回滚）；另建 ctx_dft（`ctx_type = LLAMA_CONTEXT_TYPE_MTP`、`ctx_other = ctx_tgt`、`n_ctx = n_ctx(tgt)`、`n_seq_max = 1`） |
| 解码循环 | 同上 | MTP 的 process/draft/accept 三步（参考 `common/speculative.cpp` 的 draft_mtp 实现）：target 的所有位置必须 output nextn embedding（`llama_set_embeddings_nextn(ctx_tgt, true, false)`）；draft 用 MTP block，验证后按接受数回滚（`llama_memory_seq_rm` 部分回滚 + `n_rs_seq` snapshot）。**这条改动最大**，不是加一个 flag 的事 |
| 采样 | `lib.rs` 的 sampler 链 | common_speculative 用 top-k=10 的 draft 分布 + rejection sampling（有 `result_q`）；PocketAI 现有 sampler 链（penalties→top_p→min_p→temp→dist）要能产出/比对 draft 的候选分布。MVP 可限 greedy（temp 0）或 top-k 1；非贪心按 llama.cpp 的接受概率实现 |
| 设置/UI | `SettingsStore`+`SettingsFragment` | 「投机解码（MTP）」开关（默认关）、`spec_draft_n_max` 2–4（默认 3）；只在选中 MTP 模型且非视觉回合启用；失败自动回退普通路径 |
| 文档/测试 | — | 单测覆盖 nextn 检测（`nextn_predict_layers`）、与 prefix cache 的兼容分支、n_max 边界 |

### 5.2 关键坑与约束

1. **现有 KV prefix cache 与 MTP 的联动**：`state.cached_tokens` 的 prefix 重用逻辑要同步
   ctx_dft 的状态（或 MTP 时简单禁用 prefix cache 恢复）。不处理就会「prompt 对不上」。
2. **Qwen3.5 是 hybrid（3 DeltaNet + 1 full attention）**：验证后只接受 k 个 draft token 时
   必须把线性注意力的 recurrent state 回滚；llama.cpp 用 `n_rs_seq = n_max` 的 snapshot +
   `llama_memory_seq_rm`。不设 n_rs_seq 会状态损坏（PR #20700 的 "hybrid two-phase decode" 就
   是这个问题）。
3. **target batch 的所有 token 都要 output（h_nextn）**：现在 `lib.rs` 只给最后一个 token
   `llama_batch_ext_set_output_logits`（`decode_token_span` 里 `...output...`）；MTP 的
   `process()` 需要每个 prompt position 的 h_nextn（源码里专门有 "need_embd / output flag
   on every prompt position?" 的警告）。这一改可能会增加 prefill 的 logits 存储开销。
4. **后端**：CPU 已验证；Hexagon 的 `htp_kparams_check` 是否支持 `graph_mtp` 的所有算子
   （SET_ROWS、FILL、GET_ROWS 等有 HTP opcode，但 3. 里的 output nextn 设备缓冲
   `llama_set_embeddings_nextn_dev` 未必支持）未知，要真机验证；大概率先 CPU/OpenCL 开，
   HTP 不动（回退原路径）。**不得**破坏现有 HTP 主路径。
5. **多模态/视觉回合**：带 mmproj 的 mtmd 路径不要开 MTP（当前 prompt 含 media marker），
   直接走原路径。
6. **温度/随机性**：在 temp=0 下已验证 deterministic；temp 0.7 也能跑（+34%），但需要
   实现 common_speculative 的接受概率（draft top-k 10 的 q 分布）。MVP 建议先只对
   `temperature <= 0.05` 或 `top_k == 1` 生效。
7. **模型目录变更**：MTP 的 0.8B/2B/9B 版本存在，但本次只实测 4B；新增文件必须有 SHA-256
   与文件大小（要像现有 catalog 一样固定 commit 的 URL）。4B MTP 版比当前 4B 原版大 94MB，
   12GB 设备存储要预检。
8. **不要动模型原文件**：MTP 版是不同 GGUF 文件；只加新条目（或下载入口），不改原目录。

### 5.3 建议实施顺序

1. **P0（已完成）**：本报告，宿主 CPU 实测证明 b13604 的 Qwen3.5-4B MTP 跑通。
2. **P1（1–2 天）**：写一个小的 Android 真机验证 app/测试（或先改 `llama-cli` 交叉编到
   arm64），用 `--spec-type draft-mtp --spec-draft-n-max 3` 在数台设备上验证 CPU / OpenCL /
   Hexagon 三后端和内存；确认 HTP 是否可用。
3. **P2（MVP，3–5 天）**：Rust 桥接 MTP（greedy-only、新目录 4B MTP 变体、设置开关 default
   off、失败回退）；单元测试；改动范围集中在 `ffi.rs`/`lib.rs`/`RemoteModel.kt`/Settings。
4. **P3（1 周）**：非贪心 rejection sampling 支持、n_max 调参、与 prefix cache 全量兼容、
   HTP 调优、A/B 基准面板。
5. **P4**：再考虑 0.8B draft-simple（需单独评估内存和 vocab 兼容；本轮未测）。

## 6. 风险与未验证项

- **未在 Android 真机跑过**（adb 无设备）；本报告全部为 Windows CPU 数字。
- Hexagon / OpenCL 上 `graph_mtp` 的算子支持、内存峰值、是否反而变慢：未知。
- Qwen3.5-0.8B/2B/9B 的 MTP 变体只确认存在，未下载/实测。
- 本次未实测 `draft-simple`（0.8B draft 陪 4B）：仅知需另占约 0.5GB 内存 + 独立上下文，
  且 vocab 兼容性要用 `common_speculative_are_compatible` 检查，优先度低。
- 未测长上下文、思考模式（多段 reasoning）、重复 penalty 的交互。
- 公开的 PR #20700（9B Q4_K_M，RTX 5060 Ti）显示 GPU 上 30→28.1 tok/s（负收益，
  82% 接受率），说明**收益强烈依赖后端**，不能把 CPU 的 +46% 直接套到手机 GPU/NPU 上。

## 7. 参考

- `native/llama/llama.cpp/common/speculative.h` / `common/speculative.cpp`（
  `common_speculative_impl_draft_mtp`，`common_speculative_types_from_gguf`）
- `native/llama/llama.cpp/src/models/qwen35.cpp`（`graph_mtp`）
- `native/prebuilt/llama-b13604/include/llama.h`（nextn API）与 `manifest.json`
- `Qwen/Qwen3.5-4B` `config.json` / `model.safetensors.index.json`
- `unsloth/Qwen3.5-4B-MTP-GGUF`、`ggml-org/Qwen3.5-4B-GGUF` 文件列表
- llama.cpp PR #20700（Qwen3.5 dense MTP，closed）
- 本地实测日志：`%TEMP%\pocketai-spec-research\bench_*.log`

## 8. 本次中间产物清单（可删）

| 路径 | 大小 | 用途 | 建议 |
|---|---:|---|---|
| `%TEMP%\pocketai-spec-research\Qwen3.5-4B-MTP-Q4_K_M.gguf` | 2.70 GB | 实测用 MTP 模型 | **可删**（一次性研究用，重下约 2 分钟） |
| `%TEMP%\pocketai-spec-research\llama-win-cpu\` | 69 MB | 解压的 llama-cli b13604 Windows CPU 构建 | **可删**（可重新下载） |
| `%TEMP%\pocketai-spec-research\llama-b13604-bin-win-cpu-x64.zip` | 26.5 MB | 同上压缩包 | **可删** |
| `%TEMP%\pocketai-spec-research\bench_*.log`、`*_v.log` | <2 MB | 实测日志（复现用） | **可留**（证据）/ 也可删 |
| `%TEMP%\pocketai-spec-research\*.py`、`*.json`、`*.md` | <1 MB | 探针与分析脚本、config/index | **可留** |
| `docs/speculative-decoding-mtp-feasibility.md` | — | 本报告（仓库文档） | **必留** |

## 9. 后续实测

- Huihui-Qwen3.5-4B-abliterated 拼接原版 MTP 头后的实测见 [mtp-abliterated-merge-test.md](mtp-abliterated-merge-test.md)：可跑 draft-mtp，平均 +44%。

