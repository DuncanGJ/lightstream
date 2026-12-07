package com.thelightphone.music.library

import com.thelightphone.music.cache.MetadataCacheEntity
import com.thelightphone.music.cache.MetadataDao
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.SearchResults
import com.thelightphone.music.model.Track
import com.thelightphone.music.queue.PagedSource
import com.thelightphone.music.queue.ShuffledSource
import com.thelightphone.music.queue.Source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.random.Random

/** What the [LibraryRepository] asks of the music server: a `MusicServer` in production (ADR-0006). */
interface LibraryServer {
    suspend fun getArtists(): List<Artist>
    suspend fun getAlbums(size: Int, offset: Int): List<Album>
    suspend fun getArtistAlbums(artistId: String): List<Album>
    suspend fun getAlbumTracks(albumId: String): List<Track>
    suspend fun getPlaylists(): List<Playlist>
    suspend fun getPlaylistTracks(playlistId: String): List<Track>
    suspend fun search(query: String): SearchResults
    suspend fun getSongs(offset: Int, count: Int): List<Track>

    /**
     * True only when the server answers that its library holds the song [trackId]. It is false
     * or it throws when the server says it has no such song, and it throws when the server
     * cannot be asked.
     */
    suspend fun hasSong(trackId: String): Boolean
}

/**
 * The one seam for library data — every screen reads the library through here, never through
 * [LibraryServer] directly, so "is this cached / does it work offline?" is answered in one place:
 *
 * - The browse flows ([artists], [albums], …) are stale-while-revalidate: they emit the last
 *   persisted copy immediately (if any), then fetch fresh, persist, and emit again — unless
 *   nothing changed. Offline, the cached copy is all you get and nothing fails. See CONTEXT.md
 *   ("Metadata cache").
 * - [artistAlbumsNow] and [songsPage] are network-first with cache fallback — for decisions and
 *   pages that shouldn't act on stale data but must still work offline.
 * - [search] is live and deliberately uncached: results are query-shaped and change with the
 *   library. Offline it returns null and the UI says so.
 */
