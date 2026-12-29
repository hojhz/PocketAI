package com.pocketmoe.app.core.rag

import com.pocketmoe.app.core.util.MiniJson
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale

/** 远程知识库提供方协议。 */
enum class RemoteProvider(val id: String, val label: String) {
    GENERIC("generic", "通用 HTTP JSON"),
    DIFY("dify", "Dify"),
    FASTGPT("fastgpt", "FastGPT"),
    RAGFLOW("ragflow", "RAGFlow"),
    ZHIYUAN("zhiyuan", "知渊 ZHIYUAN");

    companion object {
        /** 未知 / 空 / null → [GENERIC]；大小写与首尾空白不敏感。 */
        fun fromId(id: String?): RemoteProvider {
            val normalized = id?.trim().orEmpty()
            if (normalized.isEmpty()) return GENERIC
            return entries.firstOrNull { it.id.equals(normalized, ignoreCase = true) } ?: GENERIC
        }
    }
}

/** 远程服务连接配置。内存/列表中的副本不含明文 [apiKey]（只有 [hasApiKey] 标记）。 */
data class RemoteConnector(
    val id: String,
    val name: String,
    val provider: RemoteProvider,
    val baseUrl: String,
    val apiKey: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val hasApiKey: Boolean = false,
)

/** 本地知识库（[baseId]）到某个远程连接（[connectorId]）下远程数据集（[remoteBaseId]）的绑定。 */
data class RemoteBinding(
    val id: String,
    val baseId: String,            // 本地 KnowledgeBase id，统一检索入口
    val connectorId: String,
    val remoteBaseId: String,      // 远程数据集/知识库 id；GENERIC 可空
    val remoteName: String,
    val enabled: Boolean = true,
    val topK: Int = 6,
    val scoreThreshold: Double = 0.2,
    val weight: Double = 1.0,
    val timeoutMs: Int = 8000,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val lastTestAt: Long? = null,
    val lastTestOk: Boolean? = null,
    val lastTestMessage: String = "",
)

/** 一次远程检索命中的知识块。[score] 已归一化到 0..1；提供方没给分时为 null。 */
data class RemoteHit(
    val remoteId: String,
    val documentName: String,
    val chunkIndex: Int,           // 从 0 开始
    val text: String,
    val score: Double? = null,     // 归一化到 0..1；提供方没给分时为 null
)

/** 知渊知识库列表条目（[id] 是检索接口需要的 `kb_id`）。 */
data class RemoteKbRef(val id: String, val name: String)

/** 一次远程检索的请求参数。[timeoutMs] 写入 [HttpSpec.timeoutMs]，由传输层裁剪为连接/读取超时；协议层不另建线程计时。 */
data class RemoteSearchRequest(
    val provider: RemoteProvider,
    val baseUrl: String,
    val apiKey: String?,
    val remoteBaseId: String,
    val query: String,
    val topK: Int = 6,
    val scoreThreshold: Double = 0.2,
    val timeoutMs: Int = 8000,
)

/** 一次远程检索的结果：过滤/截断后的命中、耗时与提供方原始命中总数。 */
data class RemoteSearchResponse(val hits: List<RemoteHit>, val latencyMs: Long, val rawCount: Int)

/** 远程知识库请求失败（网络、非 2xx、响应解析、请求参数等）。 */
class RemoteKnowledgeException(message: String, val statusCode: Int? = null) : Exception(message)

/**
 * 与具体网络库解耦的 HTTP 请求描述。
 * [timeoutMs] 是调用方期望的连接/读取超时上限，由传输层按自身上限裁剪后使用。
 */
data class HttpSpec(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val timeoutMs: Int = 8000,
)

/** 与具体网络库解耦的 HTTP 响应。 */
data class HttpResponse(val statusCode: Int, val body: String, val contentType: String? = null)

/** HTTP 传输抽象，便于单测与替换实现。 */
interface HttpTransport {
    fun execute(spec: HttpSpec): HttpResponse
}

/**
 * 基于 [HttpURLConnection] 的默认传输实现：
 * - 连接超时 = spec.timeoutMs 裁剪到 1000..5000 ms，读取超时 = spec.timeoutMs 裁剪到 1000..12000 ms；
 * - 不跟随重定向（3xx 原样返回，由客户端按非 2xx 报错）；
 * - 请求体按 UTF-8 写出；响应最多读取 1 MB，超限抛 [RemoteKnowledgeException]；
 * - 非 2xx 时读取 errorStream 并返回 [HttpResponse]，由客户端统一抛错；
 * - 其它网络异常包装为带中文消息的 [RemoteKnowledgeException]。
 */
