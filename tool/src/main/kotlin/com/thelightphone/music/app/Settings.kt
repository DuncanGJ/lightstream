package com.thelightphone.music.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.playback.Player
import com.thelightphone.music.server.MusicServer
import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.music.server.ServerKind
import kotlinx.coroutines.flow.first

/**
 * Dev/debug tunables surfaced in Settings. Defaults live with the modules that consume them
 * ([TrackCache], [Player], [MusicServer]) — this class only mirrors them, so they can't drift.
 */
data class Tunables(
    val cacheBudgetMb: Int = (TrackCache.DEFAULT_BUDGET_BYTES / (1024L * 1024L)).toInt(),
    val prefetchDepth: Int = Player.DEFAULT_PREFETCH_DEPTH,
    val streamBitrateKbps: Int = MusicServer.STREAM_BITRATE_KBPS,
)

/** The persisted settings: server credentials, tunables and the queued-flash time. */
interface SettingsStore {
    /** Null until the user has saved a server. Credentials saved without a kind are Subsonic. */
    suspend fun loadCredentials(): ServerCredentials?
    suspend fun saveCredentials(creds: ServerCredentials)
    suspend fun loadTunables(): Tunables
    suspend fun saveTunables(tunables: Tunables)
    suspend fun loadQueuedFlashMs(): Long
    suspend fun saveQueuedFlashMs(ms: Long)

    companion object {
        const val DEFAULT_QUEUED_FLASH_MS = 800L
    }
}

/** [SettingsStore] over the tool's shared Preferences DataStore. */
class DataStoreSettings(private val dataStore: DataStore<Preferences>) : SettingsStore {
    private companion object {
        // The "subsonic_" keys hold either kind's values. Renaming them signs out existing installs.
        val SERVER_KIND = stringPreferencesKey("server_kind")
        val BASE_URL = stringPreferencesKey("subsonic_base_url")
        val USERNAME = stringPreferencesKey("subsonic_username")
        val PASSWORD = stringPreferencesKey("subsonic_password")
        val QUEUED_FLASH_MS = longPreferencesKey("queued_flash_ms")
        val CACHE_BUDGET_MB = intPreferencesKey("cache_budget_mb")
        val PREFETCH_DEPTH = intPreferencesKey("prefetch_depth")
        val STREAM_BITRATE_KBPS = intPreferencesKey("stream_bitrate_kbps")
    }

    override suspend fun loadTunables(): Tunables {
        val prefs = dataStore.data.first()
        val defaults = Tunables()
        return Tunables(
            cacheBudgetMb = prefs[CACHE_BUDGET_MB] ?: defaults.cacheBudgetMb,
            prefetchDepth = prefs[PREFETCH_DEPTH] ?: defaults.prefetchDepth,
            streamBitrateKbps = prefs[STREAM_BITRATE_KBPS] ?: defaults.streamBitrateKbps,
        )
    }

    override suspend fun saveTunables(tunables: Tunables) {
        dataStore.edit {
            it[CACHE_BUDGET_MB] = tunables.cacheBudgetMb
            it[PREFETCH_DEPTH] = tunables.prefetchDepth
            it[STREAM_BITRATE_KBPS] = tunables.streamBitrateKbps
        }
    }

    override suspend fun loadQueuedFlashMs(): Long =
        dataStore.data.first()[QUEUED_FLASH_MS] ?: SettingsStore.DEFAULT_QUEUED_FLASH_MS

    override suspend fun saveQueuedFlashMs(ms: Long) {
        dataStore.edit { it[QUEUED_FLASH_MS] = ms }
    }

    override suspend fun loadCredentials(): ServerCredentials? {
        val prefs = dataStore.data.first()
        val url = prefs[BASE_URL]
        val user = prefs[USERNAME]
        val pass = prefs[PASSWORD]
        return if (!url.isNullOrBlank() && !user.isNullOrBlank() && pass != null) {
            val kind = ServerKind.entries.firstOrNull { it.name == prefs[SERVER_KIND] } ?: ServerKind.Subsonic
            ServerCredentials(kind, url, user, pass)
        } else {
            null
        }
    }

    override suspend fun saveCredentials(creds: ServerCredentials) {
        dataStore.edit {
            it[SERVER_KIND] = creds.kind.name
            it[BASE_URL] = creds.baseUrl
            it[USERNAME] = creds.username
            it[PASSWORD] = creds.password
        }
    }
}
