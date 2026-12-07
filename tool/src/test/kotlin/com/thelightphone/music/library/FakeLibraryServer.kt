package com.thelightphone.music.library

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.SearchResults
import com.thelightphone.music.model.Track
import java.io.IOException

/**
 * A server holding a library. [offline] makes every call fail the way a dead network does.
 * [lostSongs] are the ids of songs that it lists in no library any more.
 */
class FakeLibraryServer(
    var offline: Boolean = false,
    private val artists: List<Artist> = emptyList(),
    private val artistAlbums: List<Album> = emptyList(),
    private val albums: List<Album> = emptyList(),
    private val searchResults: SearchResults = SearchResults(emptyList(), emptyList(), emptyList()),
    private val songs: List<Track> = emptyList(),
    private val albumTracks: Map<String, List<Track>> = emptyMap(),
    var playlistTracks: Map<String, List<Track>> = emptyMap(),
    var playlists: List<Playlist> = emptyList(),
    var lostSongs: Set<String> = emptySet(),
) : LibraryServer {
    val songsAsked = mutableListOf<String>()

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
    override suspend fun getPlaylists() = answer(playlists)
    override suspend fun getPlaylistTracks(playlistId: String) = answer(playlistTracks[playlistId].orEmpty())
    override suspend fun search(query: String) = answer(searchResults)
    override suspend fun getSongs(offset: Int, count: Int) = answer(songs.drop(offset).take(count))
    override suspend fun hasSong(trackId: String): Boolean {
        songsAsked += trackId
        return answer(trackId !in lostSongs)
    }
}
