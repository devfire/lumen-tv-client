package com.lumen.tv.data

import java.io.IOException

/**
 * Stable machine-readable error codes (`../lumen-tv/src/error.rs:code()`).
 * Branch on [ApiErrorCode], never on HTTP status: 409 alone covers four codes.
 */
sealed interface ApiErrorCode {
    data object BadRequest : ApiErrorCode
    data object Forbidden : ApiErrorCode
    data object Unauthorized : ApiErrorCode
    data object MethodNotAllowed : ApiErrorCode
    data object PayloadTooLarge : ApiErrorCode
    data object UnsupportedMediaType : ApiErrorCode
    data object Cancelled : ApiErrorCode
    data object NotFound : ApiErrorCode
    data object NeedsRelink : ApiErrorCode
    data object SyncConflict : ApiErrorCode
    data object CacheLocked : ApiErrorCode
    data object PairingExpired : ApiErrorCode
    data object PairingLocked : ApiErrorCode
    data object PairingAlreadyApproved : ApiErrorCode
    data object RateLimited : ApiErrorCode
    data object UpstreamError : ApiErrorCode
    data object SyncTokenRejected : ApiErrorCode
    data object ConfigError : ApiErrorCode
    data object DbError : ApiErrorCode
    data object IoError : ApiErrorCode
    data object CryptoError : ApiErrorCode
    data object InternalError : ApiErrorCode
    /** Forward-compatible fallback for codes this client predates. */
    data class Unknown(val raw: String) : ApiErrorCode

    companion object {
        fun fromWire(code: String): ApiErrorCode = when (code) {
            "bad_request" -> BadRequest
            "forbidden" -> Forbidden
            "unauthorized" -> Unauthorized
            "method_not_allowed" -> MethodNotAllowed
            "payload_too_large" -> PayloadTooLarge
            "unsupported_media_type" -> UnsupportedMediaType
            "cancelled" -> Cancelled
            "not_found" -> NotFound
            "needs_relink" -> NeedsRelink
            "sync_conflict" -> SyncConflict
            "cache_locked" -> CacheLocked
            "pairing_expired" -> PairingExpired
            "pairing_locked" -> PairingLocked
            "pairing_already_approved" -> PairingAlreadyApproved
            "rate_limited" -> RateLimited
            "upstream_error" -> UpstreamError
            "sync_token_rejected" -> SyncTokenRejected
            "config_error" -> ConfigError
            "db_error" -> DbError
            "io_error" -> IoError
            "crypto_error" -> CryptoError
            "internal_error" -> InternalError
            else -> Unknown(code)
        }
    }
}

/** Outcome of one API call. `IOException`/timeouts are [Network], never `Http`. */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>

    data class Http(
        val code: ApiErrorCode,
        val status: Int,
        val retryAfterSecs: Long? = null,
    ) : ApiResult<Nothing>

    data class Network(val error: IOException) : ApiResult<Nothing>

    /** A successful status with a body this client cannot read; asking again will not help. */
    data object Malformed : ApiResult<Nothing>
}

/** True for errors that must never drop the slideshow (keep last image, retry). */
fun ApiResult<*>.isTransient(): Boolean = when (this) {
    is ApiResult.Ok, ApiResult.Malformed -> false
    is ApiResult.Network -> true
    is ApiResult.Http -> code is ApiErrorCode.RateLimited ||
        code is ApiErrorCode.Cancelled ||
        code is ApiErrorCode.UpstreamError ||
        code is ApiErrorCode.SyncTokenRejected ||
        code is ApiErrorCode.SyncConflict ||
        code is ApiErrorCode.CacheLocked ||
        status == 408 ||
        status == 429 ||
        status in 500..599
}
