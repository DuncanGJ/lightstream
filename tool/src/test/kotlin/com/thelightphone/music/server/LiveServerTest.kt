package com.thelightphone.music.server

import com.thelightphone.music.art.CoverServer
import com.thelightphone.music.cache.TrackServer
import com.thelightphone.music.jellyfin.JellyfinClient
import com.thelightphone.music.library.LibraryServer
import com.thelightphone.music.subsonic.SubsonicClient
import com.thelightphone.music.subsonic.SubsonicCredentials
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The same walk through a library against real servers, one per kind. Each test is skipped unless
 * its server is named in the environment, so CI never runs them:
 *
 *     LS_LIVE_SUBSONIC="http://127.0.0.1:4747|user|password"
 *     LS_LIVE_JELLYFIN="http://127.0.0.1:8096|user|password"
 *     ./gradlew :tool:testDebugUnitTest --tests '*LiveServerTest*'
 *
 * LS_LIVE_SUBSONIC may hold several servers separated by spaces (Navidrome, Gonic, ...).
 */
class LiveServerTest {
    private val http = HttpClient(OkHttp)

    @Test
    fun `a Subsonic server serves the whole walk`() {
        targets("LS_LIVE_SUBSONIC").forEach { (url, user, pass) ->
            val client = SubsonicClient(SubsonicCredentials(url, user, pass), http)
            walk(url, SubsonicAsServer(client))
        }
    }

    @Test
    fun `a Jellyfin server serves the whole walk`() {
        targets("LS_LIVE_JELLYFIN").forEach { (url, user, pass) ->
            val (trackId, bytes) = walk(url, JellyfinClient(url, user, pass, http))
            val smaller = runBlocking { JellyfinClient(url, user, pass, http) { 64 }.trackBytes(trackId) }
            assertTrue(smaller.size < bytes / 2, "$url: 64 kbps after 256 kbps is ${smaller.size} bytes, was $bytes")
        }
    }

    private fun targets(variable: String): List<List<String>> =
        System.getenv(variable).orEmpty().split(' ').filter { it.isNotBlank() }.map { it.split('|') }

    /** Returns the id of the track it fetched and the size of its audio. */
    private fun walk(name: String, server: MusicServer): Pair<String, Int> = runBlocking {
        assertNull(server.pingError(), "$name: sign-in")

        assertTrue(server.getArtists().isNotEmpty(), "$name: artists")
        val albums = server.getAlbums(size = 5, offset = 0)
        assertEquals(5, albums.size, "$name: a page of albums")
        assertTrue(server.getAlbums(size = 5, offset = 5).none { it in albums }, "$name: the second page differs")

        val album = albums.first { it.songCount > 0 }
        val tracks = server.getAlbumTracks(album.id)
        assertTrue(tracks.isNotEmpty(), "$name: tracks of ${album.name}")
        val track = tracks.first()
        assertNotNull(track.durationSec, "$name: duration of ${track.title}")
        album.artistId?.let { id ->
            assertTrue(server.getArtistAlbums(id).any { it.id == album.id }, "$name: the artist's albums hold ${album.name}")
        }

        assertEquals(5, server.getSongs(offset = 0, count = 5).size, "$name: a page of songs")
        assertTrue(server.search(track.title).tracks.isNotEmpty(), "$name: search for ${track.title}")
        server.getPlaylists().firstOrNull { it.songCount > 0 }?.let {
            assertTrue(server.getPlaylistTracks(it.id).isNotEmpty(), "$name: tracks of playlist ${it.name}")
        }

        track.coverArt?.let { cover ->
            val bytes = assertNotNull(server.coverBytes(cover, 240), "$name: cover")
            assertTrue(bytes.size > 500, "$name: cover is a picture")
        }
        val audio = server.trackBytes(track.id)
        assertTrue(audio.size > 20_000, "$name: audio of ${track.title} is ${audio.size} bytes")
        assertTrue(audio.looksLikeMp3(), "$name: audio is MP3")
        println("$name ok: ${album.name} / ${track.title}, ${audio.size} bytes, cover=${track.coverArt != null}")
        track.id to audio.size
    }

    /** An ID3 tag or an MPEG frame sync at the start. */
    private fun ByteArray.looksLikeMp3(): Boolean =
        (this[0] == 'I'.code.toByte() && this[1] == 'D'.code.toByte() && this[2] == '3'.code.toByte()) ||
            (this[0] == 0xFF.toByte() && (this[1].toInt() and 0xE0) == 0xE0)

    // Until SubsonicClient implements MusicServer itself.
    private class SubsonicAsServer(private val client: SubsonicClient) :
        MusicServer, LibraryServer by client, TrackServer by client, CoverServer by client {
        override suspend fun pingError() = client.pingError()
        override suspend fun resolveStreamUrl(trackId: String) = client.streamUrl(trackId)
    }
}
