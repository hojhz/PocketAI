# 远程知识库绑定与检索调优

> 适用版本：PocketAI 0.1.9（versionCode 10）
> 范围：在现有本地知识库（core/rag：FTS4 + 中文 bigram）上增加远程知识库绑定、
> 统一检索调用与召回率调优。**不做模型权重微调**——本地检索仍是
> 纯 Kotlin/FTS，没有 embedding 或 reranker 模型；“微调”指检索策略、评分权重与融合参数的
> 离线评测与标定（见第 6、7 节）。

## 1. 用起来是什么样

1. 进入「知识库」页，先新建一个本地知识库（它同时是会话里可选的检索入口）。
2. 点进该知识库，第二行操作条：
   - **＋ 绑定远程知识库**：选择已有远程服务或新建服务（Dify / FastGPT / RAGFlow / 通用 HTTP JSON），
     填写远程知识库 ID、显示名称、单源 Top K、相似度阈值、融合权重；“测试并绑定”会先真实发起一次
     `测试` 查询，成功才保存绑定。
   - **检索测试**：输入问题，同时检索本地文档与该库绑定的全部远程源，展示逐源成功/失败、
     命中数、耗时、缓存状态、融合后的 Top 结果与分数、来源片段。
   - **检索调优**：调整 Top K、候选池倍数、最低本地相关性、词频饱和常数、短语/文档名/长度权重、
     RRF 常数、本地/远程权重、MMR λ、缓存 TTL，以及查询改写、多样性重排开关；“恢复默认”回到标定值。
3. 知识库详情页的「远程知识库」区列出绑定：可测试连接、启用/停用、解绑。一个本地库可绑定多个远程源。
4. 首页「远程服务」区管理连接：编辑/删除（删除连接会同时解除其绑定并删除本机 API Key）。
5. 对话页的「知识库：…」选择器不变：选中该本地库即同时启用本地文档与它的远程绑定。
   - 每轮发送时自动检索（需要会话启用了「知识库检索」工具且设置中开启）。
   - 模型主动调用 `knowledge_search` 工具时走同一检索服务；同一查询的温度内命中缓存，不会重复请求远程。
   - 状态栏/上下文提示会显示「知识库引用 N 条，其中远程 M 条」，以及远程源失败原因（截断）。
   - 远程命中引用格式：`《文档名》· 连接名·远程库名（远程）· 第 N 块`；本地命中保持原格式。

## 2. 支持的远程服务与协议

所有请求由 `RemoteKnowledgeClient` 通过 `HttpURLConnection` 发出，JSON 使用 `MiniJson` 解析，
不跟随重定向，响应体上限 1 MiB；包含 `Accept: application/json`、`Content-Type: application/json; charset=utf-8`、
`User-Agent: PocketAI/1.0`，API Key 非空时带 `Authorization: Bearer <key>`。

| 平台 | 服务地址填写 | 实际请求 | 请求要点 | 响应解析 |
|---|---|---|---|---|
| Dify | `https://api.dify.ai/v1`（或自建 `/v1`） | `POST {base}/datasets/{数据集ID}/retrieve` | `query`、`retrieval_model{search_method:"hybrid_search", top_k, score_threshold_enabled, score_threshold, reranking_enable:false}` | `records[].segment.{content,document.name,position}`、`record.score` |
| FastGPT | 服务根地址，如 `https://fastgpt.example.com` | `POST {base}/api/core/dataset/searchTest` | `datasetId`、`text`、`limit`、`similarity`、`searchMode:"mixedRecall"`、`usingReRank:false` | `data.list[]` 的 `a/q/content`、`sourceName`、`score`（数字或 `[{value}]` 数组）；`code != 200` 视为错误 |
| RAGFlow | 服务根地址，如 `http://192.168.1.10:9380` | `POST {base}/api/v1/retrieval` | `question`、`dataset_ids:[id]`、`top_k`、`similarity_threshold`、`vector_similarity_weight:0.3` | `data.chunks[]` 的 `content`、`document_keyword/docnm_kwd/document_name`、`similarity`、`position`；HTTP 200 但 `code != 0` 也视为错误 |
| 知渊 ZHIYUAN | **服务根地址**，如 `http://192.168.5.2:18760`（也可粘贴完整的 `/api/search` 或 `/api/kbs`，会自动归一化） | 检索 `POST {base}/api/search`；解析库名时 `GET {base}/api/kbs` | `{kb_id, query, top_k}`；`kb_id` 可以是知识库 id 或名称（「默认知识库」会按 `/api/kbs` 解析为 `kb_default`），留空默认 `kb_default` | `results[]` 的 `content/snippet`、`doc_title`、`chunk_id`、`seq`、`score` |
| 通用 HTTP JSON | **完整检索地址**（POST） | `POST {base}` | `{query, knowledge_base_id?, top_k, score_threshold}` | 兼容 `results`/`hits`/`chunks` 数组、`data` 数组、`data.{results,hits,chunks,list}`；条目 `content/text/chunk/segment.content/q+a`，标题 `documentName/document_name/docName/document.title/title/document.name/sourceName/doc_title`，分数 `score/similarity/relevance/confidence`，块号兼容 `seq` |

