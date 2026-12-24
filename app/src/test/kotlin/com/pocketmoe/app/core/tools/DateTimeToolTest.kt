package com.pocketmoe.app.core.tools

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DateTimeToolTest {
    @Test fun formatsShanghaiExample() {
        val text = DateTimeTool.describe(
            ZoneId.of("Asia/Shanghai"),
            Instant.parse("2026-12-24T10:30:00Z"),
        )
        assertEquals("2026-12-24 18:30:00 星期四（Asia/Shanghai，UTC+08:00）", text)
    }

    @Test fun formatsUtc() {
        assertEquals(
            "2026-12-24 10:30:00 星期四（UTC，UTC+00:00）",
            DateTimeTool.describe(ZoneId.of("UTC"), Instant.parse("2026-12-24T10:30:00Z")),
        )
    }

    @Test fun negativeOffsetAndDaylightSaving() {
        assertEquals(
            "2026-12-24 05:30:00 星期四（America/New_York，UTC-05:00）",
            DateTimeTool.describe(
                ZoneId.of("America/New_York"),
                Instant.parse("2026-12-24T10:30:00Z"),
            ),
        )
        assertEquals(
            "2026-07-04 06:30:00 星期六（America/New_York，UTC-04:00）",
            DateTimeTool.describe(
                ZoneId.of("America/New_York"),
                Instant.parse("2026-07-04T10:30:00Z"),
            ),
        )
    }

    @Test fun rollsOverDateAtMidnight() {
        assertEquals(
            "2026-12-25 00:00:00 星期五（Asia/Shanghai，UTC+08:00）",
            DateTimeTool.describe(
                ZoneId.of("Asia/Shanghai"),
                Instant.parse("2026-12-24T16:00:00Z"),
            ),
        )
    }

    @Test fun mapsAllWeekdays() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val expected = listOf(
            "2026-12-21T04:00:00Z" to "2026-12-21 12:00:00 星期一",
            "2026-12-22T04:00:00Z" to "2026-12-22 12:00:00 星期二",
            "2026-12-23T04:00:00Z" to "2026-12-23 12:00:00 星期三",
            "2026-12-24T04:00:00Z" to "2026-12-24 12:00:00 星期四",
            "2026-12-25T04:00:00Z" to "2026-12-25 12:00:00 星期五",
            "2026-12-26T04:00:00Z" to "2026-12-26 12:00:00 星期六",
            "2026-12-27T04:00:00Z" to "2026-12-27 12:00:00 星期日",
        )
        for ((instant, prefix) in expected) {
            val text = DateTimeTool.describe(shanghai, Instant.parse(instant))
            assertTrue("$text should start with $prefix", text.startsWith(prefix))
        }
    }

    @Test fun padsDateAndTimeComponents() {
        assertEquals(
            "2026-01-05 01:02:03 星期一（UTC，UTC+00:00）",
            DateTimeTool.describe(ZoneId.of("UTC"), Instant.parse("2026-01-05T01:02:03Z")),
        )
    }

    @Test fun halfHourAndNegativeFixedOffsets() {
        assertEquals(
            "2026-12-24 16:00:00 星期四（Asia/Kolkata，UTC+05:30）",
            DateTimeTool.describe(
                ZoneId.of("Asia/Kolkata"),
                Instant.parse("2026-12-24T10:30:00Z"),
            ),
        )
        assertEquals(
            "2026-12-24 07:30:00 星期四（-03:00，UTC-03:00）",
            DateTimeTool.describe(
                ZoneOffset.ofHours(-3),
                Instant.parse("2026-12-24T10:30:00Z"),
            ),
        )
    }

    @Test fun subSecondInstantIsTruncatedToSeconds() {
        assertEquals(
            "2026-12-24 18:30:00 星期四（Asia/Shanghai，UTC+08:00）",
            DateTimeTool.describe(
                ZoneId.of("Asia/Shanghai"),
                Instant.parse("2026-12-24T10:30:00.987654321Z"),
            ),
        )
    }

    @Test fun defaultsUseSystemClockAndZone() {
        val text = DateTimeTool.describe()
        val pattern = Regex(
            """\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} 星期[一二三四五六日]（[^，]+，UTC[+-]\d{2}:\d{2}）""",
        )
        assertTrue("unexpected format: $text", pattern.matches(text))
    }
}
