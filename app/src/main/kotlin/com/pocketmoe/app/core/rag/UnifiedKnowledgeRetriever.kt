package com.pocketmoe.app.core.rag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 单个检索源（本地库或某个远程绑定）本次调用的诊断信息。 */
data class RetrievalSourceStatus(
    val sourceId: String,
    val label: String,
    val kind: String,
    val hitCount: Int,
    val latencyMs: Long,
    val ok: Boolean,
    val error: String? = null,
)

/** 一次统一检索的诊断：耗时、本地/远程命中数、缓存命中与逐源状态。 */
data class RetrievalDiagnostics(
    val latencyMs: Long = 0L,
    val localCount: Int = 0,
    val remoteCount: Int = 0,
    val cacheHit: Boolean = false,
    val sources: List<RetrievalSourceStatus> = emptyList(),
) {
    val remoteFailures: List<RetrievalSourceStatus>
        get() = sources.filter { it.kind != "local" && !it.ok }

    val remoteHitCount: Int
        get() = sources.filter { it.kind != "local" && it.ok }.sumOf { it.hitCount }

    /** 例如「本地 2 · 远程 1（2 个源）」；远程失败时附带失败数。 */
    fun summary(): String = buildString {
        append("本地 ").append(localCount)
        val remoteSources = sources.count { it.kind != "local" && it.ok }
        if (remoteSources > 0) {
            append(" · 远程 ").append(remoteHitCount).append("（").append(remoteSources).append(" 源）")
        }
        if (remoteFailures.isNotEmpty()) {
            append(" · 远程失败 ").append(remoteFailures.size)
        }
        if (cacheHit) append(" · 缓存命中")
        append(" · ").append(latencyMs).append(" ms")
    }

    /** 失败源的简短原因，供状态栏提示；无失败时返回 null。 */
    fun failureNotice(): String? = remoteFailures
        .takeIf { it.isNotEmpty() }
        ?.joinToString("；") { "${it.label.ifBlank { "远程源" }}: ${it.error ?: "失败"}" }
        ?.take(160)
}

/** 统一检索结果：融合后的引用片段 + 诊断。 */
data class RetrievalOutcome(
    val hits: List<RetrievalHit>,
    val diagnostics: RetrievalDiagnostics = RetrievalDiagnostics(),
)

/**
 * 统一检索服务：把一个本地知识库（以及绑定到它上面的远程知识库）合并成一次 Top-K。
 *
 * - 本地：委托 [KnowledgeStore.searchManyTuned]，按 [RetrievalTuning] 的权重/覆盖率/短语/标题分数排序；
 * - 远程：读取 [RemoteKnowledgeStore] 中该本地库的有效绑定，多个远程绑定并行请求，
 *   单个源超时/失败只记录诊断并降级，不影响本地与其它远程源；
 * - 融合：单源时直接保留该源分数并做多样性选择；多源时使用加权 RRF（名次融合）并去重；
 * - 缓存：相同（库集合、查询、topK、调优参数、本地/远程/调优版本）在 TTL 内复用，
 *   避免自动检索与同轮工具调用重复打到远程服务。
 *
 * 应在协程中调用；内部把阻塞的 SQLite / 网络操作放到 [Dispatchers.IO]。
 */
