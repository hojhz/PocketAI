package com.pocketmoe.app.core.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeFencesTest {
    @Test fun splitsProseAndCodeWithLanguage() {
        val raw = "hello\n```kotlin\nval x = 1\n```\nbye"
        val segments = CodeFences.split(raw)
        assertEquals(3, segments.size)
        assertFalse(segments[0].isCode)
        assertEquals("hello", segments[0].text)
        assertTrue(segments[1].isCode)
        assertEquals("kotlin", segments[1].language)
        assertEquals("val x = 1", segments[1].text)
        assertFalse(segments[2].isCode)
        assertEquals("bye", segments[2].text)
    }

    @Test fun plainTextIsSingleProseSegment() {
        val segments = CodeFences.split("没有代码")
        assertEquals(1, segments.size)
        assertFalse(segments[0].isCode)
        assertEquals("没有代码", segments[0].text)
    }

    @Test fun unterminatedFenceBecomesCode() {
        val segments = CodeFences.split("see:\n```\nline1\nline2")
        assertEquals(2, segments.size)
        assertTrue(segments[1].isCode)
        assertEquals("line1\nline2", segments[1].text)
    }

    @Test fun emptyInputGivesNoSegments() {
        assertEquals(0, CodeFences.split("").size)
    }
}
