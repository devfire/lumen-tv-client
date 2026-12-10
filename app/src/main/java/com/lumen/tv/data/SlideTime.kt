package com.lumen.tv.data

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

private const val MAX_ZONE_OFFSET_SECS = 18 * 3600L // ZoneOffset bounds: ±18:00 (±64800s)

/**
 * Capture timestamp in its own zone: `taken_at`/`tz_offset` are both
 * milliseconds. Never format in the device's local zone (double shift).
 *
 * Clamps out-of-range offsets to [ZoneOffset.MIN]..[ZoneOffset.MAX] so
 * corrupt EXIF timezone metadata cannot crash composition with a
 * [java.time.DateTimeException].
 */
fun captureTime(takenAtMs: Long, tzOffsetMs: Long): LocalDateTime {
    val offsetSecs = (tzOffsetMs / 1000L).coerceIn(-MAX_ZONE_OFFSET_SECS, MAX_ZONE_OFFSET_SECS).toInt()
    val offset = ZoneOffset.ofTotalSeconds(offsetSecs)
    return Instant.ofEpochMilli(takenAtMs).atOffset(offset).toLocalDateTime()
}
