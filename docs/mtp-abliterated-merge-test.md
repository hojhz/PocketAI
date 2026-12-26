# Huihui-Qwen3.5-4B-abliterated 拼接 MTP 头实测

日期：2026-12-25  
关联：[投机解码与 MTP 可行性研究](speculative-decoding-mtp-feasibility.md)

## 结论

- 原版 `Huihui-Qwen3.5-4B-abliterated`（mradermacher GGUF Q4_K_M）没有 MTP 张量（block_count 32，426 张量，无 nextn）。
- 已把原版 `Qwen3.5-4B-MTP-GGUF` 的 `blk.32.*` 整块 15 个张量拼回 Huihui 的 Q4_K_M GGUF，并改
  `qwen35.block_count=33`、加 `qwen35.nextn_predict_layers=1`，得到：
  `Huihui-Qwen3.5-4B-abliterated-MTP-Q4_K_M.gguf`（2,788,710,720 B，SHA-256
  `3a6e1caa15ebcc8dc084a516890c797813759effc5bfe6643653ef65037b214b`）。
- **能跑 `draft-mtp`，收益与未 abliterated 的 Qwen3.5-4B MTP 版接近**：三题中位
  12.1→17.9 / 12.2→14.7 / 12.3→19.9 tok/s，平均约 **+44%**（多轮有波动，逐题 +21%～+62%）。
  接受率 68–86%（首位置）、平均接受长度 2.3–3.0。
- 最优点仍是 `--spec-draft-n-max 3`。
- 测试是 Windows CPU（Ryzen 5 5600, llama-cli b13604）；Android 真机未测（adb 无设备），
  PocketAI 0.1.1 尚未实现 MTP 开关/加载路径（见可行性报告 §5）。

## 拼接方法（已实际执行）

1. 下载 `mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF` 的
   `Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf`（2,707,514,688 B）。
2. 复用上一轮已下载的 `unsloth/Qwen3.5-4B-MTP-GGUF/Qwen3.5-4B-Q4_K_M.gguf`（2,834,975,040 B，
   block_count 33，`nextn_predict_layers=1`）的 `blk.32.*`（15 个张量：`blk.32.attn_{k,k_norm,norm,output,q,q_norm,v}`、
   `blk.32.ffn_{down,gate,up}`、`blk.32.nextn.{eh_proj,enorm,hnorm,shared_head_norm}`、
   `blk.32.post_attention_norm`）。
3. gguf-py（`native/llama/llama.cpp/gguf-py`）读两个 GGUF：复制 Huihui 全部 426 张量与全部
   metadata（`qwen35.block_count` 从 32 改 33），追加 15 个 `blk.32.*` 张量，新增
   `qwen35.nextn_predict_layers=1`，写出合并文件。
   （脚本：`%TEMP%\pocketai-spec-research\merge_mtp.py`）
4. 合并后：441 张量，block_count 33，nextn_predict_layers 1。`llama-cli` 可正常加载并自动
   进入 `draft-mtp`（日志：`common_speculative_init_result: creating MTP draft context
   against the target model`、`adding speculative implementation 'draft-mtp'`）。
5. 未改 Huihui 主模型权重；只追加 MTP block（来自原版 Qwen3.5-4B MTP 模型，非 abliterated
   对应层），所以 MTP 头是在原版 hidden 上训练的，接受率可能略降——实测结果见下。

## 实测结果（Windows CPU，llama-cli b13604, -c 2048 -t 6 --temp 0 --top-k 1 --seed 42 -n 128）

### 三题 baseline vs MTP n=3（多次运行取中位）

| Prompt | baseline tok/s | MTP tok/s | 加速 | #gen/#acc drafts | #gen/#acc tokens | mean acc len | acc rate/pos |
|---|---:|---:|---:|---:|---:|---:|---|
| 写一个 Python 快速排序函数，包含注释 | 12.1 | 17.9 | +48% | 43 / 34 | 129 / 83 | 2.93 | .791/.721/.419 |
| 请用三句话解释什么是量子纠缠 | 12.2 | 14.7 | +21% | 54 / 37 | 161 / 72 | 2.33 | .685/.407/.241 |
| 用 Python 写一个质数判断函数并给出 100 以内质数 | 12.3 | 19.9 | +62% | 42 / 36 | 126 / 85 | 3.02 | .857/.667/.500 |

平均约 **+44%**。机器负载有波动（同一配置的 baseline 在 10.7–13.4 之间跳），上表取多轮中位；
逐次配对加速 1.32–1.64× 左右。

### n_max 扫描（代码题，两轮）

| n_max | tok/s（两轮） | 备注 |
|---:|---|---|
| baseline | 13.2 / 13.4 | |
| 1 | 15.7 / 16.6 | mean acc len 1.76 |
| 2 | 17.0 / 16.1 | mean acc len 2.23 |
| **3** | **19.2 / 19.6** | **最优**，mean 2.93 |
| 4 | 16.8 / 14.1 | mean 3.43 |
| 5 | 14.1 | 一轮，退化 |

与未 abliterated MTP 版（13.8→18.9–22.5）幅度一致：**原文的 abliterated 主模型 + 原版
MTP 头可用**，接受率 79.1%/68.5%/85.7%（首位置）接近原版（72–92%）。

## 中间产物（本轮的，可删）

| 路径 | 大小 | 说明 | 建议 |
|---|---:|---|---|
| `%TEMP%\pocketai-spec-research\Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf` | 2.71 GB | 原始 Huihui GGUF | 可删（`hf-mirror` 可重下） |
| `%TEMP%\pocketai-spec-research\Huihui-Qwen3.5-4B-abliterated-MTP-Q4_K_M.gguf` | 2.79 GB | 拼好的 MTP 版（**交付物**） | **必留**（要拷到手机/试装时用） |
| `%TEMP%\pocketai-spec-research\merge_mtp.py` | 3 KB | 拼接脚本 | 可留（复现） |
| `%TEMP%\pocketai-spec-research\hbench_*.log` | <2 MB | 本轮实测日志 | 可留 |
| `%TEMP%\pocketai-spec-research\bench_huihui*.py` | 3 KB | 本轮 benchmark 脚本 | 可留 |
| `%TEMP%\pocketai-spec-research\Qwen3.5-4B-MTP-Q4_K_M.gguf` | 2.83 GB | 上一轮的原版 MTP 模型 | 可删（拼好后不再需要；可重下） |
| `%TEMP%\pocketai-spec-research\llama-win-cpu\` + zip | 69 + 26.5 MB | llama-cli b13604 Windows 构建 | 可留（实测工具） |
