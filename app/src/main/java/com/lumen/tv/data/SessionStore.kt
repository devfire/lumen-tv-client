package com.lumen.tv.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import coil3.SingletonImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "lumen_session",
    // A damaged file would otherwise fail every launch; start over at server setup.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    produceMigrations = { listOf(SessionStore.OriginOnlyServerUrl) },
)

/** Slideshow advance interval bounds/default, shared by store and ViewModels. */
const val MIN_INTERVAL_SECS = 5
const val MAX_INTERVAL_SECS = 120
const val DEFAULT_INTERVAL_SECS = MIN_INTERVAL_SECS

fun clampIntervalSecs(secs: Int): Int = secs.coerceIn(MIN_INTERVAL_SECS, MAX_INTERVAL_SECS)

/** Prefix of the per-media video resume keys (one `longPreferencesKey` per media id). */
private const val VIDEO_RESUME_PREFIX = "video_resume_"

data class Session(
    val serverUrl: String = "",
    val deviceToken: String? = null,
    val deviceId: Long? = null,
    val deviceName: String? = null,
    /** Last album picked on the picker; null = whole library. Highlight only — route carries the pick. */
    val albumId: Long? = null,
    val sizeBucket: SizeBucket = SizeBucket.P1080,
    val intervalSecs: Int = DEFAULT_INTERVAL_SECS,
    /** Album picker sort order (`AlbumSort` name); unknown → title order. */
    val albumSort: String = AlbumSort.Title.name,
) {
    /** Keeps the bearer token out of logs and crash reports. */
    override fun toString(): String = "Session(deviceId=$deviceId, paired=${deviceToken != null})"
}

/** Playback settings, exposed without credentials so observers never trigger a token decrypt. */
data class SessionSettings(
    val sizeBucket: SizeBucket = SizeBucket.P1080,
    val intervalSecs: Int = DEFAULT_INTERVAL_SECS,
)

/**
 * Preferences DataStore `lumen_session` (excluded from cloud backup and device transfer).
 * Missing/empty `serverUrl` or null token → setup/pairing, never TV API.
 *
 * The bearer token is encrypted at rest using [tokenCrypto] (Android Keystore AES-256-GCM
 * by default). [cachedToken] and [cachedServerOrigin] mirror the persisted session for the
 * synchronous OkHttp auth interceptor; refresh them with [refreshCache] at startup.
 */
