package com.lumen.tv.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Exact wire DTOs for the lumen-tv server (`../lumen-tv/src/http/`).
 *
 * Decoded with `ignoreUnknownKeys = true`: additive server fields must never
 * break the client. Never send unknown query keys (`deny_unknown_fields`
 * → 400): query builders live in [LumenApi] and only emit known keys.
 */

@Serializable
data class PairPollRequest(
    val device_code: String,
)

@Serializable
data class HealthStatus(
    val status: String,
)

@Serializable
data class PairStart(
    val device_code: String,
    val user_code: String,
    /** May be "/pair" when the Host header was unsafe; resolve against serverUrl. */
    val verify_url: String,
    val expires_in: Long,
    val interval: Long,
)

/** Discriminated on `status` (`pending`|`approved`). */
@Serializable
sealed class PairPoll {
    @Serializable
    @SerialName("pending")
    data class Pending(val interval: Long) : PairPoll()

    @Serializable
    @SerialName("approved")
    data class Approved(
        val device_id: Long,
        val device_name: String,
        val device_token: String,
    ) : PairPoll() {
        override fun toString(): String = "Approved(device_id=$device_id, device_name=$device_name)"
    }
}

@Serializable
data class Me(
    val device_id: Long,
    val device_name: String,
    val accounts: List<MeAccount> = emptyList(),
    val item_count: Long = 0,
)

@Serializable
data class MeAccount(
    val id: Long,
    val provider: String,
    val email: String? = null,
    /** Raw wire string (`ok|syncing|needs_relink`); map via [accountStatus]. */
    val status: String = "unknown",
)

enum class AccountStatus {
    Ok,
    Syncing,
    NeedsRelink,
    Unknown,
}

/** Server emits `ok|syncing|needs_relink`; anything else is [AccountStatus.Unknown]. */
fun MeAccount.accountStatus(): AccountStatus = when (status) {
    "ok" -> AccountStatus.Ok
    "syncing" -> AccountStatus.Syncing
    "needs_relink" -> AccountStatus.NeedsRelink
    else -> AccountStatus.Unknown
}

@Serializable
data class SlideItem(
    val id: Long,
    val width: Long? = null,
    val height: Long? = null,
    /** Milliseconds since epoch; render with [tz_offset], never device zone. */
    val taken_at: Long,
    /** Milliseconds east of UTC. */
    val tz_offset: Long,
    val location: String? = null,
    /** Always `/v1/media/{id}/image?size=`; resolve against baseUrl. */
    val image_url: String,
    /** Raw wire string (`photo|video|other`); map via [mediaKind]. */
    val kind: String = "photo",
    /** `/v1/media/{id}/video` for videos; omitted otherwise. Resolve against baseUrl. */
    val video_url: String? = null,
)

enum class MediaKind {
    Photo,
    Video,
    Other,
    Unknown,
}

/** Server emits `photo|video|other`; anything else is [MediaKind.Unknown]. */
fun SlideItem.mediaKind(): MediaKind = when (kind) {
    "photo" -> MediaKind.Photo
    "video" -> MediaKind.Video
    "other" -> MediaKind.Other
    else -> MediaKind.Unknown
}

@Serializable
data class Slide(
    val position: Long,
    val total: Long,
    val item: SlideItem,
)

@Serializable
data class PeekEntry(
    val position: Long,
    val item: SlideItem,
)

@Serializable
data class Peek(
    val total: Long,
    val items: List<PeekEntry> = emptyList(),
)

@Serializable
data class Album(
    val id: Long,
    val account_id: Long,
    /** Null when the provider sent no title. */
    val title: String? = null,
    /** Slideshow-visible photos (eligible, deduplicated). */
    val item_count: Long = 0,
    val provider_item_count: Long = 0,
    /** `/v1/media/{id}/image?size=720p` when the album has eligible photos. */
    val cover_image_url: String? = null,
    /**
     * Ms since epoch when the server first saw this album (providers send
     * no album creation date). `0` from servers predating the field.
     */
    val created_at: Long = 0,
)

@Serializable
data class Albums(
    val albums: List<Album> = emptyList(),
)


@Serializable
data class ApiErrorEnvelope(val error: ApiErrorBody)

@Serializable
data class ApiErrorBody(
    val code: String,
    val message: String = "",
)