通用 HTTP JSON 最小契约示例：

```http
POST https://kb.example.com/search
Authorization: Bearer <API_KEY>
Content-Type: application/json

{"query":"如何绑定远程知识库","knowledge_base_id":"docs","top_k":6,"score_threshold":0.2}
```

```json
{
  "results": [
    {"id":"chunk-1","content":"……片段正文……","documentName":"部署手册.md","score":0.82,"chunkIndex":2}
  ]
}
```

分数归一化：0..1 透传；1..100 视作百分制除以 100；其余夹到 0..1；缺失为 `null`（不按阈值过滤）。
远程命中只保存引用所需字段（远程 ID、文档名、块号、文本、分数），不把远程全文落盘；绑定本身只保存
连接/库 ID 与检索参数。

### 知渊 ZHIYUAN 对接说明

- 知渊服务默认部署在路由器 `http://<路由器IP>:18760`（如 `http://192.168.5.2:18760`）；**连接平台必须选「知渊 ZHIYUAN」**，地址填服务根地址，不要用「通用 HTTP JSON」填根地址或 `/api/kbs` 之类的 GET 接口。
- 检索接口：`POST /api/search`，请求 JSON `{"kb_id":"kb_default","query":"问题","top_k":6}`，响应 `{"query":...,"took_ms":...,"results":[{"chunk_id":7,"doc_title":"部署手册","seq":2,"content":"...","score":0.73}]}`。
- 知识库列表：`GET /api/kbs` 返回 `{"items":[{"id":"kb_default","name":"默认知识库",...}]}`。用户在「远程知识库 ID」里填名称（如「默认知识库」）或留空时，客户端先调用该接口解析出真实 `kb_id`（按 baseUrl+输入缓存），再请求 `/api/search`；填 `kb_default` 可跳过列表请求。未找到名称时错误信息会列出可用知识库。
- 知渊 `/api/search` 的 `score_threshold` 不在请求体中；绑定里的「远程相似度阈值」仍会在客户端按返回的 `score` 过滤（默认 0.20，知渊默认 `min_score` 约 0.12，如结果被过滤可调低绑定阈值）。
- **HTTP 405「该接口不支持 POST 方法」**：这是知渊收到 POST 的路径不是 `/api/search`（常见于填了根地址、`/api/kbs`、`/api/kbs/{id}/documents` 等 GET 接口，或旧版通用 HTTP JSON 连接）。请编辑该连接，平台选「知渊 ZHIYUAN」，地址改为 `http://<路由器IP>:18760`，远程知识库填 `kb_default` / `默认知识库` 或留空，再点「测试并绑定」。新版通用 HTTP JSON 遇到 405 也会在错误信息里给出该提示。

## 3. 数据与隐私

| 文件（均在应用私有目录 `filesDir/knowledge/`） | 内容 | 是否进备份 |
|---|---|---|
| `knowledge.db`、`files/` | 原有本地知识库索引/原文 | 是（原文可选） |
| `remote.json` | 远程服务（名称、平台、地址，**不含 API Key**）与绑定（本地库→远程库、Top K、阈值、权重、测试状态） | 是 |
| `remote-secrets.json` | 每个连接一个 API Key，AndroidKeyStore AES/GCM 加密；AndroidKeyStore 不可用时降级为应用私有文件中的 `plain:v1:` base64 | **否** |
| `retrieval-tuning.json` | 检索调优参数 | 是 |