class UnifiedKnowledgeRetriever(
    private val localStore: KnowledgeStore,
    private val remoteStore: RemoteKnowledgeStore,
    private val remoteClient: RemoteKnowledgeClient = RemoteKnowledgeClient(),
    private val tuningStore: RetrievalTuningStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class CacheEntry(
        val createdAt: Long,
        val ttlMs: Long,
        val outcome: RetrievalOutcome,
    )

    private val cache = object : LinkedHashMap<String, CacheEntry>(32, 0.75f, true) {}

    @Suppress("TooGenericExceptionCaught")
    suspend fun retrieve(
        baseIds: Collection<String>,
        query: String,
        topK: Int? = null,
    ): RetrievalOutcome {
        val ids = baseIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val trimmedQuery = query.trim()
        val tuning = withContext(Dispatchers.IO) { tuningStore.load() }.sanitized()
        val k = (topK ?: tuning.topK).coerceIn(1, MAX_FINAL_TOP_K)
        if (ids.isEmpty() || trimmedQuery.isEmpty()) {
            return RetrievalOutcome(emptyList(), RetrievalDiagnostics())
        }
        val startedAt = clock()
        val cacheKey = buildString {
            append(ids.sorted().joinToString(","))
            append('|').append(trimmedQuery.lowercase())
            append('|').append(k)
            append('|').append(tuning.hashCode())
            append('|').append(localStore.revision)
            append('|').append(remoteStore.revision)
            append('|').append(tuningStore.revision)
        }
        readCache(cacheKey)?.let { entry ->
            val now = clock()
            if (now - entry.createdAt <= entry.ttlMs) {
                return entry.outcome.copy(
                    diagnostics = entry.outcome.diagnostics.copy(
                        cacheHit = true,
                        latencyMs = (now - startedAt).coerceAtLeast(0L),
                    ),
                )
            }
            synchronized(cache) { cache.remove(cacheKey) }
        }

        val statuses = ArrayList<RetrievalSourceStatus>()
        val rankedSources = ArrayList<RankedSource>()

        val baseNames: Map<String, String> = try {
            withContext(Dispatchers.IO) {
                ids.associateWith { id ->
                    runCatching { localStore.findBase(id)?.name }.getOrNull() ?: id
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            ids.associateWith { it }
        }

        // 1) 本地知识库
        val localStartedAt = System.nanoTime()
        var localHits = emptyList<RetrievalHit>()
        var localOk = true
        var localError: String? = null
        try {
            localHits = withContext(Dispatchers.IO) {
                localStore.searchManyTuned(ids, trimmedQuery, topK = k * 2, tuning = tuning)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            localOk = false
            localError = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        val localMs = elapsedMs(localStartedAt)
        statuses.add(
            RetrievalSourceStatus(
                sourceId = LOCAL_SOURCE_ID,
                label = if (ids.size == 1) baseNames[ids.first()] ?: "本地知识库" else "本地知识库",
                kind = LOCAL_SOURCE_ID,
                hitCount = localHits.size,
                latencyMs = localMs,
                ok = localOk,
                error = localError,
            ),
        )
        if (localHits.isNotEmpty() && localOk) {
            rankedSources.add(RankedSource(LOCAL_SOURCE_ID, tuning.localWeight, localHits))
        }

        // 2) 远程绑定：读取配置与已解密连接（磁盘/Keystore 操作放在 IO）
        val bindings: List<RemoteBinding> = try {
            withContext(Dispatchers.IO) {
                remoteStore.listBindings().filter { it.enabled && it.baseId in ids }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }
        val connectors: Map<String, RemoteConnector> = if (bindings.isEmpty()) {
            emptyMap()
        } else {
            try {
                withContext(Dispatchers.IO) {
                    bindings.map { it.connectorId }.distinct().mapNotNull { connectorId ->
                        runCatching { remoteStore.getConnector(connectorId) }.getOrNull()
                            ?.let { connectorId to it }
                    }.toMap()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyMap()
            }
        }

        // 3) 远程并行检索，单源独立超时与失败隔离
        val remoteResults: List<RemoteAttempt> = if (bindings.isEmpty()) {
            emptyList()
        } else {
            coroutineScope {
                bindings.map { binding ->
                    async(Dispatchers.IO) { retrieveRemote(binding, connectors[binding.connectorId], trimmedQuery) }
                }.awaitAll()
            }
        }

        var remoteHitsTotal = 0
        remoteResults.forEach { attempt ->
            val binding = attempt.binding
            val label = when (val connector = connectors[binding.connectorId]) {
                null -> binding.remoteName.ifBlank { "远程知识库" }
                else -> "${connector.name}·${binding.remoteName.ifBlank { binding.remoteBaseId }}"
            }
            when (val result = attempt.result) {
                is RemoteAttemptResult.Failed -> {
                    statuses.add(
                        RetrievalSourceStatus(
                            sourceId = binding.id,
                            label = label,
                            kind = connectors[binding.connectorId]?.provider?.id ?: "remote",
                            hitCount = 0,
                            latencyMs = attempt.latencyMs,
                            ok = false,
                            error = result.message,
                        ),
                    )
                }
                is RemoteAttemptResult.Ok -> {
                    val connector = connectors[binding.connectorId]
                    val hits = result.response.hits
                        .mapIndexed { index, remote ->
                            RetrievalHit(
                                baseId = binding.baseId,
                                baseName = baseNames[binding.baseId] ?: binding.remoteName.ifBlank { binding.baseId },
                                documentId = buildString {
                                    append("remote:")
                                    append(binding.connectorId)
                                    append(':')
                                    append(binding.remoteBaseId)
                                    append(':')
                                    append(remote.remoteId.ifBlank { index.toString() })
                                },
                                documentName = remote.documentName.ifBlank { binding.remoteName },
                                chunkIndex = remote.chunkIndex.coerceAtLeast(0),
                                text = remote.text,
                                score = (remote.score ?: 0.0).coerceIn(0.0, 1.0),
                                source = connector?.provider?.id ?: "remote",
                                sourceLabel = label,
                            )
                        }
                        .filter { it.text.isNotBlank() }
                    remoteHitsTotal += hits.size
                    statuses.add(
                        RetrievalSourceStatus(
                            sourceId = binding.id,
                            label = label,
                            kind = connector?.provider?.id ?: "remote",
                            hitCount = hits.size,
                            latencyMs = attempt.latencyMs,
                            ok = true,
                        ),
                    )
                    if (hits.isNotEmpty()) {
                        val weight = (tuning.remoteWeight * binding.weight).coerceAtLeast(0.0)
                        if (weight > 0.0) {
                            rankedSources.add(RankedSource("remote:${binding.id}", weight, hits))
                        }
                    }
                }
            }
        }

        // 4) 融合 + 多样性
        val fusedHits = if (rankedSources.isEmpty()) {
            emptyList()
        } else {
            ResultFusion.fuse(rankedSources, k, tuning)
        }
        val diagnostics = RetrievalDiagnostics(
            latencyMs = (clock() - startedAt).coerceAtLeast(0L),
            localCount = localHits.size,
            remoteCount = remoteHitsTotal,
            cacheHit = false,
            sources = statuses,
        )
        val outcome = RetrievalOutcome(fusedHits, diagnostics)
        if (tuning.cacheTtlMs > 0L) {
            putCache(cacheKey, CacheEntry(clock(), tuning.cacheTtlMs, outcome))
        }
        return outcome
    }

    fun clearCache() {
        synchronized(cache) { cache.clear() }
    }

    private suspend fun retrieveRemote(
        binding: RemoteBinding,
        connector: RemoteConnector?,
        query: String,
    ): RemoteAttempt {
        val startedAt = System.nanoTime()
        if (connector == null) {
            return RemoteAttempt(binding, elapsedMs(startedAt), RemoteAttemptResult.Failed("远程服务配置不存在"))
        }
        val timeoutMs = binding.timeoutMs.coerceIn(MIN_REMOTE_TIMEOUT_MS, MAX_REMOTE_TIMEOUT_MS)
        val request = RemoteSearchRequest(
            provider = connector.provider,
            baseUrl = connector.baseUrl,
            apiKey = connector.apiKey,
            remoteBaseId = binding.remoteBaseId,
            query = query,
            topK = binding.topK.coerceIn(1, 20),
            scoreThreshold = binding.scoreThreshold.coerceIn(0.0, 1.0),
            timeoutMs = timeoutMs,
        )
        val result: RemoteAttemptResult = try {
            val finished = withTimeoutOrNull(timeoutMs.toLong()) {
                runCatching { remoteClient.retrieve(request) }.fold(
                    onSuccess = { RemoteAttemptResult.Ok(it) },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        RemoteAttemptResult.Failed(error.message?.takeIf { it.isNotBlank() } ?: "远程检索失败")
                    },
                )
            }
            finished ?: RemoteAttemptResult.Failed("检索超时（${timeoutMs} ms）")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            RemoteAttemptResult.Failed(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
        }
        return RemoteAttempt(binding, elapsedMs(startedAt), result)
    }

    private fun readCache(key: String): CacheEntry? = synchronized(cache) { cache[key] }

    private fun putCache(key: String, entry: CacheEntry) {
        synchronized(cache) {
            cache[key] = entry
            while (cache.size > MAX_CACHE_ENTRIES) {
                val eldest = cache.entries.iterator()
                if (!eldest.hasNext()) break
                eldest.next()
                eldest.remove()
            }
        }
    }

    private fun elapsedMs(startedAtNanos: Long): Long =
        ((System.nanoTime() - startedAtNanos) / 1_000_000L).coerceAtLeast(0L)

    private sealed class RemoteAttemptResult {
        data class Ok(val response: RemoteSearchResponse) : RemoteAttemptResult()
        data class Failed(val message: String) : RemoteAttemptResult()
    }

    private data class RemoteAttempt(
        val binding: RemoteBinding,
        val latencyMs: Long,
        val result: RemoteAttemptResult,
    )

    private companion object {
        const val LOCAL_SOURCE_ID = "local"
        const val MAX_FINAL_TOP_K = 20
        const val MIN_REMOTE_TIMEOUT_MS = 1_000
        const val MAX_REMOTE_TIMEOUT_MS = 30_000
        const val MAX_CACHE_ENTRIES = 32
    }
}