class UrlConnectionHttpTransport : HttpTransport {
    override fun execute(spec: HttpSpec): HttpResponse {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(spec.url)
            val protocol = url.protocol.lowercase(Locale.ROOT)
            if (protocol != "http" && protocol != "https") {
                throw RemoteKnowledgeException("仅支持 http/https 地址")
            }
            val method = spec.method.trim().uppercase(Locale.ROOT)
            if (method.isEmpty()) throw RemoteKnowledgeException("HTTP 方法不能为空")
            val conn = url.openConnection() as? HttpURLConnection
                ?: throw RemoteKnowledgeException("仅支持 http/https 连接")
            connection = conn
            conn.connectTimeout = spec.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_CONNECT_TIMEOUT_MS)
            conn.readTimeout = spec.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_READ_TIMEOUT_MS)
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.doInput = true
            conn.requestMethod = method
            for ((name, value) in spec.headers) {
                if (name.isNotEmpty()) conn.setRequestProperty(name, value)
            }
            val body = spec.body
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                // doOutput=true 在部分实现中会把 GET 隐式改成 POST，这里显式重设请求方法。
                conn.requestMethod = method
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { out ->
                    out.write(bytes)
                    out.flush()
                }
            }
            val status = conn.responseCode
            val stream: InputStream? = if (status in 200..299) {
                conn.inputStream
            } else {
                // 4xx/5xx 的错误体在 errorStream；3xx 未跟随重定向时 errorStream 可能为空。
                conn.errorStream ?: runCatching { conn.inputStream }.getOrNull()
            }
            val text = stream?.use { readLimited(it, MAX_RESPONSE_BYTES) } ?: ""
            return HttpResponse(status, text, conn.contentType)
        } catch (e: RemoteKnowledgeException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw RemoteKnowledgeException("请求超时：${e.message ?: "连接或读取超时"}")
        } catch (e: UnknownHostException) {
            throw RemoteKnowledgeException("无法解析主机：${e.message ?: "未知主机"}")
        } catch (e: Exception) {
            throw RemoteKnowledgeException("网络请求失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readLimited(input: InputStream, limit: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                throw RemoteKnowledgeException("响应内容超过 ${limit / (1024 * 1024)} MB 上限")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private companion object {
        const val MIN_TIMEOUT_MS = 1_000
        const val MAX_CONNECT_TIMEOUT_MS = 5_000
        const val MAX_READ_TIMEOUT_MS = 12_000
        const val MAX_RESPONSE_BYTES = 1024 * 1024
    }
}

/**
 * 远程知识库检索客户端：构建协议请求 → 传输 → 状态码检查 → 解析 → 截断与阈值过滤。
 *
 * 传输层按请求的 [HttpSpec.timeoutMs] 裁剪连接/读取超时，不对请求总耗时做额外线程计时；
 * 调用方（如统一检索服务）负责按绑定配置的超时取消协程。任何失败都以 [RemoteKnowledgeException] 抛出。
 */
class RemoteKnowledgeClient(private val transport: HttpTransport = UrlConnectionHttpTransport()) {
    private val zhiyuanKbCache = HashMap<String, String>()

    @Throws(RemoteKnowledgeException::class)
    fun retrieve(request: RemoteSearchRequest): RemoteSearchResponse {
        val startedAt = System.nanoTime()
        val effectiveRequest = try {
            if (request.provider == RemoteProvider.ZHIYUAN) resolveZhiyuanKb(request) else request
        } catch (e: IllegalArgumentException) {
            throw RemoteKnowledgeException(e.message ?: "请求参数不合法")
        }
        val spec = try {
            RemoteKnowledgeProtocol.buildRequest(effectiveRequest)
        } catch (e: IllegalArgumentException) {
            throw RemoteKnowledgeException(e.message ?: "请求参数不合法")
        }
        val response = try {
            transport.execute(spec)
        } catch (e: RemoteKnowledgeException) {
            throw e
        } catch (e: Exception) {
            throw RemoteKnowledgeException("网络请求失败：${e.message ?: e.javaClass.simpleName}")
        }
        if (response.statusCode !in 200..299) {
            val summary = RemoteKnowledgeProtocol.errorSummary(response.body)
            val message = if (summary.isEmpty()) {
                "HTTP ${response.statusCode}"
            } else {
                "HTTP ${response.statusCode}: $summary"
            }
            val hint = if (response.statusCode == 405 && effectiveRequest.provider == RemoteProvider.GENERIC) {
                "（该地址不接受 POST；若是知渊知识库，请把连接平台改为「知渊 ZHIYUAN」并填写服务根地址）"
            } else {
                ""
            }
            throw RemoteKnowledgeException(message + hint, response.statusCode)
        }
        val parsed = try {
            RemoteKnowledgeProtocol.parseHits(effectiveRequest.provider, response.body)
        } catch (e: IllegalArgumentException) {
            throw RemoteKnowledgeException(e.message ?: "响应解析失败", response.statusCode)
        } catch (e: RuntimeException) {
            throw RemoteKnowledgeException("响应解析失败：${e.message ?: e.javaClass.simpleName}", response.statusCode)
        }
        val rawCount = parsed.size
        val limited = if (effectiveRequest.topK <= 0) emptyList() else parsed.take(effectiveRequest.topK)
        val threshold = effectiveRequest.scoreThreshold
        val hits = if (threshold > 0.0) {
            limited.filter { hit -> hit.score == null || hit.score >= threshold }
        } else {
            limited
        }
        val latencyMs = (System.nanoTime() - startedAt) / 1_000_000L
        return RemoteSearchResponse(hits, latencyMs, rawCount)
    }