class LibraryRepository(
    private val subsonic: LibraryServer,
    private val dao: MetadataDao,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val albumPageSize: Int = ALBUM_PAGE_SIZE,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun artists(): Flow<List<Artist>> =
        cached("artists", ListSerializer(Artist.serializer())) { subsonic.getArtists() }

    /** Every album, fetched page-by-page until a short page — big libraries aren't truncated. */
    fun albums(): Flow<List<Album>> =
        cached("albums", ListSerializer(Album.serializer())) {
            val all = mutableListOf<Album>()
            while (true) {
                val page = subsonic.getAlbums(size = albumPageSize, offset = all.size)
                all += page
                if (page.size < albumPageSize) break
            }
            all
        }

    fun artistAlbums(artistId: String): Flow<List<Album>> =
        cached("artist-albums/$artistId", ListSerializer(Album.serializer())) {
            subsonic.getArtistAlbums(artistId)
        }

    /**
     * The freshest available album list for an artist: network first (persisting to the Metadata
     * cache, so it feeds [artistAlbums] too), cache fallback offline, null if neither. For
     * decisions that must not act on a stale cache — e.g. Browse's single-album skip, where a
     * stale "one album" would hide an artist's new second album.
     */
    suspend fun artistAlbumsNow(artistId: String): List<Album>? =
        freshest("artist-albums/$artistId", ListSerializer(Album.serializer())) {
            subsonic.getArtistAlbums(artistId)
        }

    fun albumTracks(albumId: String): Flow<List<Track>> =
        cached("album-tracks/$albumId", ListSerializer(Track.serializer())) {
            subsonic.getAlbumTracks(albumId)
        }

    /** The freshest available track list of an album, as [artistAlbumsNow] is for an artist. */
    suspend fun albumTracksNow(albumId: String): List<Track>? =
        freshest("album-tracks/$albumId", ListSerializer(Track.serializer())) {
            subsonic.getAlbumTracks(albumId)
        }

    /**
     * [onAnswer] is given each list the server sends, changed or not, before it is emitted. It is
     * never given a cached copy, and it is not called when the server fails.
     */
    fun playlists(onAnswer: suspend (List<Playlist>) -> Unit = {}): Flow<List<Playlist>> =
        cached("playlists", ListSerializer(Playlist.serializer()), onAnswer) { subsonic.getPlaylists() }

    /** [onAnswer] is as in [playlists]. */
    fun playlistTracks(playlistId: String, onAnswer: suspend (List<Track>) -> Unit = {}): Flow<List<Track>> =
        cached("playlist-tracks/$playlistId", ListSerializer(Track.serializer()), onAnswer) {
            subsonic.getPlaylistTracks(playlistId)
        }

    /**
     * The freshest available track list of a playlist, as [artistAlbumsNow] is for an artist.
     * [onAnswer] is as in [playlists].
     */
    suspend fun playlistTracksNow(playlistId: String, onAnswer: suspend (List<Track>) -> Unit = {}): List<Track>? =
        freshest("playlist-tracks/$playlistId", ListSerializer(Track.serializer()), onAnswer) {
            subsonic.getPlaylistTracks(playlistId)
        }

    /**
     * The song count that the server's list of playlists gives [playlistId] now. Null when the
     * server fails or lists no such playlist. It is never read from the Metadata cache.
     */
    suspend fun playlistSongCountNow(playlistId: String): Int? = withContext(io) {
        runCatching { subsonic.getPlaylists() }.getOrNull()?.firstOrNull { it.id == playlistId }?.songCount
    }

    /** True only when the server answers now that it has the song. False when it cannot be asked. */
    suspend fun serverHasSong(trackId: String): Boolean =
        withContext(io) { runCatching { subsonic.hasSong(trackId) }.getOrDefault(false) }

    /** Live search3 — the escape hatch alongside Browse. Uncached by policy; null offline. */
    suspend fun search(query: String): SearchResults? =
        withContext(io) { runCatching { subsonic.search(query) }.getOrNull() }

    /**
     * One page of the whole song library, network-first with cache fallback: pages you have
     * scrolled remain browsable offline. Null = unavailable right now (offline and never seen).
     */
    suspend fun songsPage(offset: Int, count: Int): List<Track>? =
        freshest("songs/$offset/$count", ListSerializer(Track.serializer())) {
            subsonic.getSongs(offset, count)
        }

    /** The whole library A→Z as a lazily-paged Source — the backing for the Songs page AND its queue. */
    fun songs(): Source =
        PagedSource("Songs", pageSize = SONGS_PAGE_SIZE) { offset, count -> songsPage(offset, count) }

    /**
     * Shuffle Songs: the whole library in a random order that [seed] fixes. Whole pages are drawn
     * at random, [SHUFFLE_SPREAD] at a time, so starting does not wait for a page per track.
     */
    fun shuffledSongs(seed: Long = Random.nextLong()): Source =
        ShuffledSource(songs(), seed, chunkSize = SONGS_PAGE_SIZE, spread = SHUFFLE_SPREAD)

    private fun <T> cached(
        key: String,
        serializer: KSerializer<T>,
        onAnswer: suspend (T) -> Unit = {},
        fetch: suspend () -> T,
    ): Flow<T> =
        flow {
            val cachedJson = dao.get(key)?.json
            if (cachedJson != null) {
                runCatching { json.decodeFromString(serializer, cachedJson) }
                    .getOrNull()
                    ?.let { emit(it) }
            }
            val fresh = runCatching { fetch() }.getOrNull() ?: return@flow
            onAnswer(fresh)
            val freshJson = json.encodeToString(serializer, fresh)
            if (freshJson == cachedJson) return@flow // unchanged: don't churn the UI
            dao.upsert(MetadataCacheEntity(key, freshJson, now()))
            emit(fresh)
        }.flowOn(io)

    /** Network-first: persist and return fresh, else fall back to the cache, else null. */
    private suspend fun <T> freshest(
        key: String,
        serializer: KSerializer<T>,
        onAnswer: suspend (T) -> Unit = {},
        fetch: suspend () -> T,
    ): T? =
        withContext(io) {
            val fresh = runCatching { fetch() }.getOrNull()
            if (fresh != null) {
                onAnswer(fresh)
                dao.upsert(MetadataCacheEntity(key, json.encodeToString(serializer, fresh), now()))
                fresh
            } else {
                dao.get(key)?.json?.let { c -> runCatching { json.decodeFromString(serializer, c) }.getOrNull() }
            }
        }

    private companion object {
        const val ALBUM_PAGE_SIZE = 500
        const val SONGS_PAGE_SIZE = 100

        /** Pages mixed into one run of Shuffle Songs: more spreads a run wider and starts slower. */
        const val SHUFFLE_SPREAD = 4
    }
}