- 只有用户配置了远程绑定并触发检索时才会访问远程地址；未绑定任何远程源时行为与原版本一致（纯本地）。
- 支持 `https://` 与自建局域网常用的 `http://` 地址：Android 默认禁止明文 HTTP，本应用通过
  `res/xml/network_security_config.xml` 允许用户显式配置的明文端点（错误信息
  `Cleartext HTTP traffic to <host> not permitted` 即为系统拦截）。HTTP 请求内容（问题、远程库 ID、API Key）
  不加密传输，仅建议在可信局域网使用；公网/跨网部署请使用 HTTPS。
- 备份恢复：`remote.json` 与 `retrieval-tuning.json` 随备份导出；REPLACE 覆盖、MERGE 仅缺失时补入、回滚包缺失时删除；
  恢复后调用 `RemoteKnowledgeStore.reload()` / `RetrievalTuningStore.reload()` 并失效缓存。API Key 永不进入备份；
  同一设备恢复后已有密钥仍可用，换设备需重新填写。
- 删除本地知识库会同时删除它的远程绑定；删除远程服务会同时解除绑定并删除密钥；远程服务端数据不受影响。
- 与原有本地 RAG 的“不联网”说明的差异：**本地文档本身仍不上传**，只有绑定并启用远程知识库后，
  用户的问题（及配置的远程库 ID）会发送到用户指定的远程服务；可在绑定卡片上随时「停用」或「解绑」。

## 4. 代码结构

| 文件 | 角色 |
|---|---|
| `core/rag/RemoteKnowledge.kt` | `RemoteProvider`、`RemoteConnector`、`RemoteBinding`、`RemoteHit`、`RemoteSearchRequest/Response`、`HttpSpec/HttpResponse/HttpTransport`、`UrlConnectionHttpTransport`、`RemoteKnowledgeClient`、`RemoteKnowledgeProtocol`（URL 规范化、四平台请求构造/响应解析/分数归一化） |
| `core/rag/RemoteKnowledgeStore.kt` | 远程服务/绑定持久化（`remote.json`）、API Key 加密与读写（`remote-secrets.json`）、`revision` 版本号、`deleteBindingsForBase`、`exportConfig`、`reload` |
| `core/rag/RetrievalTuning.kt` | `RetrievalTuning` 参数数据类、范围收敛、JSON 往返 |
| `core/rag/QueryRewriter.kt` | 查询规范化（NFKC/小写/空白折叠）、边界礼貌/疑问前后缀清理、原查询+改写变体 |
| `core/rag/RetrievalScorer.kt` | 调优评分：覆盖率+词频饱和+短语奖励+文档名奖励+长度惩罚，0..1 |
| `core/rag/ResultFusion.kt` | 加权 RRF 多源融合、内容去重合并、MMR 多样性重排；单源保持原分数 |
| `core/rag/RetrievalTuningStore.kt` | `retrieval-tuning.json` 读写（原子写入、失败回退默认值、`revision`） |
| `core/rag/UnifiedKnowledgeRetriever.kt` | 统一检索：本地库 + 绑定远程源并行调用、单源超时/失败隔离、融合、LRU+TTL 缓存、诊断信息 |
| `core/rag/KnowledgeStore.kt` | `RetrievalHit` 增加 `source/sourceLabel`；新增 `revision` 与 `searchManyTuned(...)`；原 `search/searchMany` 委托调优检索；各写操作递增版本号 |
| `AppContainer.kt` | 新增 `remoteKnowledgeStore`、`retrievalTuningStore`、`remoteKnowledgeClient`、`knowledgeRetriever`；注入 `BackupManager` |
| `ui/ChatViewModel.kt` | 自动检索与 `knowledge_search` 工具统一走 `knowledgeRetriever.retrieve(...)`，新增超时、远程引用标签、失败提示与缓存复用 |
| `ui/KnowledgeFragment.kt` | 远程服务/绑定管理 UI、连接测试、检索测试面板、调优面板 |
| `core/backup/BackupManager.kt`、`ui/BackupFragment.kt` | 备份包含 `remote.json`/`retrieval-tuning.json`，不含密钥；恢复后刷新缓存与版本 |
| `docs/remote-knowledge.md` | 本文档 |

## 5. 调用与召回优化点

1. **调用次数**：`ChatViewModel` 每轮只调一次 `UnifiedKnowledgeRetriever.retrieve`；工具循环里模型再次请求相同查询时，
   缓存键（库集合、规范化查询、Top K、调优参数哈希、本地/远程/调优 `revision`）相同直接命中，TTL 默认 45 秒。
   任何本地库变更、绑定变更、调优保存都会自动使缓存失效；UI 也提供手动清缓存。
