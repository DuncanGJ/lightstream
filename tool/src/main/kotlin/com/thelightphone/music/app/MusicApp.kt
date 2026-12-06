package com.thelightphone.music.app

import com.thelightphone.music.art.AlbumArt
import com.thelightphone.music.cache.CacheDatabase
import com.thelightphone.music.cache.MetadataDatabase
import com.thelightphone.music.cache.PinState
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.downloads.Downloads
import com.thelightphone.music.downloads.GroupPins
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.Player
import com.thelightphone.music.server.MusicServer
import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.buildDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

/**
 * One configured connection to the server and everything wired to it (CONTEXT.md: Session).
 * Rebuilt as a unit whenever credentials change. Screens beyond Home capture it at construction —
 * safe, because Settings (the only place a session is rebuilt) is reachable only from Home, so no
 * browse screen ever outlives a session swap.
 */
class Session(
    val server: MusicServer,
    val library: LibraryRepository,
    val player: Player,
    val trackCache: TrackCache,
    val downloads: Downloads,
    val art: AlbumArt,
)

/**
 * What Settings can do to the running app — the seam that makes [SettingsViewModel] testable
 * without the real resources behind it. [SessionController] is the only production adapter.
 */
interface AppControl {
    val session: StateFlow<Session?>

    /** Persist + apply new credentials; null if the new server answers, else the failure reason. */
    suspend fun setCredentials(creds: ServerCredentials): String?
    suspend fun setQueuedFlashMs(ms: Long)
    suspend fun setTunables(tunables: Tunables)
    suspend fun clearMetadataCache()
}

/**
 * The composition root: builds the process-wide resources (HTTP client, Room databases, settings)
 * once and hands them to the [SessionController]. There is no DI container in the SDK, so screens
 * reach this object exactly once — in their constructors / `createViewModel()` factories — and hand
 * real dependencies to their ViewModels; nothing below the UI layer knows MusicApp exists.
 * [start] is idempotent and safe to call from any screen.
 */
object MusicApp {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // A flow, not a lateinit: the SDK may compose Home before its willShow() has called [start],
    // and a read that early must see "no session", not crash.
    private val controller = MutableStateFlow<SessionController?>(null)

    /** What Settings drives. Settings is reachable only from Home, which has started the app. */
    val control: AppControl get() = checkNotNull(controller.value) { "MusicApp.start has not run" }

    @OptIn(ExperimentalCoroutinesApi::class)
    val session: StateFlow<Session?> =
        controller.flatMapLatest { it?.session ?: flowOf(null) }.stateIn(appScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val queuedFlashMs: StateFlow<Long> =
        controller.flatMapLatest { it?.queuedFlashMs ?: flowOf(SettingsStore.DEFAULT_QUEUED_FLASH_MS) }
            .stateIn(appScope, SharingStarted.Eagerly, SettingsStore.DEFAULT_QUEUED_FLASH_MS)

    /** Pinned downloads (ADR-0007) by track id. A track that is absent is not downloaded. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pinStates: StateFlow<Map<String, PinState>> =
        session.flatMapLatest { it?.downloads?.pinStates ?: flowOf(emptyMap()) }
            .stateIn(appScope, SharingStarted.Eagerly, emptyMap())

    /** What every album row, artist row and playlist row reads its download state from. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val groupPins: StateFlow<GroupPins> =
        session.flatMapLatest { it?.downloads?.groupPins ?: flowOf(GroupPins()) }
            .stateIn(appScope, SharingStarted.Eagerly, GroupPins())

    /** Every pinned track by title, with no network. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pinnedTracks: StateFlow<List<Track>> =
        session.flatMapLatest { it?.trackCache?.pinnedTracks ?: flowOf(emptyList()) }
            .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    /** The downloaded playlists (ADR-0008), by name, with no network. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val downloadedPlaylists: StateFlow<List<Playlist>> =
        session.flatMapLatest { it?.downloads?.downloadedPlaylists ?: flowOf(emptyList()) }
            .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    // Downloads run in the app scope, so they outlive the screen that asked for them. A failed
    // download leaves the track not downloaded, which is what its row then shows.
    /** [from] is the playlist on whose screen the track's row was swiped, or null anywhere else. */
    fun pin(track: Track, from: Playlist? = null) { session.value?.downloads?.pin(track, from) }

    fun pinAlbum(album: Album) { session.value?.downloads?.pinAlbum(album) }

    fun pinArtist(artist: Artist) { session.value?.downloads?.pinArtist(artist) }

    fun pinPlaylist(playlist: Playlist) { session.value?.downloads?.pinPlaylist(playlist) }

    fun unpinPlaylist(playlistId: String) {
        val downloads = session.value?.downloads ?: return
        appScope.launch { downloads.unpinPlaylist(playlistId) }
    }

    fun unpinAlbums(albums: List<Album>) {
        val downloads = session.value?.downloads ?: return
        appScope.launch { downloads.unpinAlbums(albums) }
    }

    fun unpin(trackId: String) {
        val downloads = session.value?.downloads ?: return
        appScope.launch { downloads.unpin(trackId) }
    }

    fun start(context: SealedLightContext, audio: LightAudio) {
        if (controller.value != null) return
        val started = SessionController(
            scope = appScope,
            http = HttpClient(OkHttp),
            db = context.buildDatabase(CacheDatabase::class.java, "trackcache.db") {
                addMigrations(CacheDatabase.MIGRATION_1_2, CacheDatabase.MIGRATION_2_3, CacheDatabase.MIGRATION_3_4, CacheDatabase.MIGRATION_4_5, CacheDatabase.MIGRATION_5_6)
            },
            metadataDb = context.buildDatabase(MetadataDatabase::class.java, "metadata.db"),
            cacheDir = File(context.filesDir, "trackcache"),
            artDir = File(context.filesDir, "coverart"),
            settings = DataStoreSettings(context.dataStore),
            audio = audio,
        )
        controller.value = started
        appScope.launch { started.restore() }
    }

    /**
     * The current session, for screens that are only reachable AFTER configuration (everything
     * Home links to besides Settings — Home itself gates on [session] being non-null).
     */
    fun requireSession(): Session =
        checkNotNull(controller.value?.session?.value) { "No session: this screen must only be reachable from a configured Home" }
}
