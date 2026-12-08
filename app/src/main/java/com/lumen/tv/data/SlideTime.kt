package com.lumen.tv.data

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Capture timestamp in its own zone: `taken_at`/`tz_offset` are both
 * milliseconds. Never format in the device's local zone (double shift).
 */
fun captureTime(takenAtMs: Long, tzOffsetMs: Long): LocalDateTime {
    val offset = ZoneOffset.ofTotalSeconds((tzOffsetMs / 1000).toInt())
    return Instant.ofEpochMilli(takenAtMs).atOffset(offset).toLocalDateTime()
}
