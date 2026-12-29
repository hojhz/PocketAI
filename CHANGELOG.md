# 更新日志

## v0.1.9 — 开发预览（知渊 ZHIYUAN 远程知识库适配）

- 新增「知渊 ZHIYUAN」远程知识库平台（`RemoteProvider.ZHIYUAN`）：地址填服务根地址（如 `http://192.168.5.2:18760`，粘贴完整 `/api/search`、`/api/kbs` 会自动归一化）；检索走 `POST {base}/api/search`，请求体 `{kb_id, query, top_k}`，解析 `results[].{chunk_id, doc_title, seq, content, score}`；远程知识库填 id 或名称/留空均可，名称经 `GET {base}/api/kbs` 解析为 `kb_id` 并按 baseUrl+输入缓存（默认 `kb_default` 可跳过列表请求）；未找到名称时列出可用知识库
- 修复知渊等自建知识库绑定时报 `HTTP 405: 该接口不支持 POST 方法`：通用 HTTP JSON 仍按完整 POST 地址发送（遇到 405 会在错误信息里提示改用「知渊 ZHIYUAN」并填服务根地址）；通用解析补充 `doc_title` 标题与 `seq` 块号
- 连接弹窗/文档补充知渊地址与知识库填写说明；新增知渊协议与客户端解析单测
- 新增 `design/pocketai-app/`：10 个 App 页面 + 索引的可编辑 HTML 原型（对齐当前配色与页面结构），供设计工作台预览与调整
- 版本号升级：`versionName 0.1.9`、`versionCode 10`；已安装 0.1.7/0.1.8 的用户会通过内置在线更新收到 0.1.9 弹窗

## v0.1.8 — 开发预览（KV Cache 量化、前缀缓存与上下文压缩）

- 可配置 KV Cache 量化：设置 → 缓存与上下文的 `KV Cache 量化` 可选「自动（CPU Q8_0 / 其它 F16，保持原有默认）」「F16（关闭）」「Q8_0」「Q4_0」；显式量化模式对所有后端尝试启用 Flash Attention + `offload_kqv`，初始化失败自动回退 F16/AUTO 一次，实际生效类型用于缓存键。下次加载模型生效
- 前缀缓存：设置 → 缓存与上下文新增「启用前缀缓存」开关（默认开），关闭后禁用内存前缀复用与磁盘 prompt cache 读写；prompt cache 文件名加入实际 KV 类型（`-b{backend}-c{n_ctx}-k{kv_type}`），切换 KV 量化模式/上下文/后端不会误命中旧缓存；旧的无 `-k` 缓存自然失效。MTP 开启时仍保持原有禁用前缀缓存的逻辑
- 上下文压缩：设置 → 缓存与上下文新增「启用上下文压缩」开关（默认开）；对话超预算时把被挤掉的较早完整轮次压缩成确定性的提取式摘要（每条角色标签 + 截断摘录、优先最近要点、注明省略条数），用当前模型 tokenizer 验证预算后插到保留历史之前；放不下时回退为原来的直接折叠；摘要不写回会话存储，原始消息仍完整保留。状态提示由“已折叠”变为“已压缩 N 条较早消息为摘要（M 字）”
- JNI `nativeLoadModel` 追加 `kvCacheMode: Int` 与 `prefixCacheEnabled: Boolean`；`LoadConfig`、`ChatViewModel`、`BenchmarkRunner` 与设置存储/备份恢复同步；新增 `KvCacheMode`、`ContextCompressor` 及单测
- 版本号升级：`versionName 0.1.8`、`versionCode 9`；已安装 0.1.7 的用户打开应用会检查到本版本并弹窗提示更新（0.1.6 及更早版本需手动安装 0.1.7+）

## v0.1.7 — 开发预览（应用内在线更新）

- 启动检查更新：冷启动时异步请求 GitHub `hojhz/PocketAI` 最新 Release；仅当正式版本号严格大于本机 `VERSION_NAME`（忽略 draft/pre-release）时弹窗，显示当前版本→新版本、更新说明与安装包大小；离线、限流或无更新时静默
- 下载与安装：弹窗内点击「下载并安装」→ 未授予“安装未知应用”时跳转系统授权页，返回已授权后自动继续 → 显示进度条与已下载/总大小，可取消下载 → 流式写入缓存并同时计算 SHA-256（优先 GitHub 资产 digest，缺失时读取 `SHA256SUMS.txt`）→ 校验大小与摘要通过后用 FileProvider 交给系统安装器；失败可在弹窗内重试
- 安全：仅接受 GitHub HTTPS 域名的 APK 资产与 200 MB 上限；校验值缺失/不匹配、大小异常、HTTP 错误均拒绝安装；不静默安装
- Manifest 新增 `REQUEST_INSTALL_PACKAGES`；FileProvider 新增 `cacheDir/updates/` 共享路径
- 版本号升级：`versionName 0.1.7`、`versionCode 8`；在线更新从本版起生效（0.1.6 及更早版本没有检查逻辑，需手动安装 0.1.7）；后续发布更高版本（如 0.1.8）时，0.1.7 用户打开应用会收到更新弹窗

