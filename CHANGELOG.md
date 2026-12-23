# 更新日志

## v0.1.0 — 开发预览（未发布）

- 建立 Android 工程骨架：单 Activity + 浅色五页底部导航（对话 / 模型 / 设备 / 基准 / 设置）
- 对话页内的 ZipVoice 声音设置、逐条朗读与回复自动语音；12GB 单引擎串行切换
- 单文件统一包：Hexagon NPU + Adreno OpenCL + CPU 自动回退，使用 `assembleUnifiedDebug` 生成
- 修复对话页 AI 长回复竖排、输入法遮挡输入区；设备页改以实际运行时后端显示 HTP0 状态
- `RuntimePort` 抽象与 llama.cpp JNI 适配层（`native/llama`）
- 设备检测：内存、存储、CPU/ABI、GPU、Android 版本、热状态与电量
- 12GB 安全预设：默认 4096 上下文、单并发、后台释放推理会话
- SAF 导入 GGUF、SHA-256 校验、GGUF 头解析与模型元数据登记
- 应用内在线下载 GGUF：内置 Qwen3.5 0.8B/4B/9B 目录、自定义 HTTPS 直链、可选 hf-mirror.com 镜像、断点续传、进度/速度/取消、存储预检与 SHA-256 校验（Manifest 增加 INTERNET 权限）
- 在线模型区域新增 ZipVoice-Distill FP32 声音模型下载：双文件校验、tar.bz2 安全解压、自动登记与断点续传
- 对话页附件：`＋` 选择 txt/md/json/csv/代码文件或 `.docx`，提取文本后随消息送入本地模型；附件仅在本机处理
- 图片直接看图：对话页添加图片后通过所选 Qwen3.5 的视觉投影（mmproj）与 libmtmd 多模态入口直接送入对话模型；移除 PaddleOCR-VL OCR 模型与相关下载/推理代码
- 模型下载源改为默认优先 ModelScope（国内镜像）→ hf-mirror → 原站，GitHub 文件优先 gh-proxy；可在模型页关闭镜像优先
- Qwen3.5 模型下载同时拉取并校验 `mmproj-F16` 视觉投影，登记到模型元数据；每张卡片新增「无限制（Abliterated）」开关，可切换 Huihui-Qwen3.5 无限制 GGUF 变体及其视觉投影
- 设备页资源档位可选择（自动 / 低内存 / 8GB / 12GB / 16GB），并作用于上下文、线程与模型预算
- 对话页顶部模型与语音卡片紧凑化；新增侧边会话栏（搜索、日期分组、新对话、切换、长按删除）与多会话本地存储
- ZipVoice 声音模型下载改为多源测速 + 分段并行下载（最多 6 连接、分段续传，Range 不支持时回退单流）
- 推理引擎优化：文本对话跨轮复用 KV 前缀（只 prefill 新增后缀）、流式 Markdown 渲染每 80ms 节流、后端 batch/ubatch 分档、CPU 启用 Q8_0 KV cache + flash attention（失败回退 F16/AUTO）
- 推理引擎第二批优化：Prompt KV 缓存按模型/后端/上下文落盘并在重启后恢复、AUTO 后端运行失败自动降级重试、发送前 token 预算折叠旧历史、单次预分配 tokenize、后台 20 秒延迟释放模型、图片轮次结束释放 mmproj、内存压力自动释放会话/收缩上下文、采样加入 repeat penalty 与 min-p
- 推理引擎第三批优化：按会话的 KV 缓存与 3 份/96MB 上限清理、增量 prompt tokenize、图片解码内存缓存与 mmproj GPU 尝试回退、设置页可调 Repeat penalty/Min-P/停止串、内存压力解除后上下文逐步恢复、进入对话页异步预热模型、空闲切换会话保留已加载模型
- 代码质量优化：会话存储原子写入/损坏备份/异步 IO、InferenceSessionManager 抽取、GenerationConfig/ChatBudget 纯逻辑与测试、Markdown 线性渲染与 60 条消息窗口、共享 DownloadHttp 工具、Rust pure 模块与单测、推理日志指标
- ChatFragment 拆分出 ChatViewModel（AndroidViewModel + SharedFlow 事件）、会话/模型生命周期/生成/上下文预算/后端 fallback 全部迁入；字符串资源化清零 SetTextI18n（Lint 94→3 warning）
- 免 Key 联网搜索（默认关闭，设置内手动开启）：Bing CN / DuckDuckGo / 百度公开页搜索 + 前两条结果正文提取，结果带编号/来源注入当前 prompt，失败自动退回本地回答
- 修复真机 ANR/闪退：会话切换/新建/删除/清空的存储操作全部移出主线程；禁用进入对话页自动预热模型（Hexagon 加载会分配数 GB DSP buffer 触发 HyperOS UMMS 杀进程）
- 流式输出、停止生成、轻量 Markdown 渲染、会话持久化与清空
- 内置基准与 JSON 报告导出；实时解码速度、内存压力、温度与电量状态
- 推理完全本地、无账号、无遥测、无模型捆绑；仅用户主动下载模型时使用 INTERNET
