# KV Cache 量化、前缀缓存与上下文压缩

> 状态：已实现并随 PocketAI `0.1.8`（`versionCode 9`）发布（2026-12-29）。

设置入口：**设置 → 缓存与上下文**（KV · PREFIX · COMPRESS）。三项设置都会自动保存并随备份导出/恢复。

## 1. KV Cache 量化

**设置项**：`kv_cache_mode`（`SettingsStore.kvCacheMode`）→ `LoadConfig.kvCacheMode` → JNI `nativeLoadModel(..., kvCacheMode: Int, prefixCacheEnabled: Boolean)`。

| 模式 | 存储值 | 原生 code | 行为 |
|---|---|---|---|
| 自动（默认） | `auto` | 0 | 保持原有行为：CPU 用 Q8_0 + Flash Attention；Hexagon / OpenCL 保持 F16 / 默认 Flash Attention |
| F16（关闭量化） | `f16` | 1 | 所有后端显式使用 F16（默认 flash_attn/offload 行为） |
| Q8_0 | `q8_0` | 2 | 所有后端尝试 `type_k = type_v = Q8_0`，启用 Flash Attention、`offload_kqv = true` |
| Q4_0 | `q4_0` | 3 | 所有后端尝试 `type_k = type_v = Q4_0`，启用 Flash Attention、`offload_kqv = true` |

- 量化只作用于 KV Cache（`context_params.type_k/type_v`），不改变模型权重；约比 F16 节省一半（Q8_0）或约四分之三（Q4_0）的 KV 内存/显存，精度损失随量化位宽增加。
- **回退**：量化模式调用 `llama_init_from_model` 返回 null 时，原生层自动回退重试一次 F16 + `FLASH_ATTN_TYPE_AUTO`；记录**实际生效类型**用于缓存键。F16/自动非 CPU 不触发此重试。
- 量化 V cache 需要 Flash Attention（llama.cpp 约束），量化路径自动开启。
- 仅下次加载模型生效；MTP 草稿上下文沿用回退后的 `context_params`。
- 已知限制：Hexagon/OpenCL 对量化 KV（尤其 Q4_0 V cache）的内核支持取决于固定版本 llama.cpp/后端实现。当前只在初始化失败时回退；若初始化成功但后续 decode 报错，不会在运行中自动降级回 F16。默认 `auto` 在这些后端保持 F16，不受影响；想尝鲜可手动选择 Q8_0/Q4_0，异常时切回 F16 或自动并重新加载。

原生实现位置：`native/rust/pocketmoe_llama/src/{pure.rs, lib.rs, ffi.rs}`（`select_kv_type` / `kv_type_is_quantized`、回退逻辑、`cache_kv_type` 状态）。

## 2. 前缀缓存

现有能力（v0.1.1 起已有）与本次增强：

- **同会话内存前缀复用**：`native_start_prompt_impl` 计算新 prompt token 与 `cached_tokens` 的公共前缀，`llama_memory_seq_rm` 裁掉分叉后缀后只 prefill 新后缀，至少重算最后一个 token 以取得新 logits。
- **磁盘 prompt cache**：`NativeLlamaRuntime` 在会话加载后调用 `nativeSetPromptCachePath` 尝试恢复；会话释放时 `nativeSavePromptCache` 保存 KV state + token 序列（`llama_state_seq_save_file`）。磁盘缓存按会话保存在 `cacheDir/runtime-cache/prompt-<modelId>-<conversationId>.bin` 的基础上，再按 **后端 / 上下文长度 / 实际 KV 类型** 派生文件名：
  `{base}-b{backend}-c{n_ctx}-k{kv_type}.bin`（F16=1、Q4_0=2、Q8_0=8）。
- **缓存键隔离**：切换 KV 量化模式或改上下文长度/后端后不会误用旧缓存；旧版不含 `-k` 后缀的缓存文件不再被命中，会按 `PromptCachePolicy` 清理。
- **开关**：`prefix_cache_enabled`（默认开）。关闭后：
  - 原生层内存前缀复用 `common` 强制为 0（每轮全量 prefill）；
  - `nativeSetPromptCachePath` / `nativeSavePromptCache` 返回 false，不读/写磁盘 prompt cache；
  - 图像 prompt 路径也不再删除磁盘缓存文件。
