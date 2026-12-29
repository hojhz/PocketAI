package com.pocketmoe.app.core.chat

import com.pocketmoe.app.core.data.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompressorTest {
    private fun msg(
        role: String,
        text: String,
        timestamp: Long = 1_000L,
        toolName: String? = null,
        toolResult: String? = null,
    ) = ChatMessage(
        role = role,
        text = text,
        timestamp = timestamp,
        toolName = toolName,
        toolResult = toolResult,
    )

    /** Every message costs 10 tokens regardless of its text. */
    private val sizeTimesTen: (List<ChatMessage>) -> Int = { list -> list.size * 10 }

    /** Character-count token estimator: text plus tool result, matched to the char budgets below. */
    private val charTokens: (List<ChatMessage>) -> Int = { list ->
        list.sumOf { it.text.length + (it.toolResult?.length ?: 0) }
    }

    @Test
    fun emptyHistoryIsNoOpWithoutCallingTokenCount() {
        var calls = 0
        val result = ContextCompressor.compress(
            emptyList(),
            100,
            tokenCount = {
                calls++
                999
            },
        )
        assertEquals(0, calls)
        assertTrue(result.history.isEmpty())
        assertEquals(0, result.droppedMessages)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertFalse(result.usedSummary)
    }

    @Test
    fun historyWithinBudgetIsReturnedUnchangedWithoutSummary() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.USER, "u2", 3),
        )
        val result = ContextCompressor.compress(history, 100, sizeTimesTen)
        assertSame(history, result.history)
        assertEquals(0, result.droppedMessages)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertFalse(result.usedSummary)
        assertEquals("u1", result.history.first().text)
    }

    @Test
    fun overBudgetDropsOldestCompleteTurnAndBuildsSummary() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        val result = ContextCompressor.compress(history, 40, sizeTimesTen)

        assertTrue(result.usedSummary)
        assertEquals(2, result.droppedMessages)
        assertEquals(2, result.compressedMessages)
        assertEquals(4, result.history.size)
        assertTrue(sizeTimesTen(result.history) <= 40)

        val summary = result.history.first()
        assertEquals(ChatMessage.USER, summary.role)
        assertEquals(ContextCompressor.SUMMARY_PREFIX, "【较早对话摘要（系统自动压缩）】\n")
        assertTrue(summary.text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertEquals("【较早对话摘要（系统自动压缩）】\n用户：u1\n助手：a1", summary.text)
        assertEquals(summary.text.length, result.summaryChars)
        assertTrue(result.summaryChars <= 1200)
        // Synthetic message reuses the newest dropped timestamp, keeping output deterministic.
        assertEquals(2L, summary.timestamp)

        assertEquals(history.subList(2, 5), result.history.drop(1))
        assertEquals(ChatMessage.USER, result.history.last().role)
        assertEquals("u3", result.history.last().text)
    }

    @Test
    fun shorterSummaryTierIsChosenWhenFullSummaryExceedsTokenBudget() {
        val history = listOf(
            msg(ChatMessage.USER, "甲".repeat(300), 1),
            msg(ChatMessage.ASSISTANT, "乙".repeat(300), 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        assertEquals(606, charTokens(history))

        val result = ContextCompressor.compress(history, 120, charTokens, maxSummaryChars = 1200)

        assertTrue(result.usedSummary)
        assertEquals(2, result.droppedMessages)
        assertEquals(1, result.compressedMessages)
        // The full 344-char summary exceeds the token budget, so a shorter tier must win.
        assertEquals(80, result.summaryChars)
        assertTrue(result.summaryChars < 1200)
        assertTrue(charTokens(result.history) <= 120)

        val summary = result.history.first()
        assertEquals(ChatMessage.USER, summary.role)
        assertTrue(summary.text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertTrue(summary.text.contains("助手："))
        assertTrue(summary.text.contains("…"))
        assertTrue(summary.text.contains("（已省略更早的 1 条消息）"))
        assertFalse(summary.text.contains("用户："))
        assertEquals(listOf("u2", "a2", "u3"), result.history.drop(1).map { it.text })
        assertEquals(summary.text.length, result.summaryChars)
    }

    @Test
    fun summaryOmitsEarlierDroppedMessagesWhenCharCapIsSmall() {
        val history = listOf(
            msg(ChatMessage.USER, "甲".repeat(200), 1),
            msg(ChatMessage.ASSISTANT, "乙".repeat(200), 2),
            msg(ChatMessage.USER, "丙".repeat(200), 3),
            msg(ChatMessage.ASSISTANT, "丁".repeat(200), 4),
            msg(ChatMessage.USER, "u3", 5),
            msg(ChatMessage.ASSISTANT, "a3", 6),
            msg(ChatMessage.USER, "u4", 7),
        )
        val result = ContextCompressor.compress(history, 300, charTokens, maxSummaryChars = 200)

        assertTrue(result.usedSummary)
        assertEquals(4, result.droppedMessages)
        assertEquals(1, result.compressedMessages)
        assertEquals(195, result.summaryChars)
        assertTrue(result.summaryChars <= 200)
        assertTrue(charTokens(result.history) <= 300)

        val text = result.history.first().text
        assertTrue(text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertTrue(text.contains("助手：丁"))
        assertTrue(text.contains("（已省略更早的 3 条消息）"))
        assertFalse(text.contains("甲"))
        assertFalse(text.contains("乙"))
        assertFalse(text.contains("丙"))
        assertEquals(listOf("u3", "a3", "u4"), result.history.drop(1).map { it.text })
    }

    @Test
    fun tooSmallMaxSummaryCharsFallsBackWithoutSummary() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        // 20 chars cannot hold the 17-char prefix plus one point and its omission note.
        val trimmed = ChatBudget.trimHistory(history, 40, sizeTimesTen)
        val result = ContextCompressor.compress(history, 40, sizeTimesTen, maxSummaryChars = 20)

        assertEquals(trimmed.history, result.history)
        assertEquals(2, result.droppedMessages)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertFalse(result.usedSummary)
        assertFalse(result.history.first().text.startsWith(ContextCompressor.SUMMARY_PREFIX))
    }

    @Test
    fun tightTokenBudgetFallsBackToPlainTrimmedHistory() {
        val history = listOf(
            msg(ChatMessage.USER, "甲".repeat(300), 1),
            msg(ChatMessage.ASSISTANT, "乙".repeat(300), 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        val trimmed = ChatBudget.trimHistory(history, 10, charTokens)
        val result = ContextCompressor.compress(history, 10, charTokens)

        assertEquals(2, trimmed.dropped)
        assertEquals(trimmed.dropped, result.droppedMessages)
        assertEquals(trimmed.history, result.history)
        assertEquals(listOf("u2", "a2", "u3"), result.history.map { it.text })
        assertFalse(result.usedSummary)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertTrue(charTokens(result.history) <= 10)
    }

    @Test
    fun singleLastUserMessageIsNeverDropped() {
        val history = listOf(msg(ChatMessage.USER, "only", 1))
        val result = ContextCompressor.compress(history, 1, tokenCount = { 999 })

        assertSame(history, result.history)
        assertEquals(0, result.droppedMessages)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertFalse(result.usedSummary)
    }

    @Test
    fun lastUserAtFrontStopsTrimmingAndReturnsHistoryUnchanged() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.TOOL, "t1", 3, toolName = "calc"),
        )
        val result = ContextCompressor.compress(history, 1, tokenCount = { 999 })

        assertSame(history, result.history)
        assertEquals(0, result.droppedMessages)
        assertEquals(0, result.compressedMessages)
        assertEquals(0, result.summaryChars)
        assertFalse(result.usedSummary)
    }

    @Test
    fun nonUserLeadingHistoryDropsSingleMessages() {
        val history = listOf(
            msg(ChatMessage.ASSISTANT, "甲".repeat(200), 1),
            msg(ChatMessage.USER, "u1", 2),
            msg(ChatMessage.ASSISTANT, "a1", 3),
            msg(ChatMessage.USER, "u2", 4),
        )
        val trimmed = ChatBudget.trimHistory(history, 100, charTokens)
        assertEquals(1, trimmed.dropped)

        val result = ContextCompressor.compress(history, 100, charTokens)

        assertTrue(result.usedSummary)
        assertEquals(1, result.droppedMessages)
        assertEquals(1, result.compressedMessages)
        assertEquals(80, result.summaryChars)
        assertTrue(charTokens(result.history) <= 100)

        val summary = result.history.first()
        assertTrue(summary.text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertTrue(summary.text.contains("助手："))
        assertTrue(summary.text.contains("…"))
        assertFalse(summary.text.contains("用户："))
        assertFalse(summary.text.contains("已省略"))
        assertEquals(listOf("u1", "a1", "u2"), result.history.drop(1).map { it.text })
        assertEquals(1L, summary.timestamp)
    }

    @Test
    fun consecutiveMessagesAndFollowingToolFollowTheDropRulesExactly() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.USER, "u1b", 2),
            msg(ChatMessage.ASSISTANT, "a1", 3),
            msg(ChatMessage.TOOL, "1+1=2", 4, toolName = "calc"),
            msg(ChatMessage.USER, "u2", 5),
            msg(ChatMessage.ASSISTANT, "a2", 6),
            msg(ChatMessage.USER, "u3", 7),
        )
        val result = ContextCompressor.compress(history, 50, sizeTimesTen)

        // First a single USER (second message is USER), then a USER+ASSISTANT pair, then the
        // leading TOOL would be dropped alone; remaining is [TOOL calc, u2, a2, u3].
        assertEquals(3, result.droppedMessages)
        assertTrue(result.usedSummary)
        assertEquals(3, result.compressedMessages)
        assertEquals(
            ContextCompressor.SUMMARY_PREFIX + "用户：u1\n用户：u1b\n助手：a1",
            result.history.first().text,
        )
        assertEquals(3L, result.history.first().timestamp)
        assertEquals(history.subList(3, 7), result.history.drop(1))
        assertSame(history[3], result.history[1])
        assertEquals(50, sizeTimesTen(result.history))
    }

    @Test
    fun toolMessagesAreSummarizedWithoutExpandingFullToolResult() {
        val longResult = "晴朗。".repeat(100)
        assertEquals(300, longResult.length)
        val history = listOf(
            msg(ChatMessage.USER, "甲".repeat(300), 1),
            msg(ChatMessage.ASSISTANT, "乙".repeat(300), 2),
            msg(ChatMessage.TOOL, "", 3, toolName = "weather", toolResult = longResult),
            msg(ChatMessage.USER, "u2", 4),
            msg(ChatMessage.ASSISTANT, "a2", 5),
            msg(ChatMessage.USER, "u3", 6),
        )
        assertEquals(906, charTokens(history))

        val result = ContextCompressor.compress(history, 200, charTokens)

        assertTrue(result.usedSummary)
        assertEquals(3, result.droppedMessages)
        assertEquals(1, result.compressedMessages)
        assertEquals(160, result.summaryChars)
        assertTrue(result.summaryChars <= 1200)
        assertTrue(charTokens(result.history) <= 200)

        val text = result.history.first().text
        assertTrue(text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertTrue(text.contains("工具[weather]：晴朗。"))
        assertTrue(text.contains("…"))
        assertTrue(text.contains("（已省略更早的 2 条消息）"))
        assertFalse(text.contains(longResult))
        assertEquals(listOf("u2", "a2", "u3"), result.history.drop(1).map { it.text })
    }

    @Test
    fun whitespaceAndNewlinesAreCollapsedInSummary() {
        val history = listOf(
            msg(ChatMessage.USER, "  第一行\n\n第二行\t结束\u3000完  ", 1),
            msg(ChatMessage.ASSISTANT, "\n 好的   呀 \n", 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        val result = ContextCompressor.compress(history, 40, sizeTimesTen)

        assertTrue(result.usedSummary)
        val text = result.history.first().text
        assertEquals(
            ContextCompressor.SUMMARY_PREFIX + "用户：第一行 第二行 结束 完\n助手：好的 呀",
            text,
        )
        assertFalse(text.contains("\n\n"))
        assertFalse(text.contains("\t"))
        assertFalse(text.contains("  "))
        assertFalse(text.contains("\u3000"))
    }

    @Test
    fun longMessagesAreTruncatedToLeadingExcerpt() {
        val long = "甲".repeat(5000)
        val history = listOf(
            msg(ChatMessage.USER, long, 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.USER, "u3", 4),
        )
        val result = ContextCompressor.compress(history, 400, charTokens)

        assertTrue(result.usedSummary)
        assertEquals(2, result.droppedMessages)
        assertEquals(2, result.compressedMessages)
        assertTrue(charTokens(result.history) <= 400)

        val text = result.history.first().text
        assertTrue(text.startsWith(ContextCompressor.SUMMARY_PREFIX))
        assertTrue(text.contains("用户：" + "甲".repeat(159) + "…"))
        assertFalse(text.contains("甲".repeat(160)))
        assertTrue(text.contains("助手：a1"))
        assertTrue(result.summaryChars <= 1200)
        assertEquals(text.length, result.summaryChars)
        assertEquals(listOf("u2", "u3"), result.history.drop(1).map { it.text })
    }

    @Test
    fun compressionIsDeterministicForSameInput() {
        val history = listOf(
            msg(ChatMessage.USER, "u1", 11),
            msg(ChatMessage.ASSISTANT, "a1", 22),
            msg(ChatMessage.USER, "u2", 33),
            msg(ChatMessage.ASSISTANT, "a2", 44),
            msg(ChatMessage.USER, "u3", 55),
        )
        val first = ContextCompressor.compress(history, 40, sizeTimesTen)
        val second = ContextCompressor.compress(history, 40, sizeTimesTen)

        assertEquals(first, second)
        assertEquals(history[1].timestamp, first.history.first().timestamp)
    }

    @Test
    fun originalHistoryAndRetainedMessagesAreNotMutated() {
        val history = mutableListOf(
            msg(ChatMessage.USER, "u1", 1),
            msg(ChatMessage.ASSISTANT, "a1", 2),
            msg(ChatMessage.USER, "u2", 3),
            msg(ChatMessage.ASSISTANT, "a2", 4),
            msg(ChatMessage.USER, "u3", 5),
        )
        val snapshot = history.toList()

        val result = ContextCompressor.compress(history, 40, sizeTimesTen)

        assertEquals(snapshot, history)
        assertEquals(5, history.size)
        assertTrue(result.usedSummary)
        assertEquals(4, result.history.size)
        assertSame(snapshot[2], result.history[1])
        assertSame(snapshot[3], result.history[2])
        assertSame(snapshot[4], result.history[3])
        assertEquals(snapshot.subList(2, 5), result.history.drop(1))
    }

    @Test
    fun invariantsHoldAcrossBudgetsAndCharCaps() {
        val history = listOf(
            msg(ChatMessage.USER, "甲".repeat(180), 1),
            msg(ChatMessage.ASSISTANT, "乙".repeat(120), 2),
            msg(ChatMessage.TOOL, "ok", 3, toolName = "search", toolResult = "结果".repeat(90)),
            msg(ChatMessage.USER, "u2", 4),
            msg(ChatMessage.ASSISTANT, "a2".repeat(60), 5),
            msg(ChatMessage.USER, "u3", 6),
        )
        for (cap in listOf(0, 10, 20, 40, 80, 160, 400, 1200)) {
            for (budget in 0..500 step 10) {
                val trimmed = ChatBudget.trimHistory(history, budget, charTokens)
                val result = ContextCompressor.compress(history, budget, charTokens, cap)

                assertEquals(trimmed.dropped, result.droppedMessages)
                assertTrue(result.compressedMessages in 0..result.droppedMessages)
                if (result.usedSummary) {
                    assertTrue(trimmed.dropped > 0)
                    assertTrue(cap > ContextCompressor.SUMMARY_PREFIX.length)
                    assertTrue(result.compressedMessages >= 1)
                    val summary = result.history.first()
                    assertEquals(ChatMessage.USER, summary.role)
                    assertTrue(summary.text.startsWith(ContextCompressor.SUMMARY_PREFIX))
                    assertEquals(summary.text.length, result.summaryChars)
                    assertTrue(result.summaryChars <= cap)
                    assertTrue(result.summaryChars <= 1200)
                    assertTrue(charTokens(result.history) <= budget)
                    assertEquals(trimmed.history, result.history.drop(1))
                    assertEquals(trimmed.history.size + 1, result.history.size)
                } else {
                    assertEquals(0, result.compressedMessages)
                    assertEquals(0, result.summaryChars)
                    assertEquals(trimmed.history, result.history)
                }
                if (cap <= ContextCompressor.SUMMARY_PREFIX.length) {
                    assertFalse(result.usedSummary)
                }
            }
        }
    }
}
