package com.pocketmoe.app.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WebSearchClientTest {
    @Test fun parsesBingResultsAndRedirectUrl() {
        val target = "https://example.com/article"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray())
        val html = """
            <li class="b_algo"><h2><a href="https://www.bing.com/ck/a?u=a1$encoded">示例标题 &amp; 测试</a></h2>
            <p>示例摘要 <strong>内容</strong></p></li>
        """.trimIndent()
        val results = WebSearchClient.parseBing(html)
        assertEquals(1, results.size)
        assertEquals("示例标题 & 测试", results[0].title)
        assertEquals(target, results[0].url)
        assertEquals("示例摘要 内容", results[0].snippet)
    }

    @Test fun parsesDuckDuckGoAndDecodesUddg() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.org%2Fp%3Fa%3D1">DDG 标题</a>
            <a class="result__snippet">DDG 摘要</a>
        """.trimIndent()
        val results = WebSearchClient.parseDuckDuckGo(html)
        assertEquals(1, results.size)
        assertEquals("https://example.org/p?a=1", results[0].url)
        assertEquals("DDG 标题", results[0].title)
        assertEquals("DDG 摘要", results[0].snippet)
    }

    @Test fun parsesBaiduResults() {
        val html = """
            <h3 class="t"><a href="https://example.cn/x">百度结果</a></h3>
            <div class="c-abstract">百度摘要</div>
        """.trimIndent()
        val results = WebSearchClient.parseBaidu(html)
        assertEquals(1, results.size)
        assertEquals("百度结果", results[0].title)
        assertEquals("百度摘要", results[0].snippet)
    }

    @Test fun cleanTextStripsTagsAndEntities() {
        assertEquals("a & b < c", WebSearchClient.cleanText("<b>a</b> &amp; b &lt; c"))
        assertTrue(WebSearchClient.cleanText("  <div>hello</div>  ").contains("hello"))
    }
}
