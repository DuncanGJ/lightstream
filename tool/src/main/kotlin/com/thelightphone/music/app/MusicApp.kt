package com.thelightphone.music.app

import com.thelightphone.music.art.AlbumArt
import com.thelightphone.music.art.AndroidArtCodec
import com.thelightphone.music.cache.CacheDatabase
import com.thelightphone.music.cache.MetadataDatabase
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.playback.AudioSource
import com.thelightphone.music.playback.LightAudioPlaybackController
import com.thelightphone.music.playback.Player
import com.thelightphone.music.subsonic.SubsonicClient
import com.thelightphone.music.subsonic.SubsonicCredentials
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.buildDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

/**
 * One configured connection to the server and everything wired to it (CONTEXT.md: Session).
 * Rebuilt as a unit whenever credentials change. Screens beyond Home capture it at construction —
 * safe, because Settings (the only place a session is rebuilt) is reachable only from Home, so no
 * browse screen ever outlives a session swap.
 */
class Session(
    val subsonic: SubsonicClient,
    val library: LibraryRepository,
    val player: Player,
    val trackCache: TrackCache,
    val art: AlbumArt,
)

/**
 * What Settings can do to the running app — the seam that makes [SettingsViewModel] testable
 * without the real singletons behind it. [MusicApp] is the only production adapter.
 */
interface AppControl {
    val session: StateFlow<Session?>

    /** Persist + apply new credentials; null if the new server answers, else the failure reason. */
    suspend fun setCredentials(creds: SubsonicCredentials): String?
    suspend fun setQueuedFlashMs(ms: Long)
    suspend fun setTunables(tunables: Tunables)
    suspend fun clearMetadataCache()
}

/**
 * The composition root: owns the process-wide resources (HTTP client, Room databases, DataStore)
 * and wires each [Session] from them. There is no DI container in the SDK, so screens reach this
 * object exactly once — in their constructors / `createViewModel()` factories — and hand real
 * dependencies to their ViewModels; nothing below the UI layer knows MusicApp exists.
 * [start] is idempotent and safe to call from any screen.
 */
object MusicApp : AppControl {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false

    private lateinit var http: HttpClient
    private lateinit var db: CacheDatabase
    private lateinit var metadataDb: MetadataDatabase
    private lateinit var cacheDir: File
    private lateinit var artDir: File
    private lateinit var settings: SettingsStore

    /** The SDK audio factory, captured from the first screen — detached playback outlives it. */
    private lateinit var audio: LightAudio

    private val _session = MutableStateFlow<Session?>(null)
    override val session: StateFlow<Session?> = _session

    /** How long the queued indicator (＋ → dot) shows; Settings-tunable for on-device dialing. */
    private val _queuedFlashMs = MutableStateFlow(SettingsStore.DEFAULT_QUEUED_FLASH_MS)
    val queuedFlashMs: StateFlow<Long> = _queuedFlashMs

    /** Dev/debug tunables, applied live via suppliers — changing one never rebuilds the Player. */
    private val _tunables = MutableStateFlow(Tunables())
    val tunables: StateFlow<Tunables> = _tunables

    fun start(context: SealedLightContext, audio: LightAudio) {
        if (started) return
        started = true
        this.audio = audio
        http = HttpClient(OkHttp)
        db = context.buildDatabase(CacheDatabase::class.java, "trackcache.db")
        metadataDb = context.buildDatabase(MetadataDatabase::class.java, "metadata.db")
        cacheDir = File(context.filesDir, "trackcache")
        artDir = File(context.filesDir, "coverart")
        settings = DataStoreSettings(context.dataStore)
        appScope.launch {
            _queuedFlashMs.value = settings.loadQueuedFlashMs()
            _tunables.value = settings.loadTunables()
            settings.loadCredentials()?.let { configure(it) }
        }
    }

    private var artWarmJob: Job? = null

    /**
     * Have the cover ready before Now Playing asks for it: produce it as soon as a track becomes
     * current, and the next track's while this one plays, so an auto-advance shows art at once.
     */
    private fun warmArtWith(session: Session) {
        artWarmJob?.cancel()
        artWarmJob = appScope.launch {
            combine(session.player.current, session.player.upcoming) { now, next ->
                listOfNotNull(now?.coverArt, next.firstOrNull()?.track?.coverArt)
            }.distinctUntilChanged().collect { ids -> ids.forEach { session.art.warm(it) } }
        }
    }

    /**
     * The current session, for screens that are only reachable AFTER configuration (everything
     * Home links to besides Settings — Home itself gates on [session] being non-null).
     */
    fun requireSession(): Session =
        checkNotNull(_session.value) { "No session: this screen must only be reachable from a configured Home" }

    override suspend fun setCredentials(creds: SubsonicCredentials): String? {
        settings.saveCredentials(creds)
        val session = configure(creds)
        return session.subsonic.pingError()
    }

    override suspend fun setQueuedFlashMs(ms: Long) {
        settings.saveQueuedFlashMs(ms)
        _queuedFlashMs.value = ms
    }

    override suspend fun setTunables(tunables: Tunables) {
        settings.saveTunables(tunables)
        _tunables.value = tunables
    }

    override suspend fun clearMetadataCache() {
        metadataDb.metadataDao().clearAll()
        _session.value?.art?.clear()
    }

    private fun configure(creds: SubsonicCredentials): Session {
        _session.value?.player?.release()
        val client = SubsonicClient(
            creds,
            http,
            bitrateKbps = { _tunables.value.streamBitrateKbps },
        )
        val cache = TrackCache(
            db.cacheDao(),
            client,
            cacheDir,
            budgetBytes = { _tunables.value.cacheBudgetMb * 1024L * 1024L },
        )
        val player = Player(
            cache,
            LightAudioPlaybackController(audio, appScope),
            appScope,
            prefetchDepth = { _tunables.value.prefetchDepth },
            resolveRemote = { AudioSource.Remote(client.streamUrl(it)) },
        )
        val art = AlbumArt(client, artDir, AndroidArtCodec)
        val session = Session(client, LibraryRepository(client, metadataDb.metadataDao()), player, cache, art)
        _session.value = session
        warmArtWith(session)
        return session
    }
}
