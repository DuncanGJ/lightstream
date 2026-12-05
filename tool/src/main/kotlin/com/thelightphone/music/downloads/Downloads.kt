package com.thelightphone.music.downloads

import com.thelightphone.music.cache.PinState
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where an album or an artist stands as pinned downloads (ADR-0007). */
enum class GroupPinState { None, Some, All, Downloading }

/** What the person asked to download. Ids of different kinds may be equal, so the kind is kept. */
sealed interface PinTarget {
    data class OfTrack(val id: String) : PinTarget
    data class OfAlbum(val id: String) : PinTarget
    data class OfArtist(val id: String) : PinTarget
}

/** What the state of every album row and artist row is read from, with no network. */
data class GroupPins(
    private val pinnedPerAlbum: Map<String, Int> = emptyMap(),
    private val waiting: Set<PinTarget> = emptySet(),
) {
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
 * Every request for a pinned download (ADR-0007): a track, an album or an artist. Requests run
 * one track at a time in the order they were made, and a track that fails does not stop the ones
 * after it. A request lives in memory only: it is lost when the process ends.
 */
class Downloads(
    private val cache: TrackCache,
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
) {
    private val oneAtATime = Mutex()

    /** The requests that are queued or running. */
    private val waiting = MutableStateFlow(emptySet<PinTarget>())

    /** The state of every track that is not [PinState.NotDownloaded]. A queued track is downloading. */
    val pinStates: Flow<Map<String, PinState>> = combine(cache.pinStates, waiting) { states, waiting ->
        waiting.filterIsInstance<PinTarget.OfTrack>().associate { it.id to PinState.Downloading } + states
    }

    val groupPins: Flow<GroupPins> = combine(cache.pinnedTracks, waiting) { tracks, waiting ->
        GroupPins(tracks.mapNotNull { it.albumId }.groupingBy { it }.eachCount(), waiting)
    }

    fun pin(track: Track) = request(PinTarget.OfTrack(track.id)) { pinEach(listOf(track)) }

    fun pinAlbum(album: Album) = request(PinTarget.OfAlbum(album.id)) { pinAlbumTracks(album.id) }

    fun pinArtist(artist: Artist) = request(PinTarget.OfArtist(artist.id)) {
        library.artistAlbumsNow(artist.id).orEmpty().forEach { pinAlbumTracks(it.id) }
    }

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

    private suspend fun pinAlbumTracks(albumId: String) = pinEach(library.albumTracksNow(albumId).orEmpty())

    private suspend fun pinEach(tracks: List<Track>) = tracks.forEach { runCatching { cache.pin(it) } }
}