class SessionStore(
    context: Context,
    private val store: DataStore<Preferences> = context.sessionDataStore,
    private val tokenCrypto: TokenCrypto = AndroidKeystoreTokenCrypto(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clearImageCache: suspend () -> Unit = {
        clearCoilCaches(context.applicationContext ?: context, io)
    },
) {
    @Volatile
    var cachedToken: String? = null
        private set

    @Volatile
    var cachedServerOrigin: HttpUrl? = null
        private set

    val session: Flow<Session> = store.data.map { p ->
        val token = p[Keys.EncryptedDeviceToken]?.let { (readToken(it) as? Decryption.Ok)?.token }
            ?: p[Keys.LegacyDeviceToken]
        Session(
            serverUrl = p[Keys.ServerUrl] ?: "",
            deviceToken = token,
            deviceId = p[Keys.DeviceId],
            deviceName = p[Keys.DeviceName],
            albumId = p[Keys.AlbumId],
            sizeBucket = SizeBucket.fromWire(p[Keys.SizeBucket]),
            intervalSecs = p[Keys.IntervalSecs] ?: DEFAULT_INTERVAL_SECS,
            albumSort = p[Keys.AlbumSort] ?: AlbumSort.Title.name,
        )
    }
        .distinctUntilChanged()
        .flowOn(io)

    val settings: Flow<SessionSettings> = store.data.map { p ->
        SessionSettings(
            sizeBucket = SizeBucket.fromWire(p[Keys.SizeBucket]),
            intervalSecs = clampIntervalSecs(p[Keys.IntervalSecs] ?: DEFAULT_INTERVAL_SECS),
        )
    }
        .distinctUntilChanged()
        .flowOn(io)

    /** Decrypted token for [lastCiphertext]; a Keystore decrypt runs once per stored ciphertext. */
    private val tokenLock = Any()
    private var lastCiphertext: String? = null
    private var lastDecryption: Decryption? = null

    /**
     * A readable token is also published to [cachedToken], so [session] never reports a
     * token that the auth interceptor doesn't send (the resulting 401 would sign out).
     */
    private fun readToken(encrypted: String): Decryption = synchronized(tokenLock) {
        if (lastCiphertext == encrypted) return@synchronized lastDecryption!!
        tokenCrypto.decrypt(encrypted).also {
            lastCiphertext = encrypted
            lastDecryption = it
            if (it is Decryption.Ok) cachedToken = it.token
        }
    }

    /**
     * Load persisted token and server origin into memory; call once at startup.
     *
     * Migrates any legacy plaintext `device_token` to encrypted storage in place, and
     * drops ciphertext that can never be read (e.g. after a keystore wipe) so the UI
     * cleanly re-pairs. A keystore that is merely unavailable keeps the pairing.
     */
    suspend fun refreshCache() {
        val prefs = store.data.first()
        val encrypted = prefs[Keys.EncryptedDeviceToken]
        val legacy = prefs[Keys.LegacyDeviceToken]
        if (encrypted != null) {
            when (readToken(encrypted)) {
                is Decryption.Ok -> if (legacy != null) {
                    store.edit { it.remove(Keys.LegacyDeviceToken) }
                }
                Decryption.Corrupt -> {
                    store.edit {
                        it.remove(Keys.EncryptedDeviceToken)
                        it.remove(Keys.LegacyDeviceToken)
                        it.remove(Keys.DeviceId)
                        it.remove(Keys.DeviceName)
                    }
                    cachedToken = null
                }
                Decryption.Unavailable -> Unit
            }
        } else if (legacy != null) {
            val reEncrypted = try {
                tokenCrypto.encrypt(legacy)
            } catch (e: Exception) {
                // Keystore failures share no narrower supertype. Migrate on a later launch.
                Log.w("SessionStore", "Failed to encrypt the stored token", e)
                null
            }
            if (reEncrypted != null) {
                store.edit {
                    it[Keys.EncryptedDeviceToken] = reEncrypted
                    it.remove(Keys.LegacyDeviceToken)
                }
            }
            cachedToken = legacy
        }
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
        val encrypted = tokenCrypto.encrypt(token)
        store.edit {
            it[Keys.EncryptedDeviceToken] = encrypted
            it.remove(Keys.LegacyDeviceToken)
            it[Keys.DeviceId] = deviceId
            it[Keys.DeviceName] = deviceName
        }
        cachedToken = token
        synchronized(tokenLock) {
            lastCiphertext = encrypted
            lastDecryption = Decryption.Ok(token)
        }
    }

    suspend fun setIntervalSecs(secs: Int) {
        store.edit { it[Keys.IntervalSecs] = clampIntervalSecs(secs) }
    }

    /** Record the pick. */
    suspend fun setAlbumId(albumId: Long?) {
        store.edit {
            if (albumId == null) it.remove(Keys.AlbumId) else it[Keys.AlbumId] = albumId
        }
    }


    suspend fun setAlbumSort(sort: String) {
        store.edit { it[Keys.AlbumSort] = sort }
    }

    /** Where a video was left off (ms), so a restart resumes it; 0 when never started or finished. */
    suspend fun videoResumeMs(mediaId: Long): Long =
        store.data.first()[longPreferencesKey(VIDEO_RESUME_PREFIX + mediaId)] ?: 0L

    /** Non-positive clears the entry (a finished or never-started video starts over). */
    suspend fun setVideoResumeMs(mediaId: Long, ms: Long) {
        val key = longPreferencesKey(VIDEO_RESUME_PREFIX + mediaId)
        store.edit { if (ms > 0) it[key] = ms else it.remove(key) }
    }

    /** Resume positions name media of one server pairing only; sign-out must not leak them. */
    private fun MutablePreferences.removeVideoResumes() {
        asMap().keys.map { it.name }
            .filter { it.startsWith(VIDEO_RESUME_PREFIX) }
            .forEach { remove(longPreferencesKey(it)) }
    }

    suspend fun setSizeBucket(bucket: SizeBucket) {
        store.edit { it[Keys.SizeBucket] = bucket.wire }
    }

    /**
     * Persist server URL, interval and size bucket (and optionally clear the
     * token) in one edit: three separate edits could leave a partial save
     * behind if the process died between them.
     */
    suspend fun saveSettings(
        serverUrl: String,
        intervalSecs: Int,
        sizeBucket: SizeBucket,
        clearToken: Boolean = false,
    ) {
        store.edit {
            it[Keys.ServerUrl] = serverUrl
            it[Keys.IntervalSecs] = clampIntervalSecs(intervalSecs)
            it[Keys.SizeBucket] = sizeBucket.wire
            if (clearToken) {
                it.remove(Keys.EncryptedDeviceToken)
                it.remove(Keys.LegacyDeviceToken)
                it.remove(Keys.DeviceId)
                it.remove(Keys.DeviceName)
                it.removeVideoResumes()
            }
        }
        cachedServerOrigin = LumenApi.normalizeBaseUrl(serverUrl)
        if (clearToken) {
            cachedToken = null
            synchronized(tokenLock) {
                lastCiphertext = null
                lastDecryption = null
            }
            clearImageCache()
        }
    }

    /** Clear persisted credentials and purge cached private photos from memory and disk. */
    suspend fun clearToken() {
        store.edit {
            it.remove(Keys.EncryptedDeviceToken)
            it.remove(Keys.LegacyDeviceToken)
            it.remove(Keys.DeviceId)
            it.remove(Keys.DeviceName)
            it.removeVideoResumes()
        }
        cachedToken = null
        synchronized(tokenLock) {
            lastCiphertext = null
            lastDecryption = null
        }
        clearImageCache()
    }

    private object Keys {
        val ServerUrl = stringPreferencesKey("server_url")
        val LegacyDeviceToken = stringPreferencesKey("device_token")
        val EncryptedDeviceToken = stringPreferencesKey("device_token_enc")
        val DeviceId = longPreferencesKey("device_id")
        val DeviceName = stringPreferencesKey("device_name")
        val AlbumId = longPreferencesKey("album_id")
        val SizeBucket = stringPreferencesKey("size_bucket")
        val IntervalSecs = intPreferencesKey("interval_secs")
        val AlbumSort = stringPreferencesKey("album_sort")
    }

    companion object {
        /**
         * Older builds stored credentials and sub-paths as typed. Rewrite such a URL to its
         * origin, which is all that requests ever used, before anything reads it.
         */
        internal val OriginOnlyServerUrl = object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences): Boolean {
                val url = currentData[Keys.ServerUrl] ?: return false
                return LumenApi.serverAddressError(url) != null && LumenApi.originOf(url) != null
            }

            override suspend fun migrate(currentData: Preferences): Preferences {
                val prefs = currentData.toMutablePreferences()
                prefs[Keys.ServerUrl] = LumenApi.originOf(prefs[Keys.ServerUrl]!!).toString()
                return prefs
            }

            override suspend fun cleanUp() = Unit
        }
    }
}

internal suspend fun clearCoilCaches(
    context: Context,
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    try {
        val imageLoader = SingletonImageLoader.get(context)
        imageLoader.memoryCache?.clear()
        withContext(io) {
            imageLoader.diskCache?.clear()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("SessionStore", "Failed to clear image cache on sign-out", e)
    }
}