    /**
     * 知渊的 `/api/search` 需要内部知识库 id（`kb_id`），而用户可能填写名称（如「默认知识库」）
     * 或留空（默认 `kb_default`）。这里按 `GET /api/kbs` 解析 id，并按 baseUrl+输入缓存结果。
     */
    private fun resolveZhiyuanKb(request: RemoteSearchRequest): RemoteSearchRequest {
        val requested = request.remoteBaseId.trim().ifEmpty { "kb_default" }
        if (requested == "kb_default") return request.copy(remoteBaseId = requested)
        val base = RemoteKnowledgeProtocol.normalizeBaseUrl(request.baseUrl, RemoteProvider.ZHIYUAN)
        val cacheKey = "$base\n$requested"
        synchronized(zhiyuanKbCache) { zhiyuanKbCache[cacheKey] }?.let { return request.copy(remoteBaseId = it) }
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["User-Agent"] = "PocketAI/1.0"
        request.apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { headers["Authorization"] = "Bearer $it" }
        val spec = HttpSpec("GET", "$base/api/kbs", headers, null, request.timeoutMs)
        val response = try {
            transport.execute(spec)
        } catch (e: RemoteKnowledgeException) {
            throw e
        } catch (e: Exception) {
            throw RemoteKnowledgeException("网络请求失败：${e.message ?: e.javaClass.simpleName}")
        }
        if (response.statusCode !in 200..299) {
            val summary = RemoteKnowledgeProtocol.errorSummary(response.body)
            val message = if (summary.isEmpty()) "HTTP ${response.statusCode}" else "HTTP ${response.statusCode}: $summary"
            throw RemoteKnowledgeException("读取知渊知识库列表失败：$message", response.statusCode)
        }
        val kbs = try {
            RemoteKnowledgeProtocol.parseZhiyuanKbs(response.body)
        } catch (e: IllegalArgumentException) {
            throw RemoteKnowledgeException(e.message ?: "知渊知识库列表解析失败", response.statusCode)
        }
        val resolved = kbs.firstOrNull { it.id == requested }
            ?: kbs.firstOrNull { it.name.equals(requested, ignoreCase = true) }
            ?: throw RemoteKnowledgeException(
                "知渊知识库中未找到「$requested」；可选：" +
                    kbs.joinToString("、") { "${it.name}(${it.id})" }.ifBlank { "无" },
                response.statusCode,
            )
        synchronized(zhiyuanKbCache) { zhiyuanKbCache[cacheKey] = resolved.id }
        return request.copy(remoteBaseId = resolved.id)
    }

    @Throws(RemoteKnowledgeException::class)
    fun testConnection(request: RemoteSearchRequest): RemoteSearchResponse =
        retrieve(request.copy(query = "测试", topK = 1))
}

/**
 * 四种远程知识库协议的纯 Kotlin 实现（无 Android 依赖，可在 JVM 单测中直接使用）：
 *
 * - Dify：`POST {base}/datasets/{id}/retrieve`，读取 `records[].segment`；
 * - FastGPT：`POST {base}/api/core/dataset/searchTest`，读取 `data.list[]`（`code` 必须为 200）；
 * - RAGFlow：`POST {base}/api/v1/retrieval`，读取 `data.chunks[]`（`code` 必须为 0）；
 * - 通用 HTTP JSON：`POST baseUrl`（完整检索地址），兼容多种结果数组形状。
 *
 * 解析时跳过非对象条目与空白文本条目；文档名缺失用「未知文档」，id 缺失用条目序号，
 * 块序号缺失用条目序号（从 0 开始）。
 */