## v0.1.6 — 开发预览（远程知识库、检索调优与提示词型 Skill 导入）

- 远程知识库绑定：知识库页可绑定 Dify / FastGPT / RAGFlow / 通用 HTTP JSON 远程知识库，每个本地库支持多个远程源；支持新增/编辑/删除服务、测试连接、启用/停用、解绑；绑定前先用真实检索请求验证；API Key 仅存本机（AndroidKeyStore AES/GCM 加密，不进入备份），备份包含连接/绑定配置与调优参数
- 统一检索：自动检索与 `knowledge_search` 工具统一走 `UnifiedKnowledgeRetriever`，本地与远程源并行召回；单源独立超时/失败降级不影响其它源；加权 RRF 融合 + 重复内容合并 + MMR 多样性重排；LRU+TTL 查询缓存（本地库/绑定/调优变更自动失效）
- 检索调优与测试：知识库详情页新增「检索测试」（逐源命中/耗时/失败原因/融合 Top 结果）与「检索调优」面板（Top K、候选倍数、最低相关性、词频饱和、短语/文档名/长度权重、RRF 常数、本地/远程权重、MMR λ、缓存 TTL、查询改写/多样性开关）；预置默认值来自离线评测：19 条标注查询上 Recall@3 由基线饱和值 1.0 保持不变，全量 MRR `0.9242 → 0.9773`、nDCG@3 `0.9387 → 0.9782`（192 组网格最优与默认一致）
- 检索召回优化：原查询 + 边界改写查询分别做 FTS（bm25 优先，缺失回退）与 LIKE 补全；评分改为覆盖率 + 词频饱和 + 短语命中奖励 + 文档名覆盖奖励 + 长度惩罚
- 网络：新增 `network_security_config.xml` 允许用户显式配置的 `http://` 局域网远程知识库端点（修复 `Cleartext HTTP traffic to <host> not permitted`）；HTTPS 仍走正常 TLS 校验；文档与连接弹窗提示 HTTP 为明文传输、建议仅在可信局域网使用
- 预设助手：顶部「＋ 新建预设」旁新增「导入预设」按钮，支持导入别人做好的提示词型 Skill：`SKILL.md` / `.md` / `.markdown` / `.txt`（可选 YAML frontmatter：`name`、`description`、`temperature`、`max_tokens`、`default_tools` 等）或包含 `SKILL.md` 的 `.zip`（可一次导入多个，无 `SKILL.md` 且仅一个文本文件时回退）；同名自动追加序号、不覆盖已有预设；仅导入提示词与推荐参数，不执行脚本、不读取 references；超过 4000 字拒绝导入并提示
- 版本号升级：`versionName 0.1.6`、`versionCode 7`

## v0.1.5 — 开发预览（MTP 草稿长度可调与自动回退）

- MTP 草稿长度可在设置页调整：「每轮草拟 token 数」可选 1 / 2 / 3（默认 3，设置键 `mtp_draft_max`，随备份导出/恢复），下次加载模型生效。手机上开启 MTP 反而更慢时可先尝试 1 或 2
- 自动回退：最近 16 个草稿回合平均每轮接受的草稿 token 少于 1 个时暂停草拟，改用单步普通解码 64 步后再试探一轮；试探轮一个草稿都未被接受则再次暂停。上下文较满或手机端每轮草稿开销较高时，速度不再长期低于关闭 MTP
- 设置页 MTP 卡片新增统计：草稿回合数、草拟/接受的 token 数、接受率、平均每轮接受数、是否处于自动回退（进入或回到设置页时刷新）
- 基准报告 notes 标注当前草稿长度
- 版本号升级：`versionName 0.1.5`、`versionCode 6`

## v0.1.4 — 开发预览（基准测试接入 MTP）

- 修复基准测试不经过 MTP：`BenchmarkRunner` 的 `LoadConfig` 增加 `mtpEnabled = settings.mtpEnabled`（与聊天同一开关），
  基准报告 notes 增加「MTP 投机解码：已开启/未开启」标注；`temperature=0f` 的 greedy 基准在 MTP 模型下可反映加速
- 版本号升级：`versionName 0.1.4`、`versionCode 5`

## v0.1.3 — 开发预览（MTP 修复）

- 修复 MTP 开启后发送消息报 `MTP draft process failed with code -1`：`mtp_draft` 结束后未清除草稿上下文已写入的 KV，`mtp_after_target_decode` 在同一位置重复解码时 llama_process 返回 -1（decode: failed to initialize batch）。现在 mtp_draft 成功后对 ctx_dft 调 `llama_memory_seq_rm(..., base_pos, -1)` 再进入验证（与 llama.cpp common_speculative 的 seq_rm 一致）
- 版本号升级：`versionName 0.1.3`、`versionCode 4`

