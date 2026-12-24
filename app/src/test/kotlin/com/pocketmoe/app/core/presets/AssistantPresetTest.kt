package com.pocketmoe.app.core.presets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantPresetTest {
    private val builtins = AssistantPresets.builtins()

    @Test fun builtinsContainAtLeastSevenPresets() {
        assertTrue(builtins.size >= 7)
        assertTrue(builtins.all { it.name.isNotBlank() && it.description.isNotBlank() && it.systemPrompt.isNotBlank() })
    }

    @Test fun builtinsStartWithGeneralAndUseKnownTools() {
        assertEquals(AssistantPresets.GENERAL_ID, builtins.first().id)
        assertEquals("通用助手", builtins.first().name)
        assertTrue(builtins.first().defaultTools.containsAll(ToolNames.ALL))
        for (preset in builtins) {
            assertTrue(preset.builtIn)
            assertTrue(preset.defaultTools.all { it in ToolNames.ALL })
            assertNull(
                preset.name,
                AssistantPresets.validate(
                    preset.name,
                    preset.systemPrompt,
                    preset.temperature,
                    preset.maxTokens,
                ),
            )
        }
    }

    @Test fun builtinsHaveUniqueIdsAndDocQaIsGrounded() {
        assertEquals(builtins.size, builtins.map { it.id }.toSet().size)
        assertEquals(1, builtins.count { it.id == AssistantPresets.GENERAL_ID })
        val docQa = builtins.first { it.id == "doc_qa" }
        assertEquals(listOf(ToolNames.KNOWLEDGE_SEARCH), docQa.defaultTools)
        assertTrue((docQa.temperature ?: 0f) <= 0.3f)
    }

    @Test fun toolNamesListTheFourBuiltinTools() {
        assertEquals(4, ToolNames.ALL.size)
        assertTrue(
            ToolNames.ALL.containsAll(
                listOf(
                    ToolNames.CALCULATOR,
                    ToolNames.DATETIME,
                    ToolNames.WEB_SEARCH,
                    ToolNames.KNOWLEDGE_SEARCH,
                ),
            ),
        )
    }

    @Test fun validateRejectsEmptyAndTooLongNames() {
        assertNotNull(AssistantPresets.validate("", "", null, null))
        assertNotNull(AssistantPresets.validate("   ", "", null, null))
        assertNotNull(AssistantPresets.validate("a".repeat(41), "", null, null))
        assertNull(AssistantPresets.validate("a".repeat(40), "", null, null))
        assertNull(AssistantPresets.validate("  通用  ", "", null, null))
    }

    @Test fun validateChecksPromptLength() {
        assertNull(AssistantPresets.validate("n", "p".repeat(4000), null, null))
        assertNotNull(AssistantPresets.validate("n", "p".repeat(4001), null, null))
    }

    @Test fun validateChecksTemperatureRange() {
        assertNotNull(AssistantPresets.validate("n", "", -0.1f, null))
        assertNotNull(AssistantPresets.validate("n", "", 2.1f, null))
        assertNotNull(AssistantPresets.validate("n", "", Float.NaN, null))
        assertNull(AssistantPresets.validate("n", "", 0f, null))
        assertNull(AssistantPresets.validate("n", "", 2f, null))
        assertNull(AssistantPresets.validate("n", "", null, null))
    }

    @Test fun validateChecksMaxTokensRange() {
        assertNotNull(AssistantPresets.validate("n", "", null, 63))
        assertNotNull(AssistantPresets.validate("n", "", null, 4097))
        assertNull(AssistantPresets.validate("n", "", null, 64))
        assertNull(AssistantPresets.validate("n", "", null, 4096))
        assertNull(AssistantPresets.validate("n", "", null, null))
    }

    @Test fun mergeSystemPromptHandlesEmptyInputs() {
        assertEquals("", AssistantPresets.mergeSystemPrompt("", ""))
        assertEquals("手动", AssistantPresets.mergeSystemPrompt("", "手动"))
        assertEquals("预设", AssistantPresets.mergeSystemPrompt("预设", ""))
        assertEquals("预设", AssistantPresets.mergeSystemPrompt("预设", "   "))
    }

    @Test fun mergeSystemPromptAppendsManualWithMarker() {
        val merged = AssistantPresets.mergeSystemPrompt("预设提示", "手动要求")
        assertEquals("预设提示" + AssistantPresets.MANUAL_APPEND_MARKER + "手动要求", merged)
        assertTrue(merged.indexOf("预设提示") < merged.indexOf("手动要求"))
        assertEquals(
            "预设提示" + AssistantPresets.MANUAL_APPEND_MARKER + "手动要求",
            AssistantPresets.mergeSystemPrompt("  预设提示 ", " 手动要求 "),
        )
    }

    @Test fun mergeSystemPromptDoesNotDuplicateIdenticalPrompt() {
        assertEquals("同一段", AssistantPresets.mergeSystemPrompt("同一段", "同一段"))
        assertEquals("同一段", AssistantPresets.mergeSystemPrompt("同一段", " 同一段 "))
    }

    @Test fun mergeSystemPromptTruncatesToLimit() {
        val merged = AssistantPresets.mergeSystemPrompt("p".repeat(5000), "m".repeat(5000))
        assertEquals(AssistantPresets.MAX_MERGED_PROMPT_LENGTH, merged.length)
        assertEquals(8000, merged.length)
        assertTrue(merged.startsWith("p".repeat(5000)))
        val expectedTail = "m".repeat(8000 - 5000 - AssistantPresets.MANUAL_APPEND_MARKER.length)
        assertEquals("p".repeat(5000) + AssistantPresets.MANUAL_APPEND_MARKER + expectedTail, merged)
    }

    @Test fun copyOfCreatesCustomCopyWithNewId() {
        val original = builtins.first()
        val copy = AssistantPresets.copyOf(original, builtins)
        assertNotEquals(original.id, copy.id)
        assertFalse(copy.builtIn)
        assertEquals("通用助手 副本", copy.name)
        assertEquals(original.systemPrompt, copy.systemPrompt)
        assertEquals(original.defaultTools, copy.defaultTools)
        assertEquals(original.temperature, copy.temperature)
        assertNull(
            AssistantPresets.validate(copy.name, copy.systemPrompt, copy.temperature, copy.maxTokens),
        )
    }

    @Test fun copyOfAddsSequenceForDuplicateNames() {
        val original = AssistantPreset(id = "custom", name = "我的助手", builtIn = false)
        val first = AssistantPresets.copyOf(original, listOf(original))
        assertEquals("我的助手 副本", first.name)
        val second = AssistantPresets.copyOf(original, listOf(original, first))
        assertEquals("我的助手 副本 2", second.name)
        val third = AssistantPresets.copyOf(original, listOf(original, first, second))
        assertEquals("我的助手 副本 3", third.name)
        assertEquals(3, setOf(first.id, second.id, third.id).size)
    }

    @Test fun copyOfKeepsNameWithinValidationLimit() {
        val long = AssistantPreset(id = "long", name = "名".repeat(40))
        val copy = AssistantPresets.copyOf(long, listOf(long))
        assertEquals(40, copy.name.length)
        assertNull(AssistantPresets.validate(copy.name, copy.systemPrompt, copy.temperature, copy.maxTokens))
    }
}