object RemoteKnowledgeProtocol {
    private const val USER_AGENT = "PocketAI/1.0"
    private const val UNKNOWN_DOCUMENT = "未知文档"
    private const val MAX_ERROR_SUMMARY = 160
    private val REQUIRED_REMOTE_ID_PROVIDERS = setOf(
        RemoteProvider.DIFY,
        RemoteProvider.FASTGPT,
        RemoteProvider.RAGFLOW,
    )

    // ------------------------------------------------------------- URL helpers

    /**
     * 规范化服务地址：trim、校验 http/https、去掉末尾斜杠。
     * 空串、非 http/https 或缺少合法主机时抛 [IllegalArgumentException]。
     */
    fun normalizeBaseUrl(raw: String): String = stripTrailingSlash(requireHttpUrl(raw))

    /**
     * 内部使用的按提供方规范化：GENERIC 的 baseUrl 是完整检索地址，保留末尾斜杠；
     * 其余提供方去掉末尾斜杠后用于拼接固定路径。
     */
    internal fun normalizeBaseUrl(raw: String, provider: RemoteProvider): String {
        val trimmed = requireHttpUrl(raw)
        if (provider == RemoteProvider.GENERIC) return trimmed
        var base = stripTrailingSlash(trimmed)
        if (provider == RemoteProvider.ZHIYUAN) {
            // 既接受服务根地址，也容忍用户粘贴完整的 /api/search 或 /api/kbs。
            for (suffix in listOf("/api/search", "/api/kbs")) {
                if (base.endsWith(suffix, ignoreCase = true)) {
                    base = stripTrailingSlash(base.dropLast(suffix.length))
                }
            }
        }
        return base
    }

    /** 计算检索接口的完整 URL。GENERIC 直接返回规范化后的 baseUrl，不追加任何路径。 */
    fun endpointFor(provider: RemoteProvider, baseUrl: String, remoteBaseId: String): String {
        val base = normalizeBaseUrl(baseUrl, provider)
        return when (provider) {
            RemoteProvider.DIFY ->
                "$base/datasets/${URLEncoder.encode(remoteBaseId, "UTF-8")}/retrieve"
            RemoteProvider.FASTGPT -> "$base/api/core/dataset/searchTest"
            RemoteProvider.RAGFLOW -> "$base/api/v1/retrieval"
            RemoteProvider.ZHIYUAN -> "$base/api/search"
            RemoteProvider.GENERIC -> base
        }
    }

    // --------------------------------------------------------- request building

    /**
     * 构建一次检索请求：所有提供方均为 POST，统一带 Accept / Content-Type / User-Agent，
     * apiKey 非空时附加 `Authorization: Bearer <apiKey>`；请求体用 [MiniJson] 序列化。
     *
     * @throws IllegalArgumentException baseUrl 非法，或非 GENERIC 提供方缺少 remoteBaseId。
     */
    fun buildRequest(request: RemoteSearchRequest): HttpSpec {
        val provider = request.provider
        val baseUrl = normalizeBaseUrl(request.baseUrl, provider)
        val remoteBaseId = request.remoteBaseId.trim()
        if (provider in REQUIRED_REMOTE_ID_PROVIDERS && remoteBaseId.isEmpty()) {
            throw IllegalArgumentException("${provider.label} 需要提供远程知识库 ID")
        }
        val url = endpointFor(provider, baseUrl, remoteBaseId)
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["Content-Type"] = "application/json; charset=utf-8"
        headers["User-Agent"] = USER_AGENT
        val apiKey = sanitizeKey(request.apiKey)
        if (apiKey != null) headers["Authorization"] = "Bearer $apiKey"
        val body: Map<String, Any?> = when (provider) {
            RemoteProvider.DIFY -> linkedMapOf<String, Any?>(
                "query" to request.query,
                "retrieval_model" to linkedMapOf<String, Any?>(
                    "search_method" to "hybrid_search",
                    "reranking_enable" to false,
                    "top_k" to request.topK,
                    "score_threshold_enabled" to (request.scoreThreshold > 0.0),
                    "score_threshold" to request.scoreThreshold,
                ),
            )
            RemoteProvider.FASTGPT -> linkedMapOf<String, Any?>(
                "datasetId" to remoteBaseId,
                "text" to request.query,
                "limit" to request.topK,
                "similarity" to request.scoreThreshold,
                "searchMode" to "mixedRecall",
                "usingReRank" to false,
                "datasetSearchUsingExtensionQuery" to false,
                "datasetSearchUsingEmbedding" to true,
            )
            RemoteProvider.RAGFLOW -> linkedMapOf<String, Any?>(
                "question" to request.query,
                "dataset_ids" to listOf(remoteBaseId),
                "page" to 1,
                "page_size" to request.topK,
                "top_k" to request.topK,
                "similarity_threshold" to request.scoreThreshold,
                "vector_similarity_weight" to 0.3,
                "highlight" to false,
            )
            RemoteProvider.GENERIC -> {
                val map = linkedMapOf<String, Any?>()
                map["query"] = request.query
                if (remoteBaseId.isNotEmpty()) map["knowledge_base_id"] = remoteBaseId
                map["top_k"] = request.topK
                map["score_threshold"] = request.scoreThreshold
                map
            }
            RemoteProvider.ZHIYUAN -> linkedMapOf<String, Any?>(
                "kb_id" to remoteBaseId.ifEmpty { "kb_default" },
                "query" to request.query,
                "top_k" to request.topK,
            )
        }
        return HttpSpec("POST", url, headers, MiniJson.stringify(body), request.timeoutMs)
    }

