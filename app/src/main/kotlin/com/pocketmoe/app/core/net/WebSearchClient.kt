package com.pocketmoe.app.core.net

import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.Base64

data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val content: String? = null,
)

data class WebSearchResult(
    val query: String,
    val results: List<SearchResult>,
    val error: String? = null,
)

/**
 * Keyless search: parses the public HTML result pages of Bing CN, DuckDuckGo
 * and Baidu, then optionally extracts readable text from the top pages.
 * Only called when the user turns on web search in Settings.
 */
object WebSearchClient {
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val MAX_HTML_BYTES = 512 * 1024
    private const val MAX_PAGE_BYTES = 384 * 1024

    fun search(
        query: String,
        maxResults: Int = 5,
        fetchPages: Boolean = true,
        pageBudgetChars: Int = 900,
    ): WebSearchResult {
        val q = query.trim().replace(Regex("\\s+"), " ").take(300)
        if (q.isEmpty()) return WebSearchResult("", emptyList(), "搜索内容为空")
        val errors = mutableListOf<String>()
        val providers = listOf(
            "bing" to { searchBing(q, maxResults) },
            "duckduckgo" to { searchDuckDuckGo(q, maxResults) },
            "baidu" to { searchBaidu(q, maxResults) },
        )
        for ((name, provider) in providers) {
            try {
                val results = provider().take(maxResults)
                if (results.isNotEmpty()) {
                    val enriched = if (fetchPages) enrich(results, pageBudgetChars) else results
                    return WebSearchResult(q, enriched)
                }
                errors += "$name: 无结果"
            } catch (t: Throwable) {
                errors += "$name: ${t.message ?: t.javaClass.simpleName}"
            }
        }
        return WebSearchResult(q, emptyList(), errors.joinToString("；"))
    }

    private fun searchBing(query: String, limit: Int): List<SearchResult> {
        val url = "https://cn.bing.com/search?q=" + enc(query) + "&setlang=zh-Hans&count=${limit.coerceAtLeast(5)}"
        return parseBing(httpGet(url))
    }

    private fun searchDuckDuckGo(query: String, limit: Int): List<SearchResult> {
        val url = "https://html.duckduckgo.com/html/?q=" + enc(query)
        return parseDuckDuckGo(httpGet(url)).take(limit)
    }

    private fun searchBaidu(query: String, limit: Int): List<SearchResult> {
        val url = "https://www.baidu.com/s?wd=" + enc(query) + "&rn=${limit.coerceAtLeast(5)}"
        return parseBaidu(httpGet(url))
    }