2. **并行与超时**：本地检索与每个远程绑定并发执行；每个远程绑定独立超时（绑定 `timeoutMs`，1..30 秒），
   单源失败/超时只记录诊断并继续返回本地和其它远程源的结果。自动检索外层总超时 12 秒，工具调用 8 秒。
3. **候选扩召回**：原来的单一 FTS `OR` 查询 + LIKE 回退（候选 `topK*4*库数`）改为：
   原查询 + 改写查询分别做 FTS（bm25 排序，无 bm25 时回退普通 FTS），候选不足时各自用 LIKE 补全；
   候选池默认 `topK*8*库数`、上限 4096。
4. **相关性重排**：用 `RetrievalScorer` 取代原来的简单词频和：
   - 中文 bigram 权重 `bigramWeight`、整词/单字权重 `unigramWeight`；
   - 每个 token 词频饱和 `tf/(tf+tfSaturation)`，避免堆词无限加分；
   - 覆盖率 = 命中加权饱和/查询总权重；
   - 短语奖励：清洗后查询原样出现在正文；文档名奖励：同一覆盖率公式作用于文档名；
   - 长度惩罚：`1 - lengthWeight*(1 - min(1, lengthRefChars/len))`；
   - 归一化公式与范围见 `RetrievalScorer.kt`，分数落在 0..1，`minScore` 作为本地最终分数下限。
5. **多源融合**：单源时保留原分数，仅做 MMR；多源时使用加权 RRF `Σ weight/(rrfK + rank)`（rank 从 1 开始），
   重复内容（规范化文本前 160 字或 token Jaccard）合并累加，最终按最大 RRF 归一到 0..1。这样不同远程提供方的
   分数尺度（余弦/重排分/自定义分）不会直接把某一方淹没，权重可通过绑定 `weight` 与全局 `remoteWeight` 调整。
6. **多样性**：MMR 贪心选择 `λ*归一化分数 - (1-λ)*与已选结果的最大 token Jaccard 相似度`，减少相邻重叠块
   或近重复片段占满 Top K 的情况；`diversityLambda=1` 或关闭开关时等价于纯分数排序。
7. **上下文预算**：沿用会话上下文预算与逐块丢弃逻辑；远程命中仍遵循相同字符预算，引用计数包含远程命中。
   远程失败时在 `knowledgeNotice` / 工具结果中提示，不阻断生成。
8. **工具提示词**：`ToolProtocol` 中 `knowledge_search` 的说明更新为“本地文档与已绑定的远程知识库”。

## 6. 召回率“微调”（检索参数标定，不是模型微调）

本地 RAG 目前没有可训练的 embedding/reranker 模型，因此“微调”落地为**可复现的离线评测 + 网格搜索参数标定**：

- 评测实现：`app/src/test/kotlin/com/pocketmoe/app/core/rag/RetrievalTuningExperimentTest.kt`
- 语料：自建中文小语料（≥8 个片段，带文档名），≥10 条标注查询，每条给出 gold 相关片段。
- 指标：Recall@3、MRR、nDCG@3（测试类内部实现，纯 Kotlin，无 Android 依赖）。
- 对比：
  1. baseline：现有 `KnowledgeIndex.score(query, text)`；
  2. tuned：`QueryRewriter.variants` + `RetrievalScorer.scoreVariants(..., RetrievalTuning.DEFAULT)`；
  3. 网格搜索：`tfSaturation`、`phraseWeight`、`titleWeight`、`lengthWeight` 的小网格（≤200 组合），在 dev 集上选参。
- 结果：见下一节“实测数据”。

> 注意：小语料上的指标用于防止参数回归与给出合理默认值，不代表所有真实文档分布；建议用自己的文档+问题集
> 在 `RetrievalTuningExperimentTest` 中替换语料后重跑，或直接在应用「检索测试」里手工对比。

## 7. 实测数据

来自 `RetrievalTuningExperimentTest`（192 组网格，dev 11 条查询、holdout 8 条查询、共 19 条；
dev 用于选参，holdout 不参与选参）：

