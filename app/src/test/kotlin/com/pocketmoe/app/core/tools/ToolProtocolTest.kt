package com.pocketmoe.app.core.tools

import com.pocketmoe.app.core.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolProtocolTest {
    private fun call(output: String): ToolCall {
        val result = ToolProtocol.parseToolCall(output)
        assertTrue("expected Call for <$output> but was $result", result is ToolParse.Call)
        return (result as ToolParse.Call).call
    }

    @Test fun parsesPlainJsonObject() {
        val parsed = call("""{"tool":"calculator","arguments":{"expression":"(23*7+1)/2"}}""")
        assertEquals("calculator", parsed.name)
        assertEquals(mapOf("expression" to "(23*7+1)/2"), parsed.arguments)
    }

    @Test fun parsesDirectDatetimeWithoutArguments() {
        val result = ToolProtocol.parseToolCall("""{"tool":"datetime","arguments":{}}""")
        assertEquals(ToolParse.Call(ToolCall("datetime", emptyMap())), result)
    }

    @Test fun parsesFencedJson() {
        val fenced = "```json\n{\"tool\":\"web_search\",\"arguments\":{\"query\":\"kotlin\"}}\n```"
        assertEquals(
            ToolParse.Call(ToolCall("web_search", mapOf("query" to "kotlin"))),
            ToolProtocol.parseToolCall(fenced),
        )
    }

    @Test fun parsesFenceWithoutLanguageAndWithCrlf() {
        val output = "```\r\n{\"tool\":\"knowledge_search\",\"arguments\":{\"query\":\"向量检索\"}}\r\n```"
        assertEquals(
            ToolParse.Call(ToolCall("knowledge_search", mapOf("query" to "向量检索"))),
            ToolProtocol.parseToolCall(output),
        )
    }

    @Test fun parsesSingleLineFence() {
        val output = """```json {"tool":"calculator","arguments":{"expression":"1+1"}}```"""
        assertEquals(
            ToolParse.Call(ToolCall("calculator", mapOf("expression" to "1+1"))),
            ToolProtocol.parseToolCall(output),
        )
    }

    @Test fun leadingAndTrailingWhitespaceIsIgnored() {
        val output = "  \n\t { \"tool\" : \"datetime\" , \"arguments\" : { } } \n "
        assertEquals(
            ToolParse.Call(ToolCall("datetime", emptyMap())),
            ToolProtocol.parseToolCall(output),
        )
    }

    @Test fun argumentsAreConvertedToStrings() {
        val parsed = call(
            """{"tool":"calculator","arguments":{"int":5,"long":9007199254740993,"double":2.5,"whole":5.0,"sci":1e3,"bool":true,"no":false,"neg":-3,"str":"1+2"}}""",
        )
        assertEquals("5", parsed.arguments["int"])
        assertEquals("9007199254740993", parsed.arguments["long"])
        assertEquals("2.5", parsed.arguments["double"])
        assertEquals("5", parsed.arguments["whole"])
        assertEquals("1000", parsed.arguments["sci"])
        assertEquals("true", parsed.arguments["bool"])
        assertEquals("false", parsed.arguments["no"])
        assertEquals("-3", parsed.arguments["neg"])
        assertEquals("1+2", parsed.arguments["str"])
    }

    @Test fun missingArgumentsYieldsEmptyMap() {
        assertEquals(
            ToolParse.Call(ToolCall("datetime", emptyMap())),
            ToolProtocol.parseToolCall("""{"tool":"datetime"}"""),
        )
    }

    @Test fun nullArgumentsYieldsEmptyMap() {
        assertEquals(
            ToolParse.Call(ToolCall("datetime", emptyMap())),
            ToolProtocol.parseToolCall("""{"tool":"datetime","arguments":null}"""),
        )
    }

    @Test fun invalidArgumentsFail() {
        // arguments 不是对象
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":"1+1"}"""),
        )
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":["1+1"]}"""),
        )
        // 参数值为嵌套对象 / 数组 / null
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":{"expression":{"a":1}}}"""),
        )
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":{"expression":[1]}}"""),
        )
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":{"expression":null}}"""),
        )
    }

    @Test fun missingToolField() {
        // 含 arguments，明显像工具调用 → Invalid
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"arguments":{"expression":"1+1"}}"""),
        )
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"expression":"1+1","arguments":{}}"""),
        )
        // 普通 JSON 对象（不是工具调用）→ NotACall
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("""{"answer":"42"}"""))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("""{"name":"PocketAI","version":1}"""))
    }

    @Test fun invalidToolField() {
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":123,"arguments":{}}"""))
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":null}"""))
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":""}"""))
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":"   ","arguments":{}}"""))
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":["calculator"]}"""))
    }

    @Test fun plainTextIsNotACall() {
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("今天天气不错，适合出门。"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall(""))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("   \n\t "))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("答案是 81。"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("{笑}"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("{not json}"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("{1:2}"))
    }

    @Test fun fencedNonToolContentIsNotACall() {
        // 正文中夹带代码围栏（整段不是 JSON 对象）
        assertEquals(
            ToolParse.NotACall,
            ToolProtocol.parseToolCall(
                "这是代码：\n```json\n{\"tool\":\"calculator\",\"arguments\":{\"expression\":\"1+1\"}}\n```",
            ),
        )
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("```json\n{\"answer\":42}\n```"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("```json\n[1,2,3]\n```"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("```python\nprint(1)\n```"))
        assertEquals(ToolParse.NotACall, ToolProtocol.parseToolCall("```\nplain text with {braces}\n```"))
    }

    @Test fun malformedToolJsonIsInvalid() {
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":{"""))
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{"tool":calculator}"""))
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator","arguments":{}} 多余的说明"""),
        )
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("```json\n{\"tool\":\"calculator\",}\n```"))
        assertEquals(
            ToolParse.Invalid,
            ToolProtocol.parseToolCall("""{"tool":"calculator"} {"tool":"datetime"}"""),
        )
        assertEquals(ToolParse.Invalid, ToolProtocol.parseToolCall("""{tool: "calculator"}"""))
    }

    @Test fun extraFieldsAreIgnored() {
        val parsed = call("""{"tool":"calculator","arguments":{"expression":"1+1"},"note":"忽略我"}""")
        assertEquals("calculator", parsed.name)
        assertEquals("1+1", parsed.arguments["expression"])
    }

    @Test fun toolNameIsTrimmed() {
        assertEquals(
            ToolParse.Call(ToolCall("calculator", mapOf("expression" to "1+1"))),
            ToolProtocol.parseToolCall("""{"tool":" calculator ","arguments":{"expression":"1+1"}}"""),
        )
    }

    @Test fun argumentsUnescapeJsonStrings() {
        val parsed = call(
            """{"tool":"knowledge_search","arguments":{"query":"\"引号\" 反斜杠 \\ \u4e2d\u6587 \uD83D\uDE00"}}""",
        )
        assertEquals("\"引号\" 反斜杠 \\ 中文 \uD83D\uDE00", parsed.arguments["query"])
    }

    @Test fun instructionsOnlyListEnabledTools() {
        val text = ToolProtocol.instructions(listOf(ToolRegistry.CALCULATOR, ToolRegistry.DATETIME))
        assertTrue(text.contains("calculator"))
        assertTrue(text.contains("(23*7+1)/2"))
        assertTrue(text.contains("datetime"))
        assertTrue(text.contains("""{"tool":"datetime","arguments":{}}"""))
        assertFalse(text.contains("web_search"))
        assertFalse(text.contains("knowledge_search"))
        assertFalse(text.contains("联网搜索"))
        assertFalse(text.contains("知识库"))
    }

    @Test fun instructionsStateProtocolRules() {
        val text = ToolProtocol.instructions(ToolRegistry.ALL)
        assertTrue(text.contains("只输出一行 JSON"))
        assertTrue(text.contains("不要输出任何其他文字"))
        assertTrue(text.contains("不需要工具"))
        assertTrue(text.contains("一次只能调用一个工具"))
        assertTrue(text.contains("轮数有限"))
        for (tool in ToolRegistry.ALL) {
            assertTrue("missing $tool in instructions", text.contains(tool))
        }
    }

    @Test fun instructionsWithNoTools() {
        val text = ToolProtocol.instructions(emptyList())
        assertTrue(text.contains("没有可用工具"))
        assertFalse(text.contains("calculator"))
        assertFalse(text.contains("{"))
    }

    @Test fun instructionsIgnoreUnknownTools() {
        val text = ToolProtocol.instructions(listOf("unknown_tool", ToolRegistry.CALCULATOR))
        assertTrue(text.contains("calculator"))
        assertFalse(text.contains("unknown_tool"))
    }

    @Test fun registryDisplayNames() {
        assertEquals("计算器", ToolRegistry.displayName(ToolRegistry.CALCULATOR))
        assertEquals("日期时间", ToolRegistry.displayName(ToolRegistry.DATETIME))
        assertEquals("联网搜索", ToolRegistry.displayName(ToolRegistry.WEB_SEARCH))
        assertEquals("知识库检索", ToolRegistry.displayName(ToolRegistry.KNOWLEDGE_SEARCH))
        assertEquals("自定义工具", ToolRegistry.displayName("自定义工具"))
        assertEquals("工具", ToolRegistry.displayName("  "))
        assertEquals(
            listOf("calculator", "datetime", "web_search", "knowledge_search"),
            ToolRegistry.ALL,
        )
        assertTrue(ToolRegistry.isKnown(ToolRegistry.CALCULATOR))
        assertFalse(ToolRegistry.isKnown("unknown"))
    }

    @Test fun registryArgumentSummary() {
        assertEquals("无参数", ToolRegistry.argumentSummary(ToolRegistry.DATETIME, emptyMap()))
        assertEquals(
            "expression=1+1",
            ToolRegistry.argumentSummary(ToolRegistry.CALCULATOR, mapOf("expression" to "1+1")),
        )
        assertEquals(
            "query=hello world",
            ToolRegistry.argumentSummary(ToolRegistry.WEB_SEARCH, mapOf("query" to "hello world")),
        )
        assertEquals(
            "expression=1+1, precision=high",
            ToolRegistry.argumentSummary(
                ToolRegistry.CALCULATOR,
                mapOf("expression" to "1+1", "precision" to "high"),
            ),
        )
    }

    @Test fun registryArgumentSummaryIsSingleLineAndTruncated() {
        val multiline = ToolRegistry.argumentSummary(
            ToolRegistry.CALCULATOR,
            mapOf("expression" to "1+1\n2+2\t3"),
        )
        assertFalse(multiline.contains('\n'))
        assertFalse(multiline.contains('\t'))
        assertEquals("expression=1+1 2+2 3", multiline)
        val long = ToolRegistry.argumentSummary(
            ToolRegistry.WEB_SEARCH,
            mapOf("query" to "x".repeat(200)),
        )
        assertEquals(ToolRegistry.MAX_ARGUMENT_SUMMARY, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun registryInstructionsDelegateToProtocol() {
        val enabled = listOf(ToolRegistry.WEB_SEARCH, ToolRegistry.CALCULATOR)
        assertEquals(ToolProtocol.instructions(enabled), ToolRegistry.instructions(enabled))
    }

    @Test fun miniJsonParsesNestedValuesAndEscapes() {
        val parsed = MiniJson.parse("""{"a":[1,2.5,true,null,"x"],"b":{"c":"\u4e2d"}}""")
        assertEquals(
            mapOf("a" to listOf(1L, 2.5, true, null, "x"), "b" to mapOf("c" to "中")),
            parsed,
        )
    }

    @Test fun miniJsonStringifyRoundTrips() {
        val value = mapOf(
            "s" to "引号\"与\\反斜杠\n换行\u0001控制",
            "n" to 5L,
            "d" to 0.5,
            "b" to true,
            "z" to null,
            "list" to listOf(1L, "x", false),
        )
        val text = MiniJson.stringify(value)
        assertEquals(value, MiniJson.parse(text))
        assertEquals("中", MiniJson.parse(MiniJson.stringify("中")))
        assertEquals("\"a\"", MiniJson.stringify('a'))
        assertEquals("null", MiniJson.stringify(Double.NaN))
    }

    @Test fun miniJsonRejectsMalformedInput() {
        val badInputs = listOf(
            "",
            "{",
            "[1,]",
            "{\"a\":}",
            "tru",
            "01",
            "\"unterminated",
            "{\"a\":1}x",
            "\"bad\\x\"",
            "1e400",
        )
        for (bad in badInputs) {
            val threw = try {
                MiniJson.parse(bad)
                false
            } catch (e: IllegalArgumentException) {
                true
            }
            assertTrue("expected IllegalArgumentException for <$bad>", threw)
        }
    }
}