    internal fun parseBing(html: String): List<SearchResult> {
        val blocks = Regex("<li[^>]*class=\"[^\"]*b_algo[^\"]*\"[^>]*>.*?</li>", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
        return blocks.mapNotNull { match ->
            val block = match.value
            val link = Regex("<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
                .find(block) ?: return@mapNotNull null
            val title = cleanText(link.groupValues[2])
            val url = decodeBingUrl(link.groupValues[1])
            val snippet = Regex("<p[^>]*>(.*?)</p>", RegexOption.DOT_MATCHES_ALL)
                .find(block)?.groupValues?.get(1)?.let(::cleanText).orEmpty()
            if (title.isBlank() || !isWebUrl(url)) return@mapNotNull null
            SearchResult(title, url, snippet)
        }.toList()
    }

    internal fun parseDuckDuckGo(html: String): List<SearchResult> {
        val links = Regex(
            "<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).toList()
        val snippets = Regex(
            "<a[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</a>",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).map { cleanText(it.groupValues[1]) }.toList()
        return links.mapIndexedNotNull { index, match ->
            val url = decodeDuckDuckGoUrl(match.groupValues[1])
            val title = cleanText(match.groupValues[2])
            if (title.isBlank() || !isWebUrl(url)) return@mapIndexedNotNull null
            SearchResult(title, url, snippets.getOrNull(index).orEmpty())
        }
    }

    internal fun parseBaidu(html: String): List<SearchResult> {
        val links = Regex(
            "<h3[^>]*class=\"[^\"]*t[^\"]*\"[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).toList()
        val abstracts = Regex(
            "<div[^>]*class=\"[^\"]*(?:c-abstract|result-content|c-span-last)[^\"]*\"[^>]*>(.*?)</div>",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(html).map { cleanText(it.groupValues[1]) }.toList()
        return links.mapIndexedNotNull { index, match ->
            val url = cleanUrl(match.groupValues[1])
            val title = cleanText(match.groupValues[2])
            if (title.isBlank() || !isWebUrl(url)) return@mapIndexedNotNull null
            SearchResult(title, url, abstracts.getOrNull(index).orEmpty().take(240))
        }
    }

    private fun enrich(results: List<SearchResult>, maxChars: Int): List<SearchResult> {
        return results.mapIndexed { index, result ->
            if (index >= 2) {
                result
            } else {
                val text = runCatching { fetchPageText(result.url, maxChars) }.getOrNull()
                if (text.isNullOrBlank()) result else result.copy(content = text)
            }
        }
    }

    private fun fetchPageText(url: String, maxChars: Int): String? {
        if (!url.startsWith("https://")) return null
        val conn = DownloadHttp.open(
            url,
            connectTimeout = 6_000,
            readTimeout = 8_000,
        ).apply {
            setRequestProperty("User-Agent", BROWSER_UA)
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            if (!conn.url.protocol.equals("https", ignoreCase = true)) return null
            val type = conn.contentType.orEmpty()
            if (!type.contains("text/html", true) && !type.contains("xhtml", true)) return null
            val html = conn.inputStream.use { readLimited(it, MAX_PAGE_BYTES) }
            cleanText(stripBoilerplate(html)).take(maxChars)
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGet(url: String): String {
        val conn = DownloadHttp.open(
            url,
            connectTimeout = 6_000,
            readTimeout = 8_000,
        ).apply {
            setRequestProperty("User-Agent", BROWSER_UA)
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IllegalStateException("非 HTTPS 重定向")
            }
            val type = conn.contentType.orEmpty()
            if (type.isNotEmpty() && !type.contains("text/html", true) && !type.contains("xhtml", true)) {
                throw IllegalStateException("返回的不是 HTML")
            }
            conn.inputStream.use { readLimited(it, MAX_HTML_BYTES) }
        } finally {
            conn.disconnect()
        }
    }

    private fun readLimited(input: java.io.InputStream, limit: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < limit) {
            val read = input.read(buf, 0, minOf(buf.size, limit - total))
            if (read < 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    internal fun cleanText(raw: String): String {
        val noTags = raw
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("&nbsp;", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("&amp;", RegexOption.IGNORE_CASE), "&")
            .replace(Regex("&lt;", RegexOption.IGNORE_CASE), "<")
            .replace(Regex("&gt;", RegexOption.IGNORE_CASE), ">")
            .replace(Regex("&quot;", RegexOption.IGNORE_CASE), "\"")
            .replace(Regex("&#39;|&#x27;", RegexOption.IGNORE_CASE), "'")
            .replace(Regex("&#(\\d+);")) { m ->
                m.groupValues[1].toIntOrNull()?.takeIf { it in 1..0x10FFFF }?.let(::codePointToString) ?: " "
            }
        return noTags.replace(Regex("\\s+"), " ").trim()
    }

    private fun codePointToString(codePoint: Int): String =
        String(Character.toChars(codePoint))

    private fun stripBoilerplate(html: String): String = html
        .replace(Regex("<script[^>]*>.*?</script>", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("<style[^>]*>.*?</style>", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("<noscript[^>]*>.*?</noscript>", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("<svg[^>]*>.*?</svg>", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")

    private fun decodeBingUrl(raw: String): String {
        val decoded = cleanUrl(raw)
        if (isWebUrl(decoded) && !decoded.contains("bing.com/ck/a")) return decoded
        val encoded = Regex("[?&]u=a1([^&]+)").find(decoded)?.groupValues?.get(1) ?: return decoded
        return runCatching {
            val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
            String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
        }.getOrDefault(decoded)
    }

    private fun decodeDuckDuckGoUrl(raw: String): String {
        val decoded = cleanUrl(raw)
        val uddg = Regex("[?&]uddg=([^&]+)").find(decoded)?.groupValues?.get(1)
        return if (uddg != null) {
            runCatching { java.net.URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(decoded)
        } else {
            decoded
        }
    }

    private fun cleanUrl(raw: String): String = raw
        .replace("&amp;", "&")
        .trim()
        .let { if (it.startsWith("//")) "https:$it" else it }

    private fun isWebUrl(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://")

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