- **MTP 例外**：开启 MTP 投机解码时仍禁用前缀复用与磁盘 prompt cache（现有逻辑，本次未改动）；日志仍输出 `Prompt cache hit/miss`。
- 下次加载模型生效。

## 3. 上下文压缩

现有 `ChatBudget.trimHistory` 超预算时直接丢弃最早完整轮次。新增 `ContextCompressor`（纯 Kotlin，确定性、提取式、不调用模型）：

- **触发条件**：本轮 prompt 实际 token 数（用当前模型的 `countTokens` 计算，包含系统提示词、附件、知识库/搜索上下文等）超过 `promptBudget`。
- **丢弃规则**：与 `ChatBudget.trimHistory` 相同——从最旧开始，首条 USER + 第二条 ASSISTANT 一次丢 2 条，否则丢 1 条；永远保留最后一条 USER。
- **摘要生成**：被丢弃的原始消息（按时间顺序）转为一条合成消息：
  - `role = ChatMessage.USER`（不会成为最后一条 USER，不触发知识库/图片注入），`text` 以 `【较早对话摘要（系统自动压缩）】` 开头；
  - 每条原始消息一行：`用户：` / `助手：` / `工具[名称]：` / `系统：`，空白折叠、每条摘录最多 160 字（超出加 `…`）；TOOL 消息只取截断摘录，不展开完整 toolResult；
  - 优先保留最近被丢弃消息的要点；超出字符预算时省略更早行并注明「已省略更早的 N 条消息」；摘要总长 ≤ `maxSummaryChars`（默认 1200，含前缀）。
- **预算校验**：按多档字符上限（max、5/6、3/4、2/3、1/2、1/3、1/4、1/6、1/8、固定 320/240/160/120/80）从长到短尝试，使用真实 `tokenCount(listOf(summary) + remaining)` 验证 ≤ budget，取第一个通过的；全部放不下时回退为不加摘要的原 trim 结果（绝不比旧行为更差）。
- **不持久化**：摘要只存在于当轮 prompt；`_messages` 与 `ConversationStore` 中的原始消息保持完整，用户界面仍可查看全部历史。每轮重新生成，相同输入/预算结果确定。
- **开关**：`context_compression_enabled`（默认开）。关闭则完全走原有 `ChatBudget.trimHistory`。
- **状态提示**：生成中/上下文提示由“已折叠 N 条较早消息”改为“已压缩 N 条较早消息为摘要（M 字）”；回退时仍显示“已折叠 N 条较早消息”。

实现：`core/chat/ContextCompressor.kt`；集成点：`ui/ChatViewModel.kt` prompt 构建的预算分支。

## 4. 测试与验证

| 项 | 结果 |
|---|---|
| `ContextCompressorTest` | 17 项通过（含 408 组预算/上限不变量属性测试） |
| `KvCacheModeTest` | 2 项通过（设置键映射、原生 code 契约） |
| 全量 `:app:testCpuDebugUnitTest` | **324 项通过，0 失败** |
| `:app:lintCpuDebug` | **0 error / 21 warning**（既有风格硬编码中文 i18n 警告） |
| Rust `cargo check --offline --target aarch64-linux-android` | 通过，0 warning（target 目录 `.tooling/cargo-target/kv-check`） |
| Rust host `cargo test --lib` | 测试代码编译通过，但本机缺 MSVC link.exe/Windows SDK 导入库，链接失败未能执行；Rust 单测需在有 MSVC 的环境或 CI 运行 |

未验证/未执行：Android 真机/模拟器上的 Q8_0/Q4_0（尤其 Hexagon/OpenCL）推理回归、切换 KV 模式后的 prompt cache 命中验证、长对话压缩后的回答质量评估；未打包 APK、未提交。
