package com.pocketmoe.app.core.rag

import com.pocketmoe.app.core.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * RemoteKnowledgeProtocol / RemoteKnowledgeClient / UrlConnectionHttpTransport 的 JVM 单测。
 * 不依赖 Android Context（RemoteKnowledgeStore 的 AndroidKeyStore 逻辑不在 JVM 单测范围内）。
 */
class RemoteKnowledgeProtocolTest {

    // ------------------------------------------------------------ helpers

    private fun request(
        provider: RemoteProvider = RemoteProvider.GENERIC,
        baseUrl: String = "https://kb.example.com/search",
        apiKey: String? = "secret-key",
        remoteBaseId: String = "dataset-1",
        query: String = "什么是知识库",
        topK: Int = 6,
        scoreThreshold: Double = 0.2,
        timeoutMs: Int = 8000,
    ): RemoteSearchRequest = RemoteSearchRequest(
        provider = provider,
        baseUrl = baseUrl,
        apiKey = apiKey,
        remoteBaseId = remoteBaseId,
        query = query,
        topK = topK,
        scoreThreshold = scoreThreshold,
        timeoutMs = timeoutMs,
    )

    private fun bodyOf(spec: HttpSpec): Map<*, *> =
        MiniJson.parse(requireNotNull(spec.body) { "请求体不应为空" }) as Map<*, *>