| 系统 | dev R@3 | dev MRR | dev nDCG@3 | holdout R@3 | holdout MRR | holdout nDCG@3 | 全部 R@3 | 全部 MRR | 全部 nDCG@3 |
|---|---|---|---|---|---|---|---|---|---|
| baseline（`KnowledgeIndex.score`） | 1.0000 | 0.8485 | 0.8874 | 1.0000 | 1.0000 | 0.9900 | 1.0000 | 0.9242 | 0.9387 |
| tuned（`RetrievalTuning.DEFAULT`） | 1.0000 | 0.9545 | 0.9664 | 1.0000 | 1.0000 | 0.9900 | 1.0000 | 0.9773 | 0.9782 |
| 网格最优（dev 选参，按 tie-break 选最接近默认值） | 1.0000 | 0.9545 | 0.9664 | 1.0000 | 1.0000 | 0.9900 | 1.0000 | 0.9773 | 0.9782 |

选出的网格最优参数与 `RetrievalTuning.DEFAULT` 完全相同：
`tfSaturation=1.20, phraseWeight=0.25, titleWeight=0.15, lengthWeight=0.10`。
192 个组合中有 128 个在 dev 上达到同一最佳指标（说明小语料上 Recall@3 已饱和、主要收益来自排序），
按“最接近默认值”的 tie-break 保留默认值，未针对 holdout 调参。

解读（勿夸大）：
- 本语料上 **Recall@3 基线已是 1.0**，调优的可见收益是排序质量：全部查询 MRR `0.9242 → 0.9773`（+0.0531）、
  nDCG@3 `0.9387 → 0.9782`（+0.0395）；dev 上两条查询的首位排序变好（如“如何绑定远程知识库？”从第 2 位升到第 1 位）。
- holdout 上 tuned 与 baseline 持平（基线在该集合已全为第 1 位）；这组小语料**不足以证明泛化提升**，只能证明默认参数没有回退。
- 边际分析显示 `titleWeight=0.30/0.50` 在 dev 上的平均 MRR 略高（0.9545 vs 0.9495），但整体采用检查未发现默认组之外的显著提升，
  因此保留 `titleWeight=0.15`，避免对特定语料过拟合。
- 结论：默认参数相对原评分在 MRR/nDCG 上有明确提升；Recall 的进一步提升需要更大规模、更难（含同义表达/长尾词）的评测集
  或引入 embedding/reranker，超出本轮“参数标定”的范围。

复现：运行第 9 节命令中的 `:app:testCpuDebugUnitTest --tests "com.pocketmoe.app.core.rag.RetrievalTuningExperimentTest"`
（若在 Windows PowerShell 中传 `--tests`，注意加引号），测试标准输出即完整指标表。

## 8. 已知限制与后续

- 本地仍是 FTS4+bigram，不含语义 embedding；跨词形（同义词、缩写）召回有限，参数标定只能优化已有词面匹配的排序和候选。
- Dify / FastGPT / RAGFlow 按各自公开检索接口的常见字段实现，并做了宽松字段回退；不同版本/自建网关可能返回差异字段，
  建议先用「测试连接」和「检索测试」验证；若接口字段变化只需调整 `RemoteKnowledgeProtocol.parseHits`。
- 远程检索只读取，不提供向远程库上传/删除文档；本地「导入文档/粘贴文本」仍只写本地库。
- `remote-secrets.json` 若因系统 Keystore 不可用而降级为 `plain:v1:` base64，仅依赖应用私有目录隔离；可重新在设置中编辑连接重存密钥。
- 未在本机真机回归（ADB 无设备）；JVM 单测覆盖协议构造/解析、评分/融合/调参实验与原有回归测试。编译验证命令见下节。
- 中间产物：为绕过只读的旧 `D:\shilian-build\gradle-home` 与旧 `app/build`，本次在 `.tooling/` 下复制了 Gradle 缓存并生成独立构建输出；
  具体清单与可删建议见交付汇报。

## 9. 验证命令

```powershell
$env:JAVA_HOME='D:\gongju\toolchain\jdk-21.0.13.1+2'
$env:ANDROID_HOME='D:\gongju\toolchain\android-sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$env:GRADLE_USER_HOME='D:\aiphone\.tooling\gradle-home'
$env:ANDROID_USER_HOME='D:\aiphone\.tooling\android-user'
Set-Location D:\aiphone

.\gradlew.bat --offline --project-cache-dir 'D:\aiphone\.tooling\project-cache' `
  --init-script 'D:\aiphone\.tooling\agent-init.gradle' `
  :app:testCpuDebugUnitTest --console=plain
```

测试报告：运行后生成在重定向后的构建目录 `.tooling/agent-build/app/reports/tests`（本次验证的中间输出已按用户确认清理）。