    // -------------------------------------------------------------- parse hits

    /**
     * 解析提供方响应为命中列表（已做分数归一化，未做阈值过滤与条数截断）。
     *
     * @throws IllegalArgumentException JSON 非法、结构不符或提供方返回错误 payload；消息为中文。
     */
    fun parseHits(provider: RemoteProvider, json: String): List<RemoteHit> = when (provider) {
        RemoteProvider.DIFY -> parseDify(json)
        RemoteProvider.FASTGPT -> parseFastGpt(json)
        RemoteProvider.RAGFLOW -> parseRagflow(json)
        RemoteProvider.ZHIYUAN -> parseZhiyuan(json)
        RemoteProvider.GENERIC -> parseGeneric(json)
    }

    /**
     * 分数归一化：0..1 透传；大于 1 且不超过 100 视作百分制（除以 100）；
     * 其余（负数、超过 100、无穷大）夹到 0..1；null 或 NaN → null。
     */
    fun normalizeScore(raw: Double?): Double? {
        if (raw == null || raw.isNaN()) return null
        if (raw >= 0.0 && raw <= 1.0) return raw
        if (raw > 1.0 && raw <= 100.0) return raw / 100.0
        return raw.coerceIn(0.0, 1.0)
    }

    // ---------------------------------------------------------------- Dify

    private fun parseDify(json: String): List<RemoteHit> {
        val root = parseObject(json, "Dify")
        payloadError(root)?.let { throw IllegalArgumentException("Dify 返回错误：$it") }
        val recordsValue = root["records"]
        if (recordsValue == null) {
            val detail = firstNonBlankString(root["message"], root["msg"], root["code"])
            if (detail != null) throw IllegalArgumentException("Dify 返回错误：$detail")
            throw IllegalArgumentException("Dify 响应格式错误：缺少 records 数组")
        }
        val records = recordsValue as? List<*>
            ?: throw IllegalArgumentException("Dify 响应格式错误：records 应为数组")
        val hits = ArrayList<RemoteHit>(records.size)
        records.forEachIndexed { index, raw ->
            val record = raw as? Map<*, *> ?: return@forEachIndexed
            val segment = record["segment"] as? Map<*, *> ?: return@forEachIndexed
            val content = firstNonBlankText(segment["content"]) ?: return@forEachIndexed
            val position = intValue(segment["position"])
            val chunkIndex = if (position != null) (position - 1).coerceAtLeast(0) else index
            val document = segment["document"] as? Map<*, *>
            val documentName = firstNonBlankString(
                document?.get("name"),
                segment["document_name"],
            ) ?: UNKNOWN_DOCUMENT
            val remoteId = firstNonBlankString(segment["id"], segment["chunk_id"], record["id"])
                ?: index.toString()
            val score = normalizeScore(
                doubleValue(record["score"]) ?: doubleValue(segment["score"]),
            )
            hits.add(
                RemoteHit(
                    remoteId = remoteId,
                    documentName = documentName,
                    chunkIndex = chunkIndex,
                    text = content,
                    score = score,
                ),
            )
        }
        return hits
    }

    // ------------------------------------------------------------- FastGPT

    private fun parseFastGpt(json: String): List<RemoteHit> {
        val root = parseObject(json, "FastGPT")
        val code = intValue(root["code"])
        if (code != 200) {
            val message = firstNonBlankString(root["message"], root["msg"], root["statusText"]) ?: "未知错误"
            if (code == null) {
                throw IllegalArgumentException("FastGPT 响应格式错误：缺少 code 字段（$message）")
            }
            throw IllegalArgumentException("FastGPT 返回错误（code=$code）：$message")
        }
        val data = root["data"] as? Map<*, *>
            ?: throw IllegalArgumentException("FastGPT 响应格式错误：缺少 data 对象")
        val list = data["list"] as? List<*>
            ?: throw IllegalArgumentException("FastGPT 响应格式错误：缺少 data.list 数组")
        val hits = ArrayList<RemoteHit>(list.size)
        list.forEachIndexed { index, raw ->
            val item = raw as? Map<*, *> ?: return@forEachIndexed
            val content = firstNonBlankText(item["a"], item["q"], item["content"])
                ?: return@forEachIndexed
            val documentName = firstNonBlankString(item["sourceName"], item["collectionName"])
                ?: UNKNOWN_DOCUMENT
            val remoteId = firstNonBlankString(item["id"], item["chunk_id"], item["chunkId"])
                ?: index.toString()
            hits.add(
                RemoteHit(
                    remoteId = remoteId,
                    documentName = documentName,
                    chunkIndex = index,
                    text = content,
                    score = normalizeScore(doubleValue(item["score"])),
                ),
            )
        }
        return hits
    }

