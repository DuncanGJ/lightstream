package com.thelightphone.music.library

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.SearchResults
import com.thelightphone.music.model.Track
import java.io.IOException

/** A server holding a fixed library. [offline] makes every call fail the way a dead network does. */
class FakeLibraryServer(
    private val offline: Boolean = false,
    private val artists: List<Artist> = emptyList(),
    private val artistAlbums: List<Album> = emptyList(),
    private val albums: List<Album> = emptyList(),
    private val searchResults: SearchResults = SearchResults(emptyList(), emptyList(), emptyList()),
    private val songs: List<Track> = emptyList(),
    private val albumTracks: Map<String, List<Track>> = emptyMap(),
    private val playlistTracks: Map<String, List<Track>> = emptyMap(),
) : LibraryServer {
    var albumPageRequests = 0
        private set
    var albumTrackRequests = 0
        private set

    private fun <T> answer(value: T): T = if (offline) throw IOException("offline") else value

    override suspend fun getArtists() = answer(artists)
    override suspend fun getAlbums(size: Int, offset: Int): List<Album> {
        albumPageRequests++
        return answer(albums.drop(offset).take(size))
    }
    override suspend fun getArtistAlbums(artistId: String) = answer(artistAlbums)
    override suspend fun getAlbumTracks(albumId: String): List<Track> {
        albumTrackRequests++
        return answer(albumTracks[albumId].orEmpty())
    }
    override suspend fun getPlaylists() = answer(emptyList<Playlist>())
    override suspend fun getPlaylistTracks(playlistId: String) = answer(playlistTracks[playlistId].orEmpty())
    override suspend fun search(query: String) = answer(searchResults)
    override suspend fun getSongs(offset: Int, count: Int) = answer(songs.drop(offset).take(count))
}
