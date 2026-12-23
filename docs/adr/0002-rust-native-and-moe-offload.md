# ADR 0002：Rust 原生层与 MobiInfer 风格 MoE 端侧推理

- 状态：已采纳（进行中）
- 日期：2026-12-22
- 关联：[architecture.md](../architecture.md)

## 背景

PocketMoE v0.1 的自有原生化代码只有 JNI 桥（`native/llama/src/pocketmoe_llama.cpp`），
推理内核使用固定的 llama.cpp 子模块（`native/llama/llama.cpp`，commit 见
`native/llama/LLAMA_PIN.json`）。下一步要模仿 MobiInfer-Android 的端侧大 MoE 思路：

1. MoE 专家权重放闪存，按需流式加载，仅常驻少量专家；
2. 专家预取调度（跨层预测下一层将用到的专家，提前加载）；
3. 投机采样（草稿模型块并行）；
4. 弹性专家缓存（响应 Android 内存压力收缩/扩容）；
5. 面向 Hexagon NPU 的专家打包与 tiled 布局。

## 决策

### 1. 自有原生代码全部用 Rust

- `pocketmoe_llama`：JNI 桥（原 `pocketmoe_llama.cpp`）改写为纯 Rust cdylib，导出相同
  JNI 符号，Kotlin 侧 `LlamaJni` 与 `RuntimePort` 不改接口。
- 新增的 MoE 打包器、专家缓存、预取调度、投机解码编排等自有组件全部用 Rust 实现。
- **llama.cpp 本身保留为上游 C/C++ 依赖**，Rust 通过 C ABI（`llama.h`）调用。不全面重写
  llama.cpp：Hexagon/HTP 内核、ggml 调度与量化算子都在其中，重写会丢掉已跑通的 NPU
  路径。若将来要替换为纯 Rust 推理后端（candle 等），属于另一项独立决策。

### 2. Rust 桥的构建约束

- crate：`native/rust/pocketmoe_llama/`，`crate-type = ["cdylib"]`，目标
  `aarch64-linux-android`（minSdk 31）。
- **零第三方 crate**（手写 JNI 函数表与 `llama.h` FFI）。原因：当前构建机没有 MSVC
  链接器，任何 proc-macro / build.rs 依赖都需要宿主链接；零依赖可只用
  `cargo build --target aarch64-linux-android` + NDK clang 交叉链接。
- 链接 `libllama.so`：
  - `cpu` flavor 链 CMake 构建出的 llama.cpp 库；
  - `npu` flavor 链 `native/prebuilt/llama-b13604/lib`。
- 构建脚本：`scripts/build-rust-native.py`（只产出并暂存 `libpocketmoe_llama.so`，不打包 APK）。

### 3. 分阶段实现（每阶段可单独验收）

| 阶段 | 内容 | 验收 |
|---|---|---|
| R0 | Rust JNI 桥替换 C++ 桥 | `cargo check` 通过、产物导出全部 JNI 符号、ELF 的 DT_NEEDED 含 `libllama.so`；真机 instrumentation 测试通过 |
| R1 | GGUF MoE 专家打包工具（Rust CLI）：识别 `ffn_*_exps` 等专家张量，按层/专家重排连续块，输出 pack 文件 + manifest + 校验和，页对齐 | 对合成小 GGUF 与真实 MoE GGUF 打包后逐字节校验；清单可复现 |
| R2 | 专家缓存与预取（Rust）：槽位池、LRU/CRF 淘汰、后台异步预取、字节统计与内存压力弹性收缩；先走 CPU/GPU 路径 | 单元测试（在 ARM 设备上跑）；同一个 prompt 输出与基线逐 token 一致；命中率/读盘统计可导出 |
| R3 | 投机解码接入：利用 llama.cpp 已有的 DFlash/DFlash2/DSpark 与 lazy 加载/MoE cache 能力做编排 | 与贪心基线输出一致，记录接受率与加速比 |
| R4 | HTP tiled 专家包与 NPU 流式预取 | 需要 Qualcomm Hexagon 工具链与真机；暂作为后续里程碑 |

### 4. 利用 llama.cpp 已有的相关能力

固定版本的 llama.cpp 头文件里已经出现与本项目目标重合的接口，R0/R2/R3 应优先复用：

- `llama_lazy_mode`（`LLAMA_LAZY_MODE_ON`：按需读取被标记张量的行，需 mmap）；
- `llama_context_params.moe_cache_size` / `moe_cache_cpu_share`（实验性 MoE 设备缓存）；
- `llama-moe-cache.cpp`（基于频次/新近度的专家槽位淘汰实现）；
- `enum llama_dflash_variant`（DFlash / DFlash2 / DSpark 草稿模型）。

因此 R2/R3 的工作重点不是从零写内核，而是：Rust 侧打包/预取/内存治理，以及通过
llama.cpp 扩展点（或小范围补丁）把预取时机与缓存控制暴露出来。

## 状态与遗留风险

- **ABI 版本差（已消除）**：b13604 预编译包与 pinned 子模块的 `include/llama.h`
  SHA-256 一致（`159CBE46...E457`），clang 布局探针对两者输出的
  `llama_model_params`(80)/`llama_context_params`(184) 等布局相同；C++ 源码级 ABI 风险不再存在。
- **R0 构建链路（已验证）**：Gradle 任务 `buildRustNativeCpuDebug` /
  `buildRustNativeNpuDebug`、`mergeCpuDebugJniLibFolders`、`mergeCpuDebugNativeLibs`
  通过，合并目录中的 `libpocketmoe_llama.so` 为 Rust 产物；Rust 工具链通过
  `CARGO_HOME` / `RUSTUP_HOME`（或 `POCKETMOE_RUST_HOME`）环境变量指定。
- **HTP 工具链**：R4 的 tiled 布局转换与 HTP 流式加载依赖 Qualcomm 工具链/许可，
  目前环境没有，先不承诺。
- **设备**：真机（Redmi K100 Pro Max）已从 adb 掉线；R0 的真机回归（instrumentation）
  与 APK 打包待用户确认/设备恢复后进行。

## 被否决的方案

- 继续在 `pocketmoe_llama.cpp` 上叠加 C++ 实现：与用户要求（Rust 重写）不符。
- 用 `jni`/`jni-sys` crate：引入 proc-macro/宿主构建依赖，当前工具链无法链接宿主产物。
- 全面用 Rust 重写 llama.cpp：成本与风险极高且丢失 Hexagon 后端，不在本次范围。
