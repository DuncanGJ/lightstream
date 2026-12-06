package com.thelightphone.music.downloads

import com.thelightphone.music.cache.DownloadedPlaylistDao
import com.thelightphone.music.cache.DownloadedPlaylistEntity
import com.thelightphone.music.cache.PinReason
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

/** Where an album, an artist or a playlist stands as pinned downloads (ADR-0007, ADR-0008). */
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
    private val playlistsAtRest: Map<String, GroupPinState> = emptyMap(),
) {
    /**
     * A playlist with no record on the phone is None, whatever songs of it are downloaded. One
     * with a record is All, Some or None by how many of the recorded songs are on the phone.
     */
    fun playlist(playlist: Playlist): GroupPinState =
        if (PinTarget.OfPlaylist(playlist.id) in waiting) GroupPinState.Downloading
        else playlistsAtRest[playlist.id] ?: GroupPinState.None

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
 *
 * It also keeps the record of each downloaded playlist (ADR-0008): the name and the full song
 * list of a playlist the person downloaded something from. A record is deleted when no song of
 * it is on the phone.
 */
class Downloads(
    private val cache: TrackCache,
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
    private val playlists: DownloadedPlaylistDao,
) {
    private class Record(val playlist: Playlist, val tracks: List<Track>) {
        fun onPhone(pinned: Set<String>): List<Track> = tracks.filter { it.id in pinned }
    }

    private val oneAtATime = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val trackList = ListSerializer(Track.serializer())

    /** The requests that are queued or running. */
    private val waiting = MutableStateFlow(emptySet<PinTarget>())

    private val records: Flow<List<Record>> = playlists.all().map { rows ->
        rows.map { row ->
            val tracks = runCatching { json.decodeFromString(trackList, row.tracks) }.getOrDefault(emptyList())
            Record(Playlist(row.playlistId, row.name, tracks.size), tracks)
        }
    }

    private val pinnedIds: Flow<Set<String>> = cache.pinnedTracks.map { tracks -> tracks.map { it.id }.toSet() }

    /** The state of every track that is not [PinState.NotDownloaded]. A queued track is downloading. */
    val pinStates: Flow<Map<String, PinState>> = combine(cache.pinStates, waiting) { states, waiting ->
        waiting.filterIsInstance<PinTarget.OfTrack>().associate { it.id to PinState.Downloading } + states
    }

    val groupPins: Flow<GroupPins> = combine(cache.pinnedTracks, waiting, records) { tracks, waiting, records ->
        val pinned = tracks.map { it.id }.toSet()
        GroupPins(
            tracks.mapNotNull { it.albumId }.groupingBy { it }.eachCount(),
            waiting,
            records.associate { record ->
                val recorded = record.tracks.map { it.id }.toSet()
                record.playlist.id to when (recorded.count { it in pinned }) {
                    0 -> GroupPinState.None
                    recorded.size -> GroupPinState.All
                    else -> GroupPinState.Some
                }
            },
        )
    }

    /** The recorded playlists that have a song on the phone, by name, read from the phone only. */
    val downloadedPlaylists: Flow<List<Playlist>> = combine(records, pinnedIds) { records, pinned ->
        records.filter { it.onPhone(pinned).isNotEmpty() }.map { it.playlist }.sortedBy { it.name.lowercase() }
    }

    /** The recorded songs of a playlist that are on the phone, whatever put them there, in playlist order. */
    fun downloadedPlaylistTracks(playlistId: String): Flow<List<Track>> = combine(records, pinnedIds) { records, pinned ->
        records.firstOrNull { it.playlist.id == playlistId }?.onPhone(pinned).orEmpty()
    }

    /** The downloaded tracks of an album in album order, read from the phone only. */
    fun downloadedAlbumTracks(albumId: String): Flow<List<Track>> = cache.pinnedTracks.map { pinned ->
        pinned.filter { it.albumId == albumId }.sortedBy { it.trackNumber ?: Int.MAX_VALUE }
    }

    /**
     * Downloads [track]. [from] is the playlist on whose screen the person asked: the playlist is
     * then recorded and the track is a playlist download. With no playlist it is an own download.
     */
    fun pin(track: Track, from: Playlist? = null) = request(PinTarget.OfTrack(track.id)) {
        if (from == null) pinEach(listOf(track)) else pinFrom(from) { listOf(track) }
    }

    fun pinAlbum(album: Album) = request(PinTarget.OfAlbum(album.id)) { pinAlbumTracks(album.id) }

    fun pinArtist(artist: Artist) = request(PinTarget.OfArtist(artist.id)) {
        library.artistAlbumsNow(artist.id).orEmpty().forEach { pinAlbumTracks(it.id) }
    }

    /** Records [playlist] and downloads every recorded song that is missing, as a playlist download. */
    fun pinPlaylist(playlist: Playlist) = request(PinTarget.OfPlaylist(playlist.id)) { pinFrom(playlist) { it } }

    /**
     * Deletes the record of [playlistId] and each of its playlist downloads that no other record
     * lists. Own downloads stay on the phone (ADR-0008).
     */
    suspend fun unpinPlaylist(playlistId: String) {
        val (removed, others) = records.first().partition { it.playlist.id == playlistId }
        val listedElsewhere = others.flatMap { it.tracks }.map { it.id }.toSet()
        playlists.delete(playlistId)
        removed.flatMap { it.tracks }
            .filter { it.id !in listedElsewhere && cache.pinReason(it.id) == PinReason.Playlist }
            .forEach { cache.unpin(it.id) }
    }

    /** Delete every pinned copy under [albums]. It reads the index only, so it works offline. */
    suspend fun unpinAlbums(albums: List<Album>) {
        val ids = albums.map { it.id }.toSet()
        cache.pinnedTracks.first().filter { it.albumId in ids }.forEach { cache.unpin(it.id) }
        forgetEmptyPlaylists()
    }

    /** Deletes the pinned copy of [trackId]. */
    suspend fun unpin(trackId: String) {
        cache.unpin(trackId)
        forgetEmptyPlaylists()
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

    /**
     * Records [playlist] before the first download, then downloads what [wanted] picks from the
     * recorded songs. A playlist already on record keeps its song list: the record is a copy
     * from the day of the first download. It does nothing when no song list can be read.
     *
     * The record is written again at the end because a removal made during the download deletes
     * a record that has no song on the phone yet.
     */
    private suspend fun pinFrom(playlist: Playlist, wanted: (List<Track>) -> List<Track>) {
        val recorded = records.first().firstOrNull { it.playlist.id == playlist.id }?.tracks
            ?: library.playlistTracksNow(playlist.id)
            ?: return
        val row = DownloadedPlaylistEntity(playlist.id, playlist.name, json.encodeToString(trackList, recorded))
        playlists.upsert(row)
        pinEach(wanted(recorded), PinReason.Playlist)
        playlists.upsert(row)
        forgetEmptyPlaylists()
    }

    /** A track that fails does not stop the ones after it. */
    private suspend fun pinEach(tracks: List<Track>, reason: PinReason = PinReason.Own) =
        tracks.forEach { runCatching { cache.pin(it, reason) } }

    private suspend fun forgetEmptyPlaylists() {
        val pinned = pinnedIds.first()
        records.first().filter { it.onPhone(pinned).isEmpty() }.forEach { playlists.delete(it.playlist.id) }
    }
}
