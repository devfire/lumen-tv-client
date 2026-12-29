package com.lumen.tv.data

/**
 * Shared retry policy for every ViewModel.
 *
 * A server-supplied `Retry-After` is clamped into [0, [MAX_RETRY_AFTER_SECS]]
 * before it is ever multiplied into milliseconds: an unbounded value can
 * overflow to a negative delay (hammering the server) or stall the app for
 * days. Callers always go through [retryDelayMs] instead of doing their own
 * `retryAfter * 1000` arithmetic.
 */
const val MAX_RETRY_AFTER_SECS = 300L

/** Clamp a raw `Retry-After` into a sane range; `null` (absent/unparsable) stays `null`. */
fun clampRetryAfterSecs(secs: Long?): Long? = secs?.coerceIn(0L, MAX_RETRY_AFTER_SECS)

/** Capped reconnect backoff: 5 → 10 → 20 → 60 s, reset on success. */
fun reconnectDelayMs(attempt: Int): Long = when {
    attempt <= 0 -> 5_000L
    attempt == 1 -> 10_000L
    attempt == 2 -> 20_000L
    else -> 60_000L
}

/**
 * Delay before the next retry: the clamped `Retry-After` when present
 * (minimum 1 s), otherwise the capped backoff for [attempt].
 */
fun retryDelayMs(retryAfterSecs: Long?, attempt: Int): Long =
    clampRetryAfterSecs(retryAfterSecs)?.coerceAtLeast(1)?.times(1000)
        ?: reconnectDelayMs(attempt)
