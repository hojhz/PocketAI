package com.pocketmoe.app.core.chat

import com.pocketmoe.app.core.data.ChatMessage
import com.pocketmoe.app.core.device.MemoryPressureLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatBudgetTest {
    private fun msg(role: String, text: String) = ChatMessage(role, text)

    @Test fun promptBudgetReservesOutputAndImageTokens() {
        assertEquals(4096 - 512, ChatBudget.promptBudget(4096, 512, false))
        assertEquals(4096 - 512 - 1024, ChatBudget.promptBudget(4096, 900, true))
        assertEquals(256, ChatBudget.promptBudget(512, 512, true))
        assertEquals(4096 - 512 - 2048, ChatBudget.promptBudgetForImages(4096, 512, 2))
        assertEquals(256, ChatBudget.promptBudgetForImages(512, 512, 4))
    }

    @Test fun imageLimitFollowsRamTier() {
        val gib = 1024L * 1024 * 1024
        assertEquals(1, ChatBudget.maxChatImages(8L * gib))
        assertEquals(2, ChatBudget.maxChatImages(12L * gib))
        assertEquals(4, ChatBudget.maxChatImages(16L * gib))
    }

    @Test fun trimHistoryDropsOldestCompleteTurnAndKeepsLastUser() {
        val history = listOf(
            msg(ChatMessage.USER, "u1"),
            msg(ChatMessage.ASSISTANT, "a1"),
            msg(ChatMessage.USER, "u2"),
            msg(ChatMessage.ASSISTANT, "a2"),
            msg(ChatMessage.USER, "u3"),
        )
        val result = ChatBudget.trimHistory(history, 30) { it.size * 10 }
        assertEquals(2, result.dropped)
        assertEquals(3, result.history.size)
        assertEquals("u2", result.history.first().text)
        assertEquals("u3", result.history.last().text)
    }

    @Test fun trimHistoryStopsWhenOnlyLastUserMessageRemains() {
        val history = listOf(msg(ChatMessage.USER, "only"))
        val result = ChatBudget.trimHistory(history, 1) { 999 }
        assertEquals(0, result.dropped)
        assertEquals(1, result.history.size)
    }

    @Test fun findsEarliestStopString() {
        assertEquals(3, ChatBudget.findStopIndex("abcSTOPdefEND", listOf("END", "STOP")))
        assertNull(ChatBudget.findStopIndex("abc", listOf("NO")))
        assertNull(ChatBudget.findStopIndex("abc", listOf("")))
    }

    @Test fun pressureCapRecoversInDoublingSteps() {
        assertEquals(2048, ChatBudget.restorePressureCap(1024, 4096, MemoryPressureLevel.NORMAL))
        assertEquals(4096, ChatBudget.restorePressureCap(2048, 4096, MemoryPressureLevel.NORMAL))
        assertEquals(4096, ChatBudget.restorePressureCap(4096, 4096, MemoryPressureLevel.NORMAL))
        assertEquals(1024, ChatBudget.restorePressureCap(2048, 4096, MemoryPressureLevel.CRITICAL))
    }
}
