package com.pocketmoe.app.core.text

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownLiteTest {
    @Test fun stripsBoldCodeAndHeadingMarkers() {
        assertEquals("hello bold and code", MarkdownLite.stripMarkdown("## hello **bold** and `code`"))
    }

    @Test fun leavesPlainTextAlone() {
        assertEquals("普通文本", MarkdownLite.stripMarkdown("普通文本"))
    }
}

