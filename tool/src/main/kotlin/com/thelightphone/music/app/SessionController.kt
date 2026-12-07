package com.thelightphone.music.app

import com.thelightphone.music.art.AlbumArt
import com.thelightphone.music.art.AndroidArtCodec
import com.thelightphone.music.cache.CacheDatabase
import com.thelightphone.music.cache.MetadataDao
import com.thelightphone.music.cache.MetadataDatabase
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.jellyfin.JellyfinClient
import com.thelightphone.music.downloads.Downloads
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.AudioSource
import com.thelightphone.music.playback.LightAudioPlaybackController
import com.thelightphone.music.playback.Player
import com.thelightphone.music.server.MusicServer
import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.music.server.ServerKind
import com.thelightphone.music.subsonic.SubsonicClient
import com.thelightphone.sdk.audio.LightAudio
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

/** Tells one server and account from another without storing the address a second time. */
private fun ServerCredentials.serverName(): String = "$kind|$baseUrl|$username".hashCode().toString()

/**
 * Saves [creds]. Ids belong to one server, so when [creds] names another server or account than
 * the saved one, the cached lists and the rolling copies in [audio] are deleted first: a crash
 * between the two steps then leaves caches that are empty, not caches of the wrong server.
 * A new password alone deletes nothing, and pinned downloads always stay (ADR-0008). [audio] is
 * the cache of the running session, which exists whenever a server is saved.
 */
internal suspend fun saveServer(creds: ServerCredentials, settings: SettingsStore, lists: MetadataDao, audio: TrackCache?) {
    val saved = settings.loadCredentials()
    if (saved != null && saved.serverName() != creds.serverName()) {
        lists.clearAll()
        audio?.clear()
    }
    settings.saveCredentials(creds)
}

/** The one place a [ServerKind] becomes its client. */
internal fun musicServer(creds: ServerCredentials, http: HttpClient, bitrateKbps: () -> Int): MusicServer =
    when (creds.kind) {
        ServerKind.Subsonic -> SubsonicClient(creds.baseUrl, creds.username, creds.password, http, bitrateKbps = bitrateKbps)
        ServerKind.Jellyfin -> JellyfinClient(creds.baseUrl, creds.username, creds.password, http, bitrateKbps)
    }

/**
 * The running app's state: the current [Session], the live tunables, and what Settings can do to
 * them. The production [AppControl]. [MusicApp] constructs one from the process-wide resources;
 * this class wires each Session from them and never reaches for a singleton.
 */
class SessionController(
    private val scope: CoroutineScope,
    private val http: HttpClient,
    private val db: CacheDatabase,
    private val metadataDb: MetadataDatabase,
    private val cacheDir: File,
    private val artDir: File,
    private val settings: SettingsStore,
    /** The SDK audio factory, captured from the first screen — detached playback outlives it. */
    private val audio: LightAudio,
) : AppControl {

    private val _session = MutableStateFlow<Session?>(null)
    override val session: StateFlow<Session?> = _session

    /** How long the queued indicator (＋ → dot) shows; Settings-tunable for on-device dialing. */
    private val _queuedFlashMs = MutableStateFlow(SettingsStore.DEFAULT_QUEUED_FLASH_MS)
    val queuedFlashMs: StateFlow<Long> = _queuedFlashMs

    /** Dev/debug tunables, applied live via suppliers — changing one never rebuilds the Player. */
    private val tunables = MutableStateFlow(Tunables())

    /** Apply what was persisted: tunables first, then a Session if a server is saved. */
    suspend fun restore() {
        _queuedFlashMs.value = settings.loadQueuedFlashMs()
        tunables.value = settings.loadTunables()
        settings.loadCredentials()?.let { configure(it) }
    }

    override suspend fun setCredentials(creds: ServerCredentials): String? {
        saveServer(creds, settings, metadataDb.metadataDao(), _session.value?.trackCache)
        val session = configure(creds)
        return session.server.pingError()
    }

    override suspend fun setQueuedFlashMs(ms: Long) {
        settings.saveQueuedFlashMs(ms)
        _queuedFlashMs.value = ms
    }

    override suspend fun setTunables(tunables: Tunables) {
        settings.saveTunables(tunables)
        this.tunables.value = tunables
    }

    /** The covers of downloaded tracks stay: such a track may next play with no network. */
    override suspend fun clearMetadataCache() {
        metadataDb.metadataDao().clearAll()
        _session.value?.let { it.art.clear(keep = it.trackCache.pinnedTracks.first().coverIds().toSet()) }
    }

    private fun configure(creds: ServerCredentials): Session {
        _session.value?.player?.release()
        val client = musicServer(creds, http) { tunables.value.streamBitrateKbps }
        val cache = TrackCache(
            db.cacheDao(),
            client,
            cacheDir,
            budgetBytes = { tunables.value.cacheBudgetMb * 1024L * 1024L },
        )
        val player = Player(
            cache,
            LightAudioPlaybackController(audio, scope),
            scope,
            prefetchDepth = { tunables.value.prefetchDepth },
            resolveRemote = { AudioSource.Remote(client.resolveStreamUrl(it)) },
        )
        val art = AlbumArt(client, artDir, AndroidArtCodec)
        val library = LibraryRepository(client, metadataDb.metadataDao())
        val session = Session(client, library, player, cache, Downloads(cache, library, scope, db.downloadedPlaylistDao(), creds.serverName()), art)
        _session.value = session
        scope.launch { session.downloads.refresh() }
        warmArtWith(session)
        return session
    }

    private var artWarmJob: Job? = null

    /**
     * Have the cover ready before Now Playing asks for it: produce it as soon as a track becomes
     * current, and the next track's while this one plays, so an auto-advance shows art at once.
     * The cover of every downloaded track is stored too, when a session starts and whenever the
     * downloaded tracks change.
     */
    private fun warmArtWith(session: Session) {
        artWarmJob?.cancel()
        artWarmJob = scope.launch {
            launch {
                combine(session.player.current, session.player.upcoming) { now, next ->
                    listOfNotNull(now?.coverArt, next.firstOrNull()?.track?.coverArt)
                }.distinctUntilChanged().collect { ids -> ids.forEach { session.art.warm(it) } }
            }
            session.trackCache.pinnedTracks.map { it.coverIds() }.distinctUntilChanged()
                .collectLatest { session.art.store(it) }
        }
    }
}

private fun List<Track>.coverIds(): List<String> = mapNotNull { it.coverArt }.distinct()