    // ------------------------------------------------------------- RAGFlow

    private fun parseRagflow(json: String): List<RemoteHit> {
        val root = parseObject(json, "RAGFlow")
        val code = intValue(root["code"])
        if (code != 0) {
            val message = firstNonBlankString(root["message"], root["msg"], root["detail"]) ?: "未知错误"
            if (code == null) {
                throw IllegalArgumentException("RAGFlow 响应格式错误：缺少 code 字段（$message）")
            }
            throw IllegalArgumentException("RAGFlow 返回错误（code=$code）：$message")
        }
        val data = root["data"] as? Map<*, *>
            ?: throw IllegalArgumentException("RAGFlow 响应格式错误：缺少 data 对象")
        val chunks = data["chunks"] as? List<*>
            ?: throw IllegalArgumentException("RAGFlow 响应格式错误：缺少 data.chunks 数组")
        val hits = ArrayList<RemoteHit>(chunks.size)
        chunks.forEachIndexed { index, raw ->
            val chunk = raw as? Map<*, *> ?: return@forEachIndexed
            val content = firstNonBlankText(chunk["content"]) ?: return@forEachIndexed
            val documentName = firstNonBlankString(
                chunk["document_keyword"],
                chunk["docnm_kwd"],
                chunk["document_name"],
            ) ?: UNKNOWN_DOCUMENT
            val remoteId = firstNonBlankString(chunk["chunk_id"], chunk["id"]) ?: index.toString()
            val position = intValue(chunk["position"])
            val chunkIndex = if (position != null) (position - 1).coerceAtLeast(0) else index
            hits.add(
                RemoteHit(
                    remoteId = remoteId,
                    documentName = documentName,
                    chunkIndex = chunkIndex,
                    text = content,
                    score = normalizeScore(doubleValue(chunk["similarity"])),
                ),
            )
        }
        return hits
    }

    // -------------------------------------------------------------- Generic

    private fun parseGeneric(json: String): List<RemoteHit> {
        val root = parseObject(json, "通用接口")
        payloadError(root)?.let { throw IllegalArgumentException("远程接口返回错误：$it") }
        val list = findGenericList(root)
            ?: throw IllegalArgumentException(
                "通用接口响应格式错误：未找到 results/hits/chunks 等结果数组",
            )
        val hits = ArrayList<RemoteHit>(list.size)
        list.forEachIndexed { index, raw ->
            val item = raw as? Map<*, *> ?: return@forEachIndexed
            val content = genericText(item) ?: return@forEachIndexed
            val documentName = genericDocumentName(item) ?: UNKNOWN_DOCUMENT
            val remoteId = firstNonBlankString(item["id"], item["chunk_id"], item["document_id"])
                ?: index.toString()
            val chunkIndex = (
                intValue(firstPresent(item, "chunkIndex", "chunk_index", "position", "seq")) ?: index
                ).coerceAtLeast(0)
            val score = normalizeScore(
                doubleValue(firstPresent(item, "score", "similarity", "relevance", "confidence")),
            )
            hits.add(
                RemoteHit(
                    remoteId = remoteId,
                    documentName = documentName,
                    chunkIndex = chunkIndex,
                    text = content,
                    score = score,
                ),
            )
        }
        return hits
    }

    // -------------------------------------------------------------- ZHIYUAN

    /**
     * 解析知渊 `/api/kbs` 返回的 `{"items":[{"id","name",...}]}`；供客户端把名称解析为 kb_id。
     *
     * @throws IllegalArgumentException JSON 非法、缺少 items 或返回错误 payload
     */
    fun parseZhiyuanKbs(json: String): List<RemoteKbRef> {
        val root = parseObject(json, "知渊")
        payloadError(root)?.let { throw IllegalArgumentException("知渊返回错误：$it") }
        val items = root["items"] as? List<*>
            ?: ((root["data"] as? Map<*, *>)?.get("items") as? List<*>)
            ?: run {
                val detail = firstNonBlankString(root["message"], root["msg"])
                if (detail != null) throw IllegalArgumentException("知渊返回错误：$detail")
                throw IllegalArgumentException("知渊响应格式错误：缺少 items 数组")
            }
        return items.mapNotNull { raw ->
            val item = raw as? Map<*, *> ?: return@mapNotNull null
            val id = firstNonBlankString(item["id"], item["kb_id"]) ?: return@mapNotNull null
            val name = firstNonBlankString(item["name"], item["title"]) ?: id
            RemoteKbRef(id, name)
        }
    }