    private fun expectIae(contains: String? = null, block: () -> Unit): IllegalArgumentException {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            if (contains != null) {
                assertTrue(
                    "异常消息应包含「$contains」，实际：${e.message}",
                    e.message.orEmpty().contains(contains),
                )
            }
            return e
        }
        throw AssertionError("应抛出 IllegalArgumentException")
    }

    private fun expectRemoteKnowledgeException(block: () -> Any?): RemoteKnowledgeException =
        try {
            block()
            throw AssertionError("应抛出 RemoteKnowledgeException")
        } catch (e: RemoteKnowledgeException) {
            e
        }

    private class FakeTransport(private val responder: (HttpSpec) -> HttpResponse) : HttpTransport {
        val specs = ArrayList<HttpSpec>()
        override fun execute(spec: HttpSpec): HttpResponse {
            specs.add(spec)
            return responder(spec)
        }
    }

    // ------------------------------------------------------------ provider

    @Test
    fun providerFromIdMapsKnownIdsAndFallsBackToGeneric() {
        assertEquals(RemoteProvider.GENERIC, RemoteProvider.fromId(null))
        assertEquals(RemoteProvider.GENERIC, RemoteProvider.fromId(""))
        assertEquals(RemoteProvider.GENERIC, RemoteProvider.fromId("   "))
        assertEquals(RemoteProvider.GENERIC, RemoteProvider.fromId("unknown-provider"))
        assertEquals(RemoteProvider.GENERIC, RemoteProvider.fromId("generic"))
        assertEquals(RemoteProvider.DIFY, RemoteProvider.fromId("dify"))
        assertEquals(RemoteProvider.DIFY, RemoteProvider.fromId("  DiFy  "))
        assertEquals(RemoteProvider.FASTGPT, RemoteProvider.fromId("fastgpt"))
        assertEquals(RemoteProvider.RAGFLOW, RemoteProvider.fromId("RAGFLOW"))
        assertEquals(RemoteProvider.ZHIYUAN, RemoteProvider.fromId("zhiyuan"))
        assertEquals(RemoteProvider.ZHIYUAN, RemoteProvider.fromId(" ZHIYUAN "))
        assertEquals(
            listOf("generic", "dify", "fastgpt", "ragflow", "zhiyuan"),
            RemoteProvider.entries.map { it.id },
        )
        assertEquals("通用 HTTP JSON", RemoteProvider.GENERIC.label)
        assertEquals("知渊 ZHIYUAN", RemoteProvider.ZHIYUAN.label)
    }

    // ----------------------------------------------------------- zhiyuan

    @Test
    fun zhiyuanEndpointNormalizesRootAndPastedApiPaths() {
        val expected = "http://192.168.5.2:18760/api/search"
        assertEquals(
            expected,
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.ZHIYUAN, "http://192.168.5.2:18760", "kb_default"),
        )
        assertEquals(
            expected,
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.ZHIYUAN, " http://192.168.5.2:18760/ ", "默认知识库"),
        )
        assertEquals(
            expected,
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.ZHIYUAN, "http://192.168.5.2:18760/api/search/", "kb_default"),
        )
        assertEquals(
            expected,
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.ZHIYUAN, "http://192.168.5.2:18760/api/kbs", "kb_default"),
        )
        assertEquals(
            "http://192.168.5.2:18760/proxy/api/search",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.ZHIYUAN, "http://192.168.5.2:18760/proxy/api/search", "kb_default"),
        )
    }

    @Test
    fun zhiyuanRequestUsesKbIdQueryAndTopKWithoutThreshold() {
        val spec = RemoteKnowledgeProtocol.buildRequest(
            request(
                provider = RemoteProvider.ZHIYUAN,
                baseUrl = "http://192.168.5.2:18760",
                remoteBaseId = "kb_work",
                query = "周报模板",
                topK = 4,
                scoreThreshold = 0.2,
            ),
        )
        assertEquals("POST", spec.method)
        assertEquals("http://192.168.5.2:18760/api/search", spec.url)
        assertEquals("Bearer secret-key", spec.headers["Authorization"])
        val body = bodyOf(spec)
        assertEquals("kb_work", body["kb_id"])
        assertEquals("周报模板", body["query"])
        assertEquals(4L, body["top_k"])
        assertFalse(body.containsKey("score_threshold"))
        assertFalse(body.containsKey("knowledge_base_id"))

        val emptyKb = bodyOf(
            RemoteKnowledgeProtocol.buildRequest(
                request(provider = RemoteProvider.ZHIYUAN, baseUrl = "http://192.168.5.2:18760", remoteBaseId = ""),
            ),
        )
        assertEquals("kb_default", emptyKb["kb_id"])
    }

    @Test
    fun parsesZhiyuanSearchResultsAndErrors() {
        val json = """
            {"query":"周报模板","took_ms":12,"results":[
              {"chunk_id":7,"doc_id":"doc1","doc_title":"部署手册","heading":"绑定","seq":2,"content":"正文内容","snippet":"摘要","score":0.73},
              {"chunk_id":8,"doc_title":"其他文档","seq":3,"content":"第二段","score":0.5}
            ]}
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.ZHIYUAN, json)
        assertEquals(2, hits.size)
        assertEquals("7", hits[0].remoteId)
        assertEquals("部署手册", hits[0].documentName)
        assertEquals(2, hits[0].chunkIndex)
        assertEquals("正文内容", hits[0].text)
        assertEquals(0.73, hits[0].score!!, 1e-9)
        assertEquals("其他文档", hits[1].documentName)
        assertEquals(3, hits[1].chunkIndex)

        assertEquals(
            emptyList<RemoteHit>(),
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.ZHIYUAN, """{"query":"x","took_ms":0,"results":[]}"""),
        )
        expectIae("知识库不存在") {
            RemoteKnowledgeProtocol.parseHits(
                RemoteProvider.ZHIYUAN,
                """{"error":{"code":"not_found","message":"知识库不存在"}}""",
            )
        }
        expectIae("results") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.ZHIYUAN, """{"query":"x","took_ms":0}""")
        }
        expectIae("知渊") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.ZHIYUAN, "not json")
        }
    }

    @Test
    fun parsesZhiyuanKbListAndErrors() {
        val kbs = RemoteKnowledgeProtocol.parseZhiyuanKbs(
            """{"items":[{"id":"kb_default","name":"默认知识库","doc_count":2},{"id":"kb_work","name":"工作"}]}""",
        )
        assertEquals(
            listOf(RemoteKbRef("kb_default", "默认知识库"), RemoteKbRef("kb_work", "工作")),
            kbs,
        )
        expectIae("items") { RemoteKnowledgeProtocol.parseZhiyuanKbs("""{"ok":true}""") }
        expectIae("知渊") { RemoteKnowledgeProtocol.parseZhiyuanKbs("[]") }
        expectIae("鉴权失败") {
            RemoteKnowledgeProtocol.parseZhiyuanKbs("""{"error":{"code":"unauthorized","message":"鉴权失败"}}""")
        }
    }

    @Test
    fun genericParserSupportsZhiyuanStyleDocTitleAndSeq() {
        val hits = RemoteKnowledgeProtocol.parseHits(
            RemoteProvider.GENERIC,
            """{"results":[{"chunk_id":"c1","doc_title":"知渊文档","seq":3,"content":"正文","score":0.5}]}""",
        )
        assertEquals("知渊文档", hits.single().documentName)
        assertEquals(3, hits.single().chunkIndex)
    }

    // ------------------------------------------------------------------ url

    @Test
    fun normalizeBaseUrlTrimsStripsTrailingSlashesAndKeepsPath() {
        assertEquals(
            "https://kb.example.com/v1",
            RemoteKnowledgeProtocol.normalizeBaseUrl("  https://kb.example.com/v1///  "),
        )
        assertEquals(
            "http://127.0.0.1:8080",
            RemoteKnowledgeProtocol.normalizeBaseUrl("http://127.0.0.1:8080/"),
        )
        assertEquals(
            "https://kb.example.com/api/core",
            RemoteKnowledgeProtocol.normalizeBaseUrl("https://kb.example.com/api/core/"),
        )
    }

    @Test
    fun normalizeBaseUrlRejectsBlankAndNonHttpUrls() {
        val badUrls = listOf(
            "",
            "   ",
            "ftp://example.com",
            "example.com/kb",
            "//example.com/kb",
            "http://",
            "https:///path",
            "https://example.com:99999",
            "http://exa mple.com/kb",
        )
        for (bad in badUrls) {
            val error = expectIae { RemoteKnowledgeProtocol.normalizeBaseUrl(bad) }
            assertTrue("非法 baseUrl [$bad] 应有可读原因", !error.message.isNullOrBlank())
        }
    }

    @Test
    fun endpointForBuildsProviderSpecificUrls() {
        val difyId = "kb/知识 2"
        assertEquals(
            "https://dify.example.com/v1/datasets/${URLEncoder.encode(difyId, "UTF-8")}/retrieve",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.DIFY, " https://dify.example.com/v1/// ", difyId),
        )
        assertEquals(
            "https://dify.example.com/v1/datasets/kb%2F%E7%9F%A5%E8%AF%86+2/retrieve",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.DIFY, "https://dify.example.com/v1", difyId),
        )
        assertEquals(
            "https://fastgpt.example.com/api/core/dataset/searchTest",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.FASTGPT, "https://fastgpt.example.com/", "ds-1"),
        )
        assertEquals(
            "https://ragflow.example.com/api/v1/retrieval",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.RAGFLOW, "https://ragflow.example.com/", "kb-1"),
        )
        // GENERIC 的 baseUrl 即完整检索地址：不追加路径、保留末尾斜杠与查询串。
        assertEquals(
            "https://generic.example.com/search/?token=abc",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.GENERIC, " https://generic.example.com/search/?token=abc ", "ignored"),
        )
        assertEquals(
            "https://generic.example.com/search/",
            RemoteKnowledgeProtocol.endpointFor(RemoteProvider.GENERIC, "https://generic.example.com/search/", ""),
        )
    }

    // -------------------------------------------------------- buildRequest

    @Test
    fun difyRequestUsesRetrieveEndpointBearerAndRetrievalModel() {
        val spec = RemoteKnowledgeProtocol.buildRequest(
            request(
                provider = RemoteProvider.DIFY,
                baseUrl = "https://dify.example.com/v1/",
                apiKey = "dify-key",
                remoteBaseId = "dataset-1",
                query = "如何备份",
                topK = 4,
                scoreThreshold = 0.35,
                timeoutMs = 6000,
            ),
        )
        assertEquals("POST", spec.method)
        assertEquals("https://dify.example.com/v1/datasets/dataset-1/retrieve", spec.url)
        assertEquals("application/json", spec.headers["Accept"])
        assertEquals("application/json; charset=utf-8", spec.headers["Content-Type"])
        assertEquals("PocketAI/1.0", spec.headers["User-Agent"])
        assertEquals("Bearer dify-key", spec.headers["Authorization"])
        assertEquals(6000, spec.timeoutMs)
        val body = bodyOf(spec)
        assertEquals("如何备份", body["query"])
        val model = body["retrieval_model"] as Map<*, *>
        assertEquals("hybrid_search", model["search_method"])
        assertEquals(false, model["reranking_enable"])
        assertEquals(4L, model["top_k"])
        assertEquals(true, model["score_threshold_enabled"])
        assertEquals(0.35, (model["score_threshold"] as Number).toDouble(), 1e-9)
    }

    @Test
    fun difyRequestOmitsAuthorizationWithoutKeyAndDisablesZeroThreshold() {
        val spec = RemoteKnowledgeProtocol.buildRequest(
            request(provider = RemoteProvider.DIFY, apiKey = null, scoreThreshold = 0.0),
        )
        assertFalse(spec.headers.containsKey("Authorization"))
        val model = bodyOf(spec)["retrieval_model"] as Map<*, *>
        assertEquals(false, model["score_threshold_enabled"])
        assertEquals(0.0, (model["score_threshold"] as Number).toDouble(), 0.0)

        val blankKey = RemoteKnowledgeProtocol.buildRequest(
            request(provider = RemoteProvider.DIFY, apiKey = "   "),
        )
        assertFalse(blankKey.headers.containsKey("Authorization"))
    }

    @Test
    fun fastGptRequestUsesSearchTestEndpointAndFlatBody() {
        val spec = RemoteKnowledgeProtocol.buildRequest(
            request(
                provider = RemoteProvider.FASTGPT,
                baseUrl = "https://fastgpt.example.com/",
                apiKey = "fg-key",
                remoteBaseId = "ds-42",
                query = "报销流程",
                topK = 3,
                scoreThreshold = 0.5,
                timeoutMs = 4000,
            ),
        )
        assertEquals("POST", spec.method)
        assertEquals("https://fastgpt.example.com/api/core/dataset/searchTest", spec.url)
        assertEquals("Bearer fg-key", spec.headers["Authorization"])
        assertEquals("application/json", spec.headers["Accept"])
        assertEquals("application/json; charset=utf-8", spec.headers["Content-Type"])
        assertEquals("PocketAI/1.0", spec.headers["User-Agent"])
        assertEquals(4000, spec.timeoutMs)
        val body = bodyOf(spec)
        assertEquals("ds-42", body["datasetId"])
        assertEquals("报销流程", body["text"])
        assertEquals(3L, body["limit"])
        assertEquals(0.5, (body["similarity"] as Number).toDouble(), 1e-9)
        assertEquals("mixedRecall", body["searchMode"])
        assertEquals(false, body["usingReRank"])
        assertEquals(false, body["datasetSearchUsingExtensionQuery"])
        assertEquals(true, body["datasetSearchUsingEmbedding"])
        assertEquals(
            setOf(
                "datasetId", "text", "limit", "similarity", "searchMode",
                "usingReRank", "datasetSearchUsingExtensionQuery", "datasetSearchUsingEmbedding",
            ),
            body.keys,
        )
    }

    @Test
    fun ragflowRequestUsesRetrievalEndpointAndBody() {
        val spec = RemoteKnowledgeProtocol.buildRequest(
            request(
                provider = RemoteProvider.RAGFLOW,
                baseUrl = "https://ragflow.example.com/",
                apiKey = "rf-key",
                remoteBaseId = "kb-7",
                query = "部署步骤",
                topK = 5,
                scoreThreshold = 0.25,
                timeoutMs = 9000,
            ),
        )
        assertEquals("POST", spec.method)
        assertEquals("https://ragflow.example.com/api/v1/retrieval", spec.url)
        assertEquals("Bearer rf-key", spec.headers["Authorization"])
        assertEquals(9000, spec.timeoutMs)
        val body = bodyOf(spec)
        assertEquals("部署步骤", body["question"])
        assertEquals(listOf("kb-7"), body["dataset_ids"])
        assertEquals(1L, body["page"])
        assertEquals(5L, body["page_size"])
        assertEquals(5L, body["top_k"])
        assertEquals(0.25, (body["similarity_threshold"] as Number).toDouble(), 1e-9)
        assertEquals(0.3, (body["vector_similarity_weight"] as Number).toDouble(), 1e-9)
        assertEquals(false, body["highlight"])
    }

    @Test
    fun genericRequestPostsToFullUrlAndOmitsEmptyKnowledgeBaseId() {
        val withId = RemoteKnowledgeProtocol.buildRequest(
            request(
                provider = RemoteProvider.GENERIC,
                baseUrl = "https://api.example.com/v1/search/?channel=kb",
                apiKey = "gen-key",
                remoteBaseId = "kb-9",
                query = "退款政策",
                topK = 2,
                scoreThreshold = 0.1,
                timeoutMs = 3000,
            ),
        )
        assertEquals("POST", withId.method)
        assertEquals("https://api.example.com/v1/search/?channel=kb", withId.url)
        assertEquals("Bearer gen-key", withId.headers["Authorization"])
        assertEquals("application/json", withId.headers["Accept"])
        assertEquals("application/json; charset=utf-8", withId.headers["Content-Type"])
        assertEquals("PocketAI/1.0", withId.headers["User-Agent"])
        assertEquals(3000, withId.timeoutMs)
        val body = bodyOf(withId)
        assertEquals("退款政策", body["query"])
        assertEquals("kb-9", body["knowledge_base_id"])
        assertEquals(2L, body["top_k"])
        assertEquals(0.1, (body["score_threshold"] as Number).toDouble(), 1e-9)

        val withoutId = RemoteKnowledgeProtocol.buildRequest(
            request(provider = RemoteProvider.GENERIC, apiKey = null, remoteBaseId = "  ", topK = 5),
        )
        assertFalse(bodyOf(withoutId).containsKey("knowledge_base_id"))
        assertFalse(withoutId.headers.containsKey("Authorization"))
        assertEquals("https://kb.example.com/search", withoutId.url)
    }

    @Test
    fun buildRequestRejectsMissingRemoteBaseIdForNonGenericProviders() {
        for (provider in listOf(RemoteProvider.DIFY, RemoteProvider.FASTGPT, RemoteProvider.RAGFLOW)) {
            expectIae("远程知识库 ID") {
                RemoteKnowledgeProtocol.buildRequest(request(provider = provider, remoteBaseId = "  "))
            }
        }
        expectIae("baseUrl") {
            RemoteKnowledgeProtocol.buildRequest(request(provider = RemoteProvider.DIFY, baseUrl = "ftp://dify.example.com"))
        }
        // GENERIC 允许空的 remoteBaseId
        assertEquals(
            "https://kb.example.com/search",
            RemoteKnowledgeProtocol.buildRequest(request(provider = RemoteProvider.GENERIC, remoteBaseId = "")).url,
        )
    }

    // ------------------------------------------------- Dify parseHits

    @Test
    fun parseDifyHitsNormalizesSegmentsAndFallbacks() {
        val json = """
            {
              "query": "知识库",
              "records": [
                {
                  "segment": {"id": "seg-1", "content": "本地文档可以绑定远程知识库。", "position": 3, "document": {"name": "使用手册.md"}},
                  "score": 0.87
                },
                {
                  "segment": {"content": "没有 id 和 position 的片段", "position": 1, "document": {"name": "FAQ"}},
                  "score": 0.5
                },
                {
                  "segment": {"id": "seg-3", "content": "缺失 position 时用条目序号", "document": {}},
                  "score": 50
                },
                {"segment": {"id": "blank", "content": "   "}},
                "not-an-object"
              ]
            }
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, json)
        assertEquals(3, hits.size)
        assertEquals(RemoteHit("seg-1", "使用手册.md", 2, "本地文档可以绑定远程知识库。", 0.87), hits[0])
        assertEquals("1", hits[1].remoteId)
        assertEquals("FAQ", hits[1].documentName)
        assertEquals(0, hits[1].chunkIndex)
        assertEquals(0.5, hits[1].score!!, 1e-9)
        assertEquals("seg-3", hits[2].remoteId)
        assertEquals(2, hits[2].chunkIndex)
        assertEquals("未知文档", hits[2].documentName)
        assertEquals(0.5, hits[2].score!!, 1e-9)
    }

    @Test
    fun parseDifyHandlesEmptyResultAndErrorPayloads() {
        assertEquals(emptyList<RemoteHit>(), RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, """{"records":[]}"""))
        val error = expectIae("query 不能为空") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, """{"code":"invalid_param","message":"query 不能为空","status":400}""")
        }
        assertTrue(error.message!!.contains("Dify"))
        expectIae("Dify") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, "<html>bad gateway</html>") }
        expectIae("records") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, """{"records":"oops"}""") }
        expectIae("Dify") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.DIFY, "[]") }
    }

    // ------------------------------------------------- FastGPT parseHits

    @Test
    fun parseFastGptHitsSupportsQaFieldsAndArrayScores() {
        val json = """
            {
              "code": 200,
              "statusText": "",
              "message": "",
              "data": {
                "list": [
                  {"id":"chunk-1","q":"如何重置密码？","a":"在设置页点击重置。","sourceName":"账号手册.pdf","score":[{"type":"rrf","value":0.92}]},
                  {"q":"只有问题的条目","collectionName":"FAQ","score":0.4},
                  {"content":"只有内容的条目","score":"75"},
                  {"id":"empty","q":"   ","a":""},
                  null
                ]
              }
            }
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, json)
        assertEquals(3, hits.size)
        assertEquals(RemoteHit("chunk-1", "账号手册.pdf", 0, "在设置页点击重置。", 0.92), hits[0])
        assertEquals("1", hits[1].remoteId)
        assertEquals("FAQ", hits[1].documentName)
        assertEquals(1, hits[1].chunkIndex)
        assertEquals("只有问题的条目", hits[1].text)
        assertEquals(0.4, hits[1].score!!, 1e-9)
        assertEquals("只有内容的条目", hits[2].text)
        assertEquals("未知文档", hits[2].documentName)
        assertEquals(2, hits[2].chunkIndex)
        assertEquals(0.75, hits[2].score!!, 1e-9)
    }

    @Test
    fun parseFastGptEmptyResultIsEmptyList() {
        assertEquals(
            emptyList<RemoteHit>(),
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"code":200,"data":{"list":[]}}"""),
        )
        assertEquals(
            emptyList<RemoteHit>(),
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"code":"200","data":{"list":[]}}"""),
        )
    }

    @Test
    fun parseFastGptNon200CodeThrowsWithMessage() {
        val error = expectIae("额度不足") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"code":500,"message":"额度不足","data":null}""")
        }
        assertTrue(error.message!!.contains("500"))
        expectIae("额度不足") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"code":400,"message":"额度不足"}""")
        }
        expectIae("缺少 code") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"data":{"list":[]}}""") }
        expectIae("data.list") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, """{"code":200,"data":{}}""") }
        expectIae("FastGPT") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.FASTGPT, "not json") }
    }

    // ------------------------------------------------- RAGFlow parseHits

    @Test
    fun parseRagflowHitsNormalizesChunks() {
        val json = """
            {
              "code": 0,
              "data": {
                "chunks": [
                  {"chunk_id":"rf-1","content":"RAGFlow 第一条内容","document_keyword":"运维手册.docx","similarity":0.81,"position":4},
                  {"id":"rf-2","content":"第二条内容","docnm_kwd":"FAQ.md","similarity":45},
                  {"content":"第三条内容","document_name":"guide.txt"},
                  {"content":"   "}
                ],
                "total": 4
              }
            }
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, json)
        assertEquals(3, hits.size)
        assertEquals(RemoteHit("rf-1", "运维手册.docx", 3, "RAGFlow 第一条内容", 0.81), hits[0])
        assertEquals("rf-2", hits[1].remoteId)
        assertEquals("FAQ.md", hits[1].documentName)
        assertEquals(1, hits[1].chunkIndex)
        assertEquals(0.45, hits[1].score!!, 1e-9)
        assertEquals("2", hits[2].remoteId)
        assertEquals("guide.txt", hits[2].documentName)
        assertEquals(2, hits[2].chunkIndex)
        assertNull(hits[2].score)
    }

    @Test
    fun parseRagflowEmptyAndErrorCode() {
        assertEquals(
            emptyList<RemoteHit>(),
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, """{"code":0,"data":{"chunks":[]}}"""),
        )
        val error = expectIae("数据集不存在") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, """{"code":102,"message":"数据集不存在","data":null}""")
        }
        assertTrue(error.message!!.contains("102"))
        expectIae("RAGFlow") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, """{"data":{"chunks":[]}}""") }
        expectIae("RAGFlow") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, "{oops") }
        expectIae("data.chunks") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.RAGFLOW, """{"code":0,"data":{}}""") }
    }

    // --------------------------------------------------- Generic parseHits

    @Test
    fun parseGenericAcceptsAllSupportedEnvelopeShapes() {
        val entry = """{"content":"片段内容","document_name":"doc.md","score":0.9}"""
        val envelopes = listOf(
            """{"results":[$entry]}""",
            """{"hits":[$entry]}""",
            """{"chunks":[$entry]}""",
            """{"data":[$entry]}""",
            """{"data":{"list":[$entry]}}""",
            """{"data":{"results":[$entry]}}""",
            """{"data":{"hits":[$entry]}}""",
            """{"data":{"chunks":[$entry]}}""",
        )
        for (envelope in envelopes) {
            val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, envelope)
            assertEquals("解析失败: $envelope", 1, hits.size)
            assertEquals("片段内容", hits[0].text)
            assertEquals("doc.md", hits[0].documentName)
            assertEquals(0.9, hits[0].score!!, 1e-9)
        }
        val empties = listOf(
            """{"results":[]}""",
            """{"hits":[],"success":true}""",
            """{"chunks":[]}""",
            """{"data":[]}""",
            """{"data":{"list":[]}}""",
            """{"success":true,"data":{"results":[]}}""",
        )
        for (empty in empties) {
            assertEquals("空结果: $empty", emptyList<RemoteHit>(), RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, empty))
        }
    }

    @Test
    fun parseGenericSupportsTextFieldFallbacks() {
        val json = """
            {
              "results": [
                {"id":"a","text":"text 字段","title":"标题A","score":0.9},
                {"id":"b","chunk":"chunk 字段","docName":"docName字段","similarity":80},
                {"id":"c","segment":{"content":"segment.content 字段"},"document":{"title":"doc-title"},"relevance":0.7},
                {"id":"d","q":"问题","a":"答案","document":{"name":"doc-name"},"confidence":0.6},
                {"id":"e","content":"content 优先","text":"不应使用","score":0.5,"documentName":"preferred"},
                {"id":"f","q":"仅问题","sourceName":"source.md"},
                {"id":"g","a":"仅答案"},
                {"id":"h","content":"   "},
                {"id":"i","text":"另一条文档名回退","document_name":"doc_name字段","score":{"value":0.33}}
              ]
            }
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, json)
        assertEquals(8, hits.size)
        assertEquals("text 字段", hits[0].text)
        assertEquals("标题A", hits[0].documentName)
        assertEquals(0.9, hits[0].score!!, 1e-9)
        assertEquals("chunk 字段", hits[1].text)
        assertEquals("docName字段", hits[1].documentName)
        assertEquals(0.8, hits[1].score!!, 1e-9)
        assertEquals("segment.content 字段", hits[2].text)
        assertEquals("doc-title", hits[2].documentName)
        assertEquals(0.7, hits[2].score!!, 1e-9)
        assertEquals("问题\n答案", hits[3].text)
        assertEquals("doc-name", hits[3].documentName)
        assertEquals(0.6, hits[3].score!!, 1e-9)
        assertEquals("content 优先", hits[4].text)
        assertEquals("preferred", hits[4].documentName)
        assertEquals("仅问题", hits[5].text)
        assertEquals("source.md", hits[5].documentName)
        assertNull(hits[5].score)
        assertEquals("仅答案", hits[6].text)
        assertEquals("未知文档", hits[6].documentName)
        assertEquals("另一条文档名回退", hits[7].text)
        assertEquals("doc_name字段", hits[7].documentName)
        assertEquals(0.33, hits[7].score!!, 1e-9)
    }

    @Test
    fun parseGenericSupportsIdAndChunkIndexFallbacks() {
        val json = """
            {
              "hits": [
                {"chunk_id":"c-1","content":"一","chunkIndex":5},
                {"document_id":"d-2","content":"二","chunk_index":"7"},
                {"content":"三","position":2},
                {"id":42,"content":"四","chunkIndex":1.0}
              ]
            }
        """.trimIndent()
        val hits = RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, json)
        assertEquals(listOf("c-1", "d-2", "2", "42"), hits.map { it.remoteId })
        assertEquals(listOf(5, 7, 2, 1), hits.map { it.chunkIndex })
    }

    @Test
    fun parseGenericErrorsOnFailureFlagsAndMalformedPayloads() {
        val failed = expectIae("invalid token") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, """{"success":false,"message":"invalid token","results":[]}""")
        }
        assertTrue(failed.message!!.contains("错误"))

        val errorMap = expectIae("quota exceeded") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, """{"error":{"message":"quota exceeded"},"hits":[]}""")
        }
        assertTrue(errorMap.message!!.contains("错误"))

        val errorString = expectIae("rate limited") {
            RemoteKnowledgeProtocol.parseHits(
                RemoteProvider.GENERIC,
                """{"error":"rate limited","results":[{"content":"不应被解析"}]}""",
            )
        }
        assertTrue(errorString.message!!.contains("错误"))

        // error 为 null / 空串 / false / 空对象不算错误。
        assertEquals(
            1,
            RemoteKnowledgeProtocol.parseHits(
                RemoteProvider.GENERIC,
                """{"error":null,"success":true,"results":[{"content":"ok"}]}""",
            ).size,
        )
        assertEquals(
            1,
            RemoteKnowledgeProtocol.parseHits(
                RemoteProvider.GENERIC,
                """{"error":"","results":[{"content":"ok"}]}""",
            ).size,
        )
        assertEquals(
            1,
            RemoteKnowledgeProtocol.parseHits(
                RemoteProvider.GENERIC,
                """{"error":false,"results":[{"content":"ok"}]}""",
            ).size,
        )

        expectIae("结果数组") {
            RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, """{"success":true,"data":{"other":[]}}""")
        }
        expectIae("通用接口") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, "[1,2,3]") }
        expectIae("通用接口") { RemoteKnowledgeProtocol.parseHits(RemoteProvider.GENERIC, "") }
    }

    // ------------------------------------------------------------ scores

    @Test
    fun normalizeScoreHandlesPassThroughPercentAndClamping() {
        assertNull(RemoteKnowledgeProtocol.normalizeScore(null))
        assertNull(RemoteKnowledgeProtocol.normalizeScore(Double.NaN))
        assertEquals(0.0, RemoteKnowledgeProtocol.normalizeScore(0.0)!!, 0.0)
        assertEquals(0.42, RemoteKnowledgeProtocol.normalizeScore(0.42)!!, 0.0)
        assertEquals(1.0, RemoteKnowledgeProtocol.normalizeScore(1.0)!!, 0.0)
        assertEquals(0.015, RemoteKnowledgeProtocol.normalizeScore(1.5)!!, 1e-12)
        assertEquals(0.5, RemoteKnowledgeProtocol.normalizeScore(50.0)!!, 0.0)
        assertEquals(1.0, RemoteKnowledgeProtocol.normalizeScore(100.0)!!, 0.0)
        assertEquals(0.0, RemoteKnowledgeProtocol.normalizeScore(-0.3)!!, 0.0)
        assertEquals(1.0, RemoteKnowledgeProtocol.normalizeScore(150.0)!!, 0.0)
        assertEquals(0.0, RemoteKnowledgeProtocol.normalizeScore(Double.NEGATIVE_INFINITY)!!, 0.0)
        assertEquals(1.0, RemoteKnowledgeProtocol.normalizeScore(Double.POSITIVE_INFINITY)!!, 0.0)
    }

    // ------------------------------------------------------------ client

    @Test
    fun zhiyuanClientResolvesNameViaKbListAndCachesIt() {
        val listBody = """{"items":[{"id":"kb_default","name":"默认知识库"}]}"""
        val searchBody = """{"query":"周报","took_ms":3,"results":[{"chunk_id":7,"doc_title":"部署手册","seq":2,"content":"正文","score":0.8}]}"""
        val transport = FakeTransport { spec ->
            when {
                spec.method == "GET" && spec.url == "http://192.168.5.2:18760/api/kbs" ->
                    HttpResponse(200, listBody)
                spec.method == "POST" && spec.url == "http://192.168.5.2:18760/api/search" ->
                    HttpResponse(200, searchBody)
                else -> HttpResponse(404, """{"error":{"message":"unexpected ${spec.method} ${spec.url}"}}""")
            }
        }
        val client = RemoteKnowledgeClient(transport)
        val req = request(
            provider = RemoteProvider.ZHIYUAN,
            baseUrl = "http://192.168.5.2:18760/api/search",
            remoteBaseId = "默认知识库",
            query = "周报",
            topK = 3,
            scoreThreshold = 0.0,
        )
        val first = client.retrieve(req)
        assertEquals(2, transport.specs.size)
        assertEquals("GET", transport.specs[0].method)
        assertEquals("http://192.168.5.2:18760/api/kbs", transport.specs[0].url)
        val searchSpec = transport.specs[1]
        assertEquals("POST", searchSpec.method)
        assertEquals("http://192.168.5.2:18760/api/search", searchSpec.url)
        assertEquals("kb_default", bodyOf(searchSpec)["kb_id"])
        assertEquals(listOf("部署手册"), first.hits.map { it.documentName })
        assertEquals(2, first.hits.single().chunkIndex)

        // 同一 baseUrl + 名称：第二次直接使用缓存的 kb_id，只发检索 POST。
        client.retrieve(req)
        assertEquals(3, transport.specs.size)
        assertEquals("POST", transport.specs[2].method)
        assertEquals("kb_default", bodyOf(transport.specs[2])["kb_id"])
    }

    @Test
    fun zhiyuanClientSkipsKbListForExplicitDefaultId() {
        val transport = FakeTransport { spec ->
            if (spec.method == "POST" && spec.url == "http://192.168.5.2:18760/api/search") {
                HttpResponse(200, """{"results":[{"chunk_id":1,"doc_title":"手册","seq":0,"content":"ok","score":0.9}]}""")
            } else {
                HttpResponse(500, "unexpected")
            }
        }
        val response = RemoteKnowledgeClient(transport).retrieve(
            request(
                provider = RemoteProvider.ZHIYUAN,
                baseUrl = "http://192.168.5.2:18760",
                remoteBaseId = "",
                scoreThreshold = 0.0,
            ),
        )
        assertEquals(1, transport.specs.size)
        assertEquals("kb_default", bodyOf(transport.specs.single())["kb_id"])
        assertEquals("手册", response.hits.single().documentName)
    }

    @Test
    fun zhiyuanClientReportsUnknownKbAndListFailures() {
        val listTransport = FakeTransport { spec ->
            if (spec.method == "GET") {
                HttpResponse(200, """{"items":[{"id":"kb_default","name":"默认知识库"}]}""")
            } else {
                HttpResponse(500, "should not post")
            }
        }
        val unknown = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(listTransport).retrieve(
                request(
                    provider = RemoteProvider.ZHIYUAN,
                    baseUrl = "http://192.168.5.2:18760",
                    remoteBaseId = "不存在的知识库",
                ),
            )
        }
        assertTrue(unknown.message.orEmpty().contains("未找到"))
        assertTrue(unknown.message.orEmpty().contains("kb_default"))
        assertEquals(1, listTransport.specs.size)

        val forbidden = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(403, """{"error":{"message":"forbidden"}}""") })
                .retrieve(
                    request(
                        provider = RemoteProvider.ZHIYUAN,
                        baseUrl = "http://192.168.5.2:18760",
                        remoteBaseId = "默认知识库",
                    ),
                )
        }
        assertEquals(403, forbidden.statusCode)
        assertTrue(forbidden.message.orEmpty().contains("读取知渊知识库列表失败"))
    }

    @Test
    fun zhiyuanTestConnectionUsesTestQueryWithTopKOne() {
        val transport = FakeTransport { spec ->
            if (spec.method == "POST") HttpResponse(200, """{"results":[]}""") else HttpResponse(500, "unexpected")
        }
        val response = RemoteKnowledgeClient(transport).testConnection(
            request(
                provider = RemoteProvider.ZHIYUAN,
                baseUrl = "http://192.168.5.2:18760",
                remoteBaseId = "kb_default",
                query = "原始问题",
                topK = 6,
                scoreThreshold = 0.2,
            ),
        )
        assertEquals(1, transport.specs.size)
        val body = bodyOf(transport.specs.single())
        assertEquals("测试", body["query"])
        assertEquals(1L, body["top_k"])
        assertEquals("kb_default", body["kb_id"])
        assertEquals(0, response.hits.size)
    }

    @Test
    fun clientFiltersByThresholdTruncatesToTopKAndKeepsNullScores() {
        val payload = """
            {"results":[
              {"id":"h1","content":"高分","score":0.9,"document_name":"a"},
              {"id":"h2","content":"无分数","document_name":"b"},
              {"id":"h3","content":"低分","score":0.1,"document_name":"c"},
              {"id":"h4","content":"边界","score":0.2,"document_name":"d"},
              {"id":"h5","content":"超出 topK","score":0.99,"document_name":"e"}
            ]}
        """.trimIndent()
        val transport = FakeTransport { HttpResponse(200, payload) }
        val client = RemoteKnowledgeClient(transport)
        val response = client.retrieve(request(provider = RemoteProvider.GENERIC, topK = 4, scoreThreshold = 0.2))
        assertEquals(1, transport.specs.size)
        val spec = transport.specs[0]
        assertEquals("POST", spec.method)
        assertEquals("https://kb.example.com/search", spec.url)
        assertEquals("Bearer secret-key", spec.headers["Authorization"])
        assertEquals(0.2, (bodyOf(spec)["score_threshold"] as Number).toDouble(), 1e-9)
        assertEquals(5, response.rawCount)
        // topK=4 先截断到 h1..h4；threshold=0.2 过滤掉 h3(0.1)，保留 h1、h2(无分数)、h4(等于阈值)。
        assertEquals(listOf("h1", "h2", "h4"), response.hits.map { it.remoteId })
        assertTrue(response.latencyMs >= 0L)
    }

    @Test
    fun clientWithZeroThresholdAndLargeTopKKeepsAllHits() {
        val payload = """{"results":[{"id":"1","content":"a","score":0.01},{"id":"2","content":"b"},{"id":"3","content":"c","score":0.02}]}"""
        val response = RemoteKnowledgeClient(FakeTransport { HttpResponse(200, payload) })
            .retrieve(request(provider = RemoteProvider.GENERIC, topK = 20, scoreThreshold = 0.0))
        assertEquals(3, response.rawCount)
        assertEquals(listOf("1", "2", "3"), response.hits.map { it.remoteId })
    }

    @Test
    fun clientTruncatesToTopKBeforeThresholdFiltering() {
        // 明确按契约顺序：先按 topK 截断，再按阈值过滤（提供方通常已按分数降序返回）。
        val payload = """{"results":[{"id":"1","content":"a","score":0.9},{"id":"2","content":"b","score":0.1},{"id":"3","content":"c","score":0.5}]}"""
        val response = RemoteKnowledgeClient(FakeTransport { HttpResponse(200, payload) })
            .retrieve(request(provider = RemoteProvider.GENERIC, topK = 2, scoreThreshold = 0.3))
        assertEquals(3, response.rawCount)
        assertEquals(listOf("1"), response.hits.map { it.remoteId })
    }

    @Test
    fun clientThrowsRemoteKnowledgeExceptionOnNon2xx() {
        val unauthorized = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(401, """{"message":"invalid api key"}""") })
                .retrieve(request(provider = RemoteProvider.DIFY, apiKey = "bad"))
        }
        assertEquals(401, unauthorized.statusCode)
        assertTrue(unauthorized.message!!.startsWith("HTTP 401: "))
        assertTrue(unauthorized.message!!.contains("invalid api key"))

        val serverError = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(503, "<html>Service Unavailable</html>") })
                .retrieve(request())
        }
        assertEquals(503, serverError.statusCode)
        assertTrue(serverError.message!!.contains("HTTP 503"))
        assertTrue(serverError.message!!.contains("Service Unavailable"))
        assertFalse(serverError.message!!.contains("\n"))

        val redirect = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(302, "") }).retrieve(request())
        }
        assertEquals(302, redirect.statusCode)
        assertEquals("HTTP 302", redirect.message)

        val emptyBody = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(500, "   ") }).retrieve(request())
        }
        assertEquals(500, emptyBody.statusCode)
        assertEquals("HTTP 500", emptyBody.message)

        val methodNotAllowed = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(405, """{"error":{"message":"该接口不支持 POST 方法"}}""") })
                .retrieve(request())
        }
        assertEquals(405, methodNotAllowed.statusCode)
        assertTrue(methodNotAllowed.message.orEmpty().contains("知渊 ZHIYUAN"))
    }

    @Test
    fun clientWrapsParseErrorsIntoRemoteKnowledgeException() {
        val error = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(200, """{"code":102,"message":"数据集不存在"}""") })
                .retrieve(request(provider = RemoteProvider.RAGFLOW))
        }
        assertEquals(200, error.statusCode)
        assertTrue(error.message!!.contains("数据集不存在"))
        assertTrue(error.message!!.contains("RAGFlow"))
    }

    @Test
    fun clientWrapsUnexpectedTransportExceptions() {
        val error = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { throw IllegalStateException("socket exploded") })
                .retrieve(request())
        }
        assertNull(error.statusCode)
        assertTrue(error.message!!.contains("socket exploded"))
    }

    @Test
    fun testConnectionSendsTestQueryWithTopKOne() {
        val transport = FakeTransport {
            HttpResponse(200, """{"results":[{"content":"ok","score":0.9},{"content":"second","score":0.8}]}""")
        }
        val response = RemoteKnowledgeClient(transport).testConnection(
            request(provider = RemoteProvider.GENERIC, query = "原始问题", topK = 6, scoreThreshold = 0.2),
        )
        val body = bodyOf(transport.specs.single())
        assertEquals("测试", body["query"])
        assertEquals(1L, body["top_k"])
        assertEquals("secret-key", transport.specs.single().headers["Authorization"].orEmpty().removePrefix("Bearer "))
        // rawCount 是提供方返回并解析出的条目总数（2），hits 才按 testConnection 的 topK=1 截断。
        assertEquals(2, response.rawCount)
        assertEquals(listOf("ok"), response.hits.map { it.text })
    }

    @Test
    fun testConnectionPropagatesFailures() {
        val error = expectRemoteKnowledgeException {
            RemoteKnowledgeClient(FakeTransport { HttpResponse(403, """{"message":"forbidden"}""") })
                .testConnection(request())
        }
        assertEquals(403, error.statusCode)
        assertTrue(error.message!!.contains("forbidden"))
    }

    // -------------------------------------------------------- transport

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    /**
     * 极简回环 HTTP/1.1 测试服务器（只用 java.base 的 ServerSocket；Android 单测编译期没有
     * com.sun.net.httpserver）。每个连接读取一个请求后交给 handler，handler 负责写出完整响应；
     * 响应带 Content-Length 与 Connection: close。
     */
    private class LoopbackHttpServer(
        private val handler: (CapturedRequest, OutputStream) -> Unit,
    ) : Closeable {
        private val serverSocket: ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort

        private val thread = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    socket.use { client ->
                        val input = BufferedInputStream(client.getInputStream())
                        val output = client.getOutputStream()
                        val request = readRequest(input) ?: return@use
                        handler(request, output)
                        output.flush()
                    }
                } catch (_: Exception) {
                    // 客户端超时、提前断开或测试关闭服务器：忽略。
                }
            }
        }.apply {
            isDaemon = true
            name = "remote-knowledge-test-http"
            start()
        }

        override fun close() {
            runCatching { serverSocket.close() }
            runCatching { thread.join(200) }
        }

        private fun readRequest(input: BufferedInputStream): CapturedRequest? {
            val requestLine = readLine(input) ?: return null
            val parts = requestLine.split(" ")
            if (parts.size < 2) return null
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(body, read, length - read)
                if (count < 0) break
                read += count
            }
            return CapturedRequest(parts[0], parts[1], headers, body.copyOf(read).toString(Charsets.UTF_8))
        }

        private fun readLine(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (out.size() == 0) null else out.toByteArray().toString(Charsets.UTF_8)
                }
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private fun startLoopbackServer(handler: (CapturedRequest, OutputStream) -> Unit): LoopbackHttpServer? =
        try {
            LoopbackHttpServer(handler)
        } catch (e: Exception) {
            assumeNoException("当前环境无法绑定本地回环端口，跳过传输层测试", e)
            null
        }

    private fun OutputStream.respond(
        status: Int,
        body: ByteArray,
        contentType: String = "application/json; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val head = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(httpReason(status)).append("\r\n")
        head.append("Content-Type: ").append(contentType).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        for ((name, value) in extraHeaders) head.append(name).append(": ").append(value).append("\r\n")
        head.append("\r\n")
        write(head.toString().toByteArray(Charsets.US_ASCII))
        write(body)
        flush()
    }

    private fun httpReason(status: Int): String = when (status) {
        200 -> "OK"
        302 -> "Found"
        400 -> "Bad Request"
        404 -> "Not Found"
        else -> "Status"
    }

    @Test
    fun urlConnectionTransportSendsUtf8JsonReadsErrorBodyAndDoesNotFollowRedirects() {
        val requests = CopyOnWriteArrayList<CapturedRequest>()
        val server = startLoopbackServer { request, output ->
            requests.add(request)
            when (request.path) {
                "/echo" -> output.respond(
                    200,
                    """{"results":[{"content":"中文响应"}]}""".toByteArray(Charsets.UTF_8),
                )
                "/fail" -> output.respond(400, """{"message":"bad things"}""".toByteArray(Charsets.UTF_8))
                "/redirect" -> output.respond(302, ByteArray(0), extraHeaders = mapOf("Location" to "/echo"))
                "/huge" -> output.respond(200, ByteArray(1024 * 1024 + 16) { 'a'.code.toByte() })
                else -> output.respond(404, "not found".toByteArray(Charsets.UTF_8))
            }
        } ?: return
        try {
            val base = "http://127.0.0.1:${server.port}"
            val transport = UrlConnectionHttpTransport()
            val headers = linkedMapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json; charset=utf-8",
                "User-Agent" to "PocketAI/1.0",
                "Authorization" to "Bearer k",
            )

            val ok = transport.execute(HttpSpec("POST", "$base/echo", headers, """{"query":"知识库"}""", 3000))
            assertEquals(200, ok.statusCode)
            assertEquals("""{"results":[{"content":"中文响应"}]}""", ok.body)
            assertTrue(ok.contentType.orEmpty().contains("application/json"))
            val echoRequest = requests.single()
            assertEquals("POST", echoRequest.method)
            assertEquals("/echo", echoRequest.path)
            assertEquals("Bearer k", echoRequest.headers["authorization"])
            assertEquals("application/json", echoRequest.headers["accept"])
            assertEquals("PocketAI/1.0", echoRequest.headers["user-agent"])
            assertEquals("application/json; charset=utf-8", echoRequest.headers["content-type"])
            assertEquals("""{"query":"知识库"}""", echoRequest.body)

            val fail = transport.execute(HttpSpec("POST", "$base/fail", headers, "{}", 3000))
            assertEquals(400, fail.statusCode)
            assertTrue(fail.body.contains("bad things"))

            val countBeforeRedirect = requests.size
            val redirect = transport.execute(HttpSpec("POST", "$base/redirect", headers, "{}", 3000))
            assertEquals(302, redirect.statusCode)
            // 给可能的（不应发生的）重定向跟随留出时间，再确认只收到 /redirect 这一个新请求。
            Thread.sleep(100)
            assertEquals("重定向不应被跟随", countBeforeRedirect + 1, requests.size)
            assertEquals("/redirect", requests.last().path)

            val huge = try {
                transport.execute(HttpSpec("POST", "$base/huge", headers, "{}", 3000))
                throw AssertionError("超过 1MB 的响应应报错")
            } catch (e: RemoteKnowledgeException) {
                e
            }
            assertTrue(huge.message.orEmpty().contains("1 MB"))
        } finally {
            server.close()
        }
    }

    @Test
    fun urlConnectionTransportWrapsConnectionFailures() {
        val port = try {
            ServerSocket(0).use { it.localPort }
        } catch (e: Exception) {
            assumeNoException("当前环境无法绑定本地端口，跳过连接失败测试", e)
            return
        }
        val error = try {
            UrlConnectionHttpTransport().execute(HttpSpec("GET", "http://127.0.0.1:$port/", emptyMap(), null, 1500))
            throw AssertionError("连接被拒绝时应抛出 RemoteKnowledgeException")
        } catch (e: RemoteKnowledgeException) {
            e
        }
        assertNull(error.statusCode)
        assertTrue(
            "异常消息应为中文包装：${error.message}",
            error.message.orEmpty().startsWith("网络请求失败") || error.message.orEmpty().startsWith("请求超时"),
        )
    }

    @Test
    fun urlConnectionTransportHonorsRequestTimeout() {
        val server = startLoopbackServer { _, output ->
            try {
                Thread.sleep(4000)
            } catch (_: InterruptedException) {
                // 忽略中断，继续结束响应
            }
            runCatching { output.respond(200, "late".toByteArray(Charsets.UTF_8)) }
        } ?: return
        try {
            val url = "http://127.0.0.1:${server.port}/slow"
            val startedAt = System.nanoTime()
            val error = try {
                // 绑定级 timeoutMs=1000 应让读取在约 1s 后超时，而不是等到默认上限 12s。
                UrlConnectionHttpTransport().execute(HttpSpec("POST", url, mapOf("Content-Type" to "application/json"), "{}", 1000))
                throw AssertionError("慢响应应触发读取超时")
            } catch (e: RemoteKnowledgeException) {
                e
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("超时异常应为中文包装：${error.message}", error.message.orEmpty().contains("超时") || error.message.orEmpty().contains("网络请求失败"))
            assertTrue("读取超时应由 timeoutMs=1000 控制，实际耗时 ${elapsedMs}ms", elapsedMs < 6000L)
        } finally {
            server.close()
        }
    }
}
