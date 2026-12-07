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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 *
 * A record follows the playlist on the server. [playlists] and [playlistTracks] are the Library's
 * lists, and each answer the server gives through them, or to a download from the playlist,
 * updates the records. A cached copy and a failed request change nothing.
 *
 * [server] names the server the Library reads. Each record keeps the name of the server it was
 * last read from, and only an answer of that server changes it. Playlist ids of two servers may
 * be equal, so a change of server deletes nothing. A record that names no server takes the
 * first song list it is given, and that server's name with it.
 */
class Downloads(
    private val cache: TrackCache,
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
    private val playlists: DownloadedPlaylistDao,
    private val server: String,
) {
    private class Record(val playlist: Playlist, val tracks: List<Track>, val whole: Boolean, val server: String) {
        fun onPhone(pinned: Set<String>): List<Track> = tracks.filter { it.id in pinned }

        /** False when the record was last read from a server other than [server]. */
        fun follows(server: String): Boolean = this.server.isEmpty() || this.server == server
    }

    private val oneAtATime = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val trackList = ListSerializer(Track.serializer())

    /** The requests that are queued or running. */
    private val waiting = MutableStateFlow(emptySet<PinTarget>())

    private val records: Flow<List<Record>> = playlists.all().map { rows ->
        rows.map { row ->
            val tracks = runCatching { json.decodeFromString(trackList, row.tracks) }.getOrDefault(emptyList())
            Record(Playlist(row.playlistId, row.name, tracks.size), tracks, row.whole, row.server)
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

    /** The Library's playlists. The downloaded playlists follow each answer from the server. */
    fun playlists(): Flow<List<Playlist>> = library.playlists(::followPlaylists)

    /** The Library's song list of a playlist. A downloaded playlist follows each answer from the server. */
    fun playlistTracks(playlistId: String): Flow<List<Track>> =
        library.playlistTracks(playlistId) { followTracks(playlistId, it) }

    /**
     * Asks the server for the playlists and for the song list of each playlist downloaded from
     * it, so the downloaded playlists follow the server without the person opening them. It
     * makes one request, and one more per such playlist. A request that fails changes nothing.
     */
    suspend fun refresh() {
        playlists().collect()
        records.first().filter { it.follows(server) }.forEach { playlistTracks(it.playlist.id).collect() }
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
        if (from == null) pinEach(listOf(track)) else pinFrom(from, whole = false) { listOf(track) }
    }

    fun pinAlbum(album: Album) = request(PinTarget.OfAlbum(album.id)) { pinAlbumTracks(album.id) }

    fun pinArtist(artist: Artist) = request(PinTarget.OfArtist(artist.id)) {
        library.artistAlbumsNow(artist.id).orEmpty().forEach { pinAlbumTracks(it.id) }
    }

    /**
     * Records [playlist] as downloaded as a whole and downloads every recorded song that is
     * missing, as a playlist download.
     */
    fun pinPlaylist(playlist: Playlist) =
        request(PinTarget.OfPlaylist(playlist.id)) { pinFrom(playlist, whole = true) { it } }

    /**
     * Deletes the record of [playlistId] and each of its playlist downloads that no other record
     * lists. Own downloads stay on the phone (ADR-0008).
     */
    suspend fun unpinPlaylist(playlistId: String) {
        val removed = record(playlistId) ?: return
        playlists.delete(playlistId)
        deletePlaylistDownloads(removed.tracks)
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
     * recorded songs. The song list is asked of the server first, so a playlist already on
     * record is brought up to date, and keeps its record when the server does not answer. A
     * playlist that was once downloaded as a [whole] stays so. It does nothing when no song list
     * can be read. A record of another server with the same id is replaced, and its copies stay
     * on the phone.
     *
     * The record is written again at the end when it is gone, because a removal made during the
     * download deletes a record that has no song on the phone yet.
     */
    private suspend fun pinFrom(playlist: Playlist, whole: Boolean, wanted: (List<Track>) -> List<Track>) {
        val fetched = library.playlistTracksNow(playlist.id) { followTracks(playlist.id, it) }
        val old = record(playlist.id)?.takeIf { it.follows(server) }
        val tracks = old?.tracks ?: fetched ?: return
        val nowWhole = whole || old?.whole == true
        save(playlist.id, playlist.name, tracks, nowWhole)
        pinEach(wanted(tracks), PinReason.Playlist)
        if (record(playlist.id) == null) save(playlist.id, playlist.name, tracks, nowWhole)
        forgetEmptyPlaylists()
    }

    /**
     * Brings the record of [playlistId] up to date with [onServer], the song list the server
     * just sent. A song that left the playlist leaves the record, and its copy is deleted when
     * [deletePlaylistDownloads] allows it and the server still has the song. A playlist
     * downloaded as a whole downloads the songs that are new to the record. A song the person
     * removed from the phone is not new, so it does not come back.
     *
     * A server that lost a part of its library also answers with a shorter list, and it may
     * still answer for each lost song. So a list that lacks a recorded song is followed only
     * when the server's list of playlists gives the playlist as many songs as [onServer] holds.
     * With another count, or none, it does nothing. The server is asked for the count and for a
     * song only then, so an answer that removes nothing costs no request.
     *
     * It does nothing for a playlist with no record, and nothing for a record of another server,
     * whose playlist only shares the id. It also does nothing when [onServer] is
     * empty: an empty answer is more often a fault than a playlist that lost every song, and
     * following it would delete the whole download.
     *
     * It is not cancellable, so leaving the screen that asked cannot stop it between the record
     * and the copies.
     */
    private suspend fun followTracks(playlistId: String, onServer: List<Track>) = withContext(NonCancellable) {
        val old = record(playlistId)
        if (old == null || !old.follows(server) || onServer.isEmpty()) return@withContext
        val kept = onServer.map { it.id }.toSet()
        val left = old.tracks.filter { it.id !in kept }
        if (left.isNotEmpty() && library.playlistSongCountNow(playlistId) != onServer.size) return@withContext
        save(playlistId, old.playlist.name, onServer, old.whole)
        deletePlaylistDownloads(left) { library.serverHasSong(it.id) }
        val known = old.tracks.map { it.id }.toSet()
        val added = if (old.whole) onServer.filter { it.id !in known } else emptyList()
        if (added.isEmpty()) forgetEmptyPlaylists() else request(PinTarget.OfPlaylist(playlistId)) {
            val listed = record(playlistId)?.tracks.orEmpty().map { it.id }.toSet()
            pinEach(added.filter { it.id in listed }, PinReason.Playlist)
            forgetEmptyPlaylists()
        }
    }

    /**
     * Brings the records up to date with [onServer], the playlists the server just sent. A
     * recorded playlist takes its new name, and one of this [server] that the server no longer
     * has is removed as [unpinPlaylist] removes it. A record of another server is left as it is,
     * and a record of none is only renamed: it still names no server.
     *
     * It does nothing when [onServer] is empty: a server that lists no playlist at all is more
     * often a fault than a person who deleted every playlist.
     */
    private suspend fun followPlaylists(onServer: List<Playlist>) = withContext(NonCancellable) {
        if (onServer.isEmpty()) return@withContext
        val names = onServer.associate { it.id to it.name }
        records.first().forEach { record ->
            val name = names[record.playlist.id]
            when {
                name == null -> if (record.server == server) unpinPlaylist(record.playlist.id)
                name != record.playlist.name ->
                    if (record.follows(server)) save(record.playlist.id, name, record.tracks, record.whole, record.server)
            }
        }
    }

    /**
     * Deletes each of [tracks] that is a playlist download and that no record lists (ADR-0008).
     * Call it after the record that listed them is changed or deleted. [confirmed] is asked last,
     * only for a copy that is about to be deleted, and the copy stays when it answers false.
     */
    private suspend fun deletePlaylistDownloads(tracks: List<Track>, confirmed: suspend (Track) -> Boolean = { true }) {
        val listed = records.first().flatMap { it.tracks }.map { it.id }.toSet()
        tracks.filter { it.id !in listed && cache.pinReason(it.id) == PinReason.Playlist && confirmed(it) }
            .forEach { cache.unpin(it.id) }
    }

    private suspend fun record(playlistId: String): Record? =
        records.first().firstOrNull { it.playlist.id == playlistId }

    private suspend fun save(
        playlistId: String,
        name: String,
        tracks: List<Track>,
        whole: Boolean,
        server: String = this.server,
    ) = playlists.upsert(DownloadedPlaylistEntity(playlistId, name, json.encodeToString(trackList, tracks), whole, server))

    /** A track that fails does not stop the ones after it. */
    private suspend fun pinEach(tracks: List<Track>, reason: PinReason = PinReason.Own) =
        tracks.forEach { runCatching { cache.pin(it, reason) } }

    private suspend fun forgetEmptyPlaylists() {
        val pinned = pinnedIds.first()
        records.first().filter { it.onPhone(pinned).isEmpty() }.forEach { playlists.delete(it.playlist.id) }
    }
}