    /** 解析知渊 `/api/search` 返回的 `{"query","took_ms","results":[{chunk_id,doc_title,seq,content,score}]}`。 */
    private fun parseZhiyuan(json: String): List<RemoteHit> {
        val root = parseObject(json, "知渊")
        payloadError(root)?.let { throw IllegalArgumentException("知渊返回错误：$it") }
        val results = root["results"] as? List<*> ?: run {
            val detail = firstNonBlankString(root["message"], root["msg"])
            if (detail != null) throw IllegalArgumentException("知渊返回错误：$detail")
            throw IllegalArgumentException("知渊响应格式错误：缺少 results 数组")
        }
        val hits = ArrayList<RemoteHit>(results.size)
        results.forEachIndexed { index, raw ->
            val item = raw as? Map<*, *> ?: return@forEachIndexed
            val content = firstNonBlankText(item["content"], item["snippet"]) ?: return@forEachIndexed
            val documentName = firstNonBlankString(
                item["doc_title"],
                item["docTitle"],
                item["title"],
                item["docName"],
            ) ?: UNKNOWN_DOCUMENT
            val remoteId = firstNonBlankString(item["chunk_id"], item["chunkId"], item["id"], item["doc_id"])
                ?: index.toString()
            val chunkIndex = (intValue(item["seq"]) ?: index).coerceAtLeast(0)
            val score = normalizeScore(doubleValue(item["score"]))
            hits.add(RemoteHit(remoteId, documentName, chunkIndex, content, score))
        }
        return hits
    }

    /** 通用接口结果数组的查找顺序：顶层 results/hits/chunks → data 数组 → data.list/results/hits/chunks。 */
    private fun findGenericList(root: Map<*, *>): List<*>? {
        for (key in listOf("results", "hits", "chunks")) {
            val value = root[key]
            if (value is List<*>) return value
        }
        when (val data = root["data"]) {
            is List<*> -> return data
            is Map<*, *> -> {
                for (key in listOf("list", "results", "hits", "chunks")) {
                    val value = data[key]
                    if (value is List<*>) return value
                }
            }
            else -> Unit
        }
        return null
    }

    private fun genericText(item: Map<*, *>): String? {
        firstNonBlankText(item["content"], item["text"], item["chunk"])?.let { return it }
        val segment = item["segment"] as? Map<*, *>
        firstNonBlankText(segment?.get("content"))?.let { return it }
        val question = (item["q"] as? String)?.trim().orEmpty()
        val answer = (item["a"] as? String)?.trim().orEmpty()
        val joined = listOf(question, answer).filter { it.isNotEmpty() }.joinToString("\n")
        return joined.ifEmpty { null }
    }

    private fun genericDocumentName(item: Map<*, *>): String? {
        val direct = firstNonBlankString(
            item["documentName"],
            item["document_name"],
            item["docName"],
            item["doc_title"],
            item["docTitle"],
            item["title"],
            item["sourceName"],
        )
        if (direct != null) return direct
        val document = item["document"] as? Map<*, *>
        return firstNonBlankString(document?.get("title"), document?.get("name"))
    }

    // ---------------------------------------------------------------- helpers