## v0.1.2 — 开发预览（MTP 投机解码）

- 新增 MTP 投机解码（实验）：设置页「投机解码」新增「启用 MTP 投机解码」开关（默认关闭，`mtp_enabled`，随备份导出/恢复）；开启后文本对话加载模型时创建 `LLAMA_CONTEXT_TYPE_MTP` 草稿上下文，用模型自带 MTP 头一次草拟最多 3 个 token（`MTP_DRAFT_N_MAX=3`），再由主模型单批验证并接受；模型无 nextn 层或视觉回合自动走普通解码
- Rust 桥接入：新增 MTP 辅助状态与 `llama_set_embeddings_nextn` / `llama_get_embeddings_nextn_ith` / `llama_batch_ext_set_embd_state` 等 FFI；`load_mtp=true`；target context `n_rs_seq=3`（Qwen3.5 hybrid 的 recurrent state 回滚）；prompt 预填逐段喂 h_nextn；MTP 时禁用 KV prefix cache 复用（回退普通路径）
- 模型目录：新增「MTP 模型」分区与 `Qwen3.5-4B MTP Q4_K_M`（unsloth MTP GGUF，2.83GB，SHA-256 3874209…8630，含 mmproj-F16）目录项；用户已拼好的 Huihui-Qwen3.5-4B-abliterated MTP 文件可走 SAF 导入使用
- 版本号升级：`versionName 0.1.2`、`versionCode 3`

## v0.1.1 — 开发预览（未发布）

- 预设助手 / 提示词模板：内置 7 个预设（通用助手、翻译、总结/提炼、润色、代码解释、学习辅导、文档问答），支持新建、编辑、复制、删除；字段校验（名称、提示词长度、temperature/maxTokens 范围）；按会话应用系统提示词与推荐参数（只影响后续轮次，不重写历史）；删除在用的自定义预设自动回落到通用助手；设置页新增「预设助手」管理入口
- 本地知识库 / RAG：导入 TXT / Markdown / DOCX / HTML 与粘贴文本；本机分段切块（约 700 字符/块、80 字符重叠）写入 SQLite，FTS4 中文 bigram 关键词检索 Top 3–5 块并注入提问；回答下方显示引用来源卡片；上下文预算不足时优先折叠历史并明确提示，不静默截断引用；知识库/文档可删除、重建索引，删除时同步清理原文副本与索引；对话顶部可选择启用知识库；PDF 与 embedding 模型首版不支持
- 工具调用 / 快捷技能：受控 JSON 协议 `{"tool":"...","arguments":{...}}`，支持计算器（安全递归下降解析，四则/括号/百分比/大数，不执行任意代码）、日期时间（本机时区）、联网搜索（沿用现有 WebSearchClient，需设置中开启，默认关闭）、知识库检索；每轮最多 3 次工具调用，超限要求模型直接回答；设置页各工具独立开关；输入框上方新增快捷按钮；聊天中显示可折叠工具卡片（工具名、参数摘要、结果/错误）
- 对话体验完善：消息复制、重新生成上一条助手回复、编辑用户消息后从该点重发（确认将删除后续消息；取消/失败恢复原消息与草稿）；代码块复制按钮、长消息折叠、引用来源卡片；会话重命名、置顶、导出为 Markdown / JSON（长按会话打开更多操作）；多图输入（12GB 档 2 张、16GB+ 档 4 张、小内存 1 张，超限提示）与相机拍照（FileProvider，无新增权限）；原生 Rust 桥新增多图视觉输入（每张图对应一个 media marker）
- 备份与恢复：ZIP + 版本化 `manifest.json`（条目 SHA-256 与大小、schemaVersion、appVersion、创建时间、选项）；包含设置、会话与当前会话选择、预设助手、知识库数据库与原文副本（可选）、对话附件（可选）；不包含 GGUF/语音模型权重、语音参考 WAV、日志、APK、签名材料；导出/导入走 SAF 并支持进度与取消；导入前安全校验（路径穿越、条目数、单条目与总解压大小上限、可执行扩展名、校验和），展示预览并选择合并/替换；恢复前自动创建本机回滚备份，失败自动回滚；设置页新增「备份与恢复」入口
- 数据与导航：Conversation 增加 `pinned`、`presetId`、`knowledgeBaseId`，ChatMessage 增加 `citations` 与工具卡片字段（向后兼容旧 JSON）；SettingsStore 增加工具开关与备份导出/导入；MainActivity 增加知识库、预设、备份二级页面
- 版本号升级：`versionName 0.1.1`、`versionCode 2`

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
