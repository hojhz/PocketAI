package com.pocketmoe.app.core.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 本机日期时间描述（纯 Kotlin，不联网）。
 * 输出格式：`yyyy-MM-dd HH:mm:ss 星期X（ZoneId，UTC±HH:mm）`，
 * 例如 `2026-12-24 18:30:00 星期四（Asia/Shanghai，UTC+08:00）`。
 */
object DateTimeTool {
    private val DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    private val WEEKDAYS = arrayOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")

    fun describe(zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): String {
        val zoned = now.atZone(zone)
        val weekday = WEEKDAYS[zoned.dayOfWeek.value - 1]
        val offset = zoned.offset
        val offsetText = if (offset.totalSeconds == 0) "UTC+00:00" else "UTC${offset.id}"
        return "${zoned.format(DATE_TIME_FORMAT)} $weekday（${zone.id}，$offsetText）"
    }
}