    /** 提取非 2xx 响应体的简短错误摘要（优先 JSON 的 message/error 字段，单行、最长 160 字）。 */
    internal fun errorSummary(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val message = runCatching {
            val parsed = MiniJson.parse(trimmed) as? Map<*, *>
            parsed?.let { payloadError(it) ?: nestedErrorMessage(it["error"]) }
        }.getOrNull()
        val raw = message?.takeIf { it.isNotBlank() } ?: trimmed
        val singleLine = raw.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length <= MAX_ERROR_SUMMARY) {
            singleLine
        } else {
            singleLine.take(MAX_ERROR_SUMMARY - 1) + "…"
        }
    }

    /** 通用错误 payload 识别：`success=false` 或非空 `error` 字段；正常返回 null。 */
    private fun payloadError(root: Map<*, *>): String? {
        val success = root["success"]
        val failed = success == false ||
            (success is String && success.trim().equals("false", ignoreCase = true))
        if (failed) {
            return firstNonBlankString(
                root["message"],
                root["msg"],
                nestedErrorMessage(root["error"]),
                root["detail"],
                root["error"],
            ) ?: "请求失败"
        }
        val error = root["error"]
        if (error == null || error == false) return null
        if (error is String && error.isBlank()) return null
        if (error is Number && error.toDouble() == 0.0) return null
        if (error is Map<*, *> && error.isEmpty()) return null
        if (error is List<*> && error.isEmpty()) return null
        return firstNonBlankString(
            nestedErrorMessage(error),
            error,
            root["message"],
            root["msg"],
            root["detail"],
        ) ?: "请求失败"
    }

    private fun nestedErrorMessage(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Map<*, *> -> firstNonBlankString(
            value["message"],
            value["msg"],
            value["detail"],
            value["error"],
            value["code"],
        )
        is List<*> -> value.firstNotNullOfOrNull { nestedErrorMessage(it) }
        else -> null
    }

    private fun parseObject(json: String, label: String): Map<*, *> {
        val parsed = try {
            MiniJson.parse(json)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$label 响应解析失败：${e.message ?: "不是合法的 JSON"}")
        }
        return parsed as? Map<*, *>
            ?: throw IllegalArgumentException("$label 响应解析失败：顶层应为 JSON 对象")
    }

    private fun stripTrailingSlash(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] == '/') end--
        return url.substring(0, end)
    }

    /** trim、校验（http/https、主机、端口）并返回 trim 后的地址；非法抛 [IllegalArgumentException]。 */
    private fun requireHttpUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("baseUrl 不能为空")
        val lower = trimmed.lowercase(Locale.ROOT)
        val prefix = when {
            lower.startsWith("https://") -> "https://"
            lower.startsWith("http://") -> "http://"
            else -> throw IllegalArgumentException("baseUrl 必须以 http:// 或 https:// 开头")
        }
        if (trimmed.any { it.isWhitespace() }) {
            throw IllegalArgumentException("baseUrl 不能包含空白字符")
        }
        val rest = trimmed.substring(prefix.length)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) throw IllegalArgumentException("baseUrl 缺少主机名")
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) throw IllegalArgumentException("baseUrl 缺少主机名")
        var host = hostPort
        var port = ""
        val bracketed = hostPort.startsWith("[")
        if (bracketed) {
            val close = hostPort.indexOf(']')
            if (close <= 1) throw IllegalArgumentException("baseUrl 主机名不合法")
            host = hostPort.substring(1, close)
            val tail = hostPort.substring(close + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) throw IllegalArgumentException("baseUrl 主机名不合法")
                port = tail.substring(1)
            }
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1)
            }
        }
        if (host.isEmpty() || host.any { it.isWhitespace() }) {
            throw IllegalArgumentException("baseUrl 缺少主机名")
        }
        if (!bracketed && (host.contains(':') || host.contains('[') || host.contains(']'))) {
            throw IllegalArgumentException("baseUrl 主机名不合法")
        }
        if (port.isNotEmpty()) {
            val portNumber = port.toIntOrNull()
            if (portNumber == null || portNumber !in 1..65535) {
                throw IllegalArgumentException("baseUrl 端口不合法")
            }
        }
        return trimmed
    }

    private fun sanitizeKey(raw: String?): String? {
        val cleaned = raw?.replace("\r", "")?.replace("\n", "")?.trim().orEmpty()
        return cleaned.ifEmpty { null }
    }

    private fun stringValue(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Number -> value.toString()
        else -> null
    }

    /** 取第一个非空白字符串/数字的文本形式（用于文档名、id 等）。 */
    private fun firstNonBlankString(vararg values: Any?): String? {
        for (value in values) {
            val text = stringValue(value)
            if (text != null) return text
        }
        return null
    }

    /** 取第一个非空白字符串原文（不裁剪，用于检索正文）。 */
    private fun firstNonBlankText(vararg values: Any?): String? {
        for (value in values) {
            if (value is String && value.isNotBlank()) return value
        }
        return null
    }

    private fun firstPresent(map: Map<*, *>, vararg keys: String): Any? {
        for (key in keys) {
            val value = map[key]
            if (value != null) return value
        }
        return null
    }

    private fun intValue(value: Any?): Int? = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() }?.toInt()
        is String -> value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
        else -> null
    }

    private fun doubleValue(value: Any?): Double? = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() }
        is String -> value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        is Map<*, *> -> doubleValue(value["value"])
        is List<*> -> value.firstNotNullOfOrNull { item ->
            when (item) {
                is Map<*, *> -> doubleValue(item["value"])
                is Number -> item.toDouble().takeIf { it.isFinite() }
                is String -> item.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                else -> null
            }
        }
        else -> null
    }
}
