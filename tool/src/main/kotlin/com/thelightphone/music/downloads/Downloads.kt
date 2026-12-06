package com.thelightphone.music.downloads

import com.thelightphone.music.cache.DownloadedPlaylistDao
import com.thelightphone.music.cache.DownloadedPlaylistEntity
import com.thelightphone.music.cache.PinState
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Where an album or an artist stands as pinned downloads (ADR-0007). */
enum class GroupPinState { None, Some, All, Downloading }

/** What the person asked to download. Ids of different kinds may be equal, so the kind is kept. */
sealed interface PinTarget {
    data class OfTrack(val id: String) : PinTarget
    data class OfAlbum(val id: String) : PinTarget
    data class OfArtist(val id: String) : PinTarget
    data class OfPlaylist(val id: String) : PinTarget
}

/** What the state of every album row, artist row and playlist row is read from, with no network. */
data class GroupPins(
    private val pinnedPerAlbum: Map<String, Int> = emptyMap(),
    private val waiting: Set<PinTarget> = emptySet(),
    private val downloadedPlaylists: Set<String> = emptySet(),
) {
    /** A playlist is never Some: it is downloaded only when the person downloaded all of it. */
    fun playlist(playlist: Playlist): GroupPinState = when {
        PinTarget.OfPlaylist(playlist.id) in waiting -> GroupPinState.Downloading
        playlist.id in downloadedPlaylists -> GroupPinState.All
        else -> GroupPinState.None
    }

    fun album(album: Album): GroupPinState = state(PinTarget.OfAlbum(album.id), listOf(album))

    /** [albums] are the albums the Library lists for the artist. With none, the state is None. */
    fun artist(artist: Artist, albums: List<Album>): GroupPinState = state(PinTarget.OfArtist(artist.id), albums)

    // shortcut: trusts each album's songCount, so a server that reports 0 shows the album as all
    // downloaded after one track. Count the Library's track list instead if a server does that.
    private fun state(target: PinTarget, albums: List<Album>): GroupPinState {
        val pinned = albums.map { pinnedPerAlbum[it.id] ?: 0 }
        return when {
            target in waiting -> GroupPinState.Downloading
            pinned.all { it == 0 } -> GroupPinState.None
            albums.indices.all { pinned[it] > 0 && pinned[it] >= albums[it].songCount } -> GroupPinState.All
            else -> GroupPinState.Some
        }
    }
}

/**
 * Every request for a pinned download (ADR-0007): a track, an album, an artist or a playlist.
 * Requests run one track at a time in the order they were made, and a track that fails does not stop the ones
 * after it. A request lives in memory only: it is lost when the process ends.
 */
class Downloads(
    private val cache: TrackCache,
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
    private val playlists: DownloadedPlaylistDao,
) {
    private val oneAtATime = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val trackList = ListSerializer(Track.serializer())

    /** The requests that are queued or running. */
    private val waiting = MutableStateFlow(emptySet<PinTarget>())

    /** The state of every track that is not [PinState.NotDownloaded]. A queued track is downloading. */
    val pinStates: Flow<Map<String, PinState>> = combine(cache.pinStates, waiting) { states, waiting ->
        waiting.filterIsInstance<PinTarget.OfTrack>().associate { it.id to PinState.Downloading } + states
    }

    val groupPins: Flow<GroupPins> = combine(cache.pinnedTracks, waiting, playlists.all()) { tracks, waiting, playlists ->
        GroupPins(
            tracks.mapNotNull { it.albumId }.groupingBy { it }.eachCount(),
            waiting,
            playlists.map { it.playlistId }.toSet(),
        )
    }

    /** The playlists the person downloaded as playlists, by name, read from the phone only. */
    val downloadedPlaylists: Flow<List<Playlist>> = playlists.all().map { rows ->
        rows.map { Playlist(it.playlistId, it.name, tracksOf(it).size) }.sortedBy { it.name.lowercase() }
    }

    /** The tracks of a downloaded playlist that are still on the phone, in playlist order. */
    fun downloadedPlaylistTracks(playlistId: String): Flow<List<Track>> =
        combine(playlists.all(), cache.pinnedTracks) { rows, pinned ->
            val onPhone = pinned.map { it.id }.toSet()
            rows.firstOrNull { it.playlistId == playlistId }?.let(::tracksOf).orEmpty().filter { it.id in onPhone }
        }

    /** The downloaded tracks of an album in album order, read from the phone only. */
    fun downloadedAlbumTracks(albumId: String): Flow<List<Track>> = cache.pinnedTracks.map { pinned ->
        pinned.filter { it.albumId == albumId }.sortedBy { it.trackNumber ?: Int.MAX_VALUE }
    }

    fun pin(track: Track) = request(PinTarget.OfTrack(track.id)) { pinEach(listOf(track)) }

    fun pinAlbum(album: Album) = request(PinTarget.OfAlbum(album.id)) { pinAlbumTracks(album.id) }

    fun pinArtist(artist: Artist) = request(PinTarget.OfArtist(artist.id)) {
        library.artistAlbumsNow(artist.id).orEmpty().forEach { pinAlbumTracks(it.id) }
    }

    /**
     * Downloads every track of [playlist], then records the playlist. A playlist with a track
     * that failed is not recorded: a second request downloads only what is missing.
     */
    fun pinPlaylist(playlist: Playlist) = request(PinTarget.OfPlaylist(playlist.id)) {
        val tracks = library.playlistTracksNow(playlist.id) ?: return@request
        if (pinEach(tracks)) {
            playlists.upsert(DownloadedPlaylistEntity(playlist.id, playlist.name, json.encodeToString(trackList, tracks)))
        }
    }

    /**
     * Forgets that [playlistId] was downloaded. Its tracks stay on the phone: nothing records
     * whether a track was also downloaded on its own or with its album (ADR-0007).
     */
    suspend fun unpinPlaylist(playlistId: String) = playlists.delete(playlistId)

    /** Delete every pinned copy under [albums]. It reads the index only, so it works offline. */
    suspend fun unpinAlbums(albums: List<Album>) {
        val ids = albums.map { it.id }.toSet()
        cache.pinnedTracks.first().filter { it.albumId in ids }.forEach { cache.unpin(it.id) }
    }

    /** Does nothing when [target] is already queued or running. */
    private fun request(target: PinTarget, work: suspend () -> Unit) {
        if (target in waiting.getAndUpdate { it + target }) return
        scope.launch {
            try {
                oneAtATime.withLock { work() }
            } finally {
                waiting.update { it - target }
            }
        }
    }

    private suspend fun pinAlbumTracks(albumId: String) {
        pinEach(library.albumTracksNow(albumId).orEmpty())
    }

    /** True when every track was pinned. A track that fails does not stop the ones after it. */
    private suspend fun pinEach(tracks: List<Track>): Boolean =
        tracks.map { runCatching { cache.pin(it) }.isSuccess }.all { it }

    private fun tracksOf(row: DownloadedPlaylistEntity): List<Track> =
        runCatching { json.decodeFromString(trackList, row.tracks) }.getOrDefault(emptyList())
}
