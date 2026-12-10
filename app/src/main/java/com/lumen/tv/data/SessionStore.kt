package com.lumen.tv.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore("lumen_session")

data class Session(
    val serverUrl: String = "",
    val deviceToken: String? = null,
    val deviceId: Long? = null,
    val deviceName: String? = null,
    /** Null/0 → start from beginning; else resume from `position - 1`. */
    val position: Long? = null,
    /** Last album picked on the picker; null = whole library. Highlight only — route carries the pick. */
    val albumId: Long? = null,
    val sizeBucket: String = DEFAULT_SIZE,
    val intervalSecs: Int = 5,
)

/**
 * Preferences DataStore `lumen_session` (excluded from cloud backup).
 * Missing/empty `serverUrl` or null token → setup/pairing, never TV API.
 *
 * [cachedToken] and [cachedServerOrigin] mirror the persisted session for the
 * synchronous OkHttp auth interceptor; refresh them with [refreshCache] at startup.
 */
class SessionStore(
    context: Context,
    private val store: DataStore<Preferences> = context.sessionDataStore,
) {
    @Volatile
    var cachedToken: String? = null
        private set

    @Volatile
    var cachedServerOrigin: HttpUrl? = null
        private set

    val session: Flow<Session> = store.data.map { p ->
        Session(
            serverUrl = p[Keys.ServerUrl] ?: "",
            deviceToken = p[Keys.DeviceToken],
            deviceId = p[Keys.DeviceId],
            deviceName = p[Keys.DeviceName],
            position = p[Keys.Position],
            albumId = p[Keys.AlbumId],
            sizeBucket = p[Keys.SizeBucket] ?: DEFAULT_SIZE,
            intervalSecs = p[Keys.IntervalSecs] ?: 5,
        )
    }

    /** Load persisted token and server origin into memory; call once at startup. */
    suspend fun refreshCache() {
        val prefs = store.data.first()
        cachedToken = prefs[Keys.DeviceToken]
        cachedServerOrigin = prefs[Keys.ServerUrl]?.let { LumenApi.normalizeBaseUrl(it) }
    }

    suspend fun setServerUrl(url: String) {
        store.edit { it[Keys.ServerUrl] = url }
        cachedServerOrigin = LumenApi.normalizeBaseUrl(url)
    }

    /**
     * Persist pairing approval before emitting any navigation event: the
     * token is one-shot (server deletes the pairing row when minting it), so
     * a lost write orphans the device server-side.
     */
    suspend fun setPairing(token: String, deviceId: Long, deviceName: String) {
        store.edit {
            it[Keys.DeviceToken] = token
            it[Keys.DeviceId] = deviceId
            it[Keys.DeviceName] = deviceName
        }
        cachedToken = token
    }

    suspend fun setPosition(position: Long) {
        store.edit { it[Keys.Position] = position }
    }
    suspend fun setIntervalSecs(secs: Int) {
        store.edit { it[Keys.IntervalSecs] = secs.coerceIn(5, 120) }
    }

    /** Record the pick; a different album invalidates the stored whole-order position. */
    suspend fun setAlbumId(albumId: Long?) {
        store.edit {
            if (it[Keys.AlbumId] != albumId) it.remove(Keys.Position)
            if (albumId == null) it.remove(Keys.AlbumId) else it[Keys.AlbumId] = albumId
        }
    }


    suspend fun setSizeBucket(bucket: String) {
        store.edit { it[Keys.SizeBucket] = bucket.takeIf { b -> b in SizeBuckets } ?: DEFAULT_SIZE }
    }

    suspend fun clearToken() {
        store.edit {
            it.remove(Keys.DeviceToken)
            it.remove(Keys.DeviceId)
            it.remove(Keys.DeviceName)
        }
        cachedToken = null
    }

    private object Keys {
        val ServerUrl = stringPreferencesKey("server_url")
        val DeviceToken = stringPreferencesKey("device_token")
        val DeviceId = longPreferencesKey("device_id")
        val DeviceName = stringPreferencesKey("device_name")
        val Position = longPreferencesKey("position")
        val AlbumId = longPreferencesKey("album_id")
        val SizeBucket = stringPreferencesKey("size_bucket")
        val IntervalSecs = intPreferencesKey("interval_secs")
    }
}
