package com.thelightphone.music.downloads

import com.thelightphone.music.cache.FakeCacheDao
import com.thelightphone.music.cache.FakeDownloadedPlaylistDao
import com.thelightphone.music.cache.PinState
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.cache.TrackServer
import com.thelightphone.music.library.FakeLibraryServer
import com.thelightphone.music.library.FakeMetadataDao
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun track(id: String, albumId: String) = Track(id, "Title $id", null, null, albumId, null, null)

private val ARTIST = Artist("ar1", "Artist", albumCount = 2)
private val FIRST = Album("al1", "First", null, ARTIST.id, null, songCount = 2)
private val SECOND = Album("al2", "Second", null, ARTIST.id, null, songCount = 1)
private val ALBUMS = listOf(FIRST, SECOND)
private val T1 = track("t1", FIRST.id)
private val T2 = track("t2", FIRST.id)
private val T3 = track("t3", SECOND.id)
private val T4 = track("t4", SECOND.id)
private val MIX = Playlist("pl1", "Mix", songCount = 2)
private val DRIVE = Playlist("pl2", "Drive", songCount = 1)

/** An artist with two albums and two playlists on a server where the tracks in [failing] cannot be downloaded. */
private class Fixture(
    scope: CoroutineScope,
    failing: Set<String> = emptySet(),
    gate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
) {
    val playlistDao = FakeDownloadedPlaylistDao()
    val requested = CopyOnWriteArrayList<String>()
    private val running = AtomicInteger()
    val mostAtOnce = AtomicInteger()
    val libraryServer = FakeLibraryServer(
        artistAlbums = ALBUMS,
        albumTracks = mapOf(FIRST.id to listOf(T1, T2), SECOND.id to listOf(T3)),
        playlistTracks = mapOf(MIX.id to listOf(T3, T1), DRIVE.id to listOf(T1)),
        playlists = listOf(MIX, DRIVE),
    )
    val cache = TrackCache(
        dao = FakeCacheDao(),
        server = TrackServer { id, into ->
            requested += id
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                gate.await()
                delay(5)
                if (id in failing) throw IOException("offline")
                into.writeText("12345678")
            } finally {
                running.decrementAndGet()
            }
        },
        dir = createTempDirectory("downloads-test").toFile(),
    )
    val downloads = Downloads(cache, LibraryRepository(libraryServer, FakeMetadataDao()), scope, playlistDao, server = "home")

    suspend fun awaitAlbum(album: Album, state: GroupPinState) = downloads.groupPins.first { it.album(album) == state }
    suspend fun awaitArtist(state: GroupPinState) = downloads.groupPins.first { it.artist(ARTIST, ALBUMS) == state }
    suspend fun awaitPlaylist(state: GroupPinState) = downloads.groupPins.first { it.playlist(MIX) == state }
    suspend fun awaitDownloaded(trackId: String) = downloads.pinStates.first { it[trackId] == PinState.Downloaded }
    suspend fun awaitSongs(playlist: Playlist, songs: List<Track>) =
        downloads.downloadedPlaylistTracks(playlist.id).first { it == songs }

    /** What the Playlists screen does when it opens: it asks the server for the playlists. */
    suspend fun openPlaylists() = downloads.playlists().collect()

    /** What a playlist's screen does when it opens: it asks the server for the song list. */
    suspend fun open(playlist: Playlist) = downloads.playlistTracks(playlist.id).collect()

    /** The playlist changes on a healthy server: its song list, and its count in the list of playlists. */
    fun serverLists(playlist: Playlist, vararg songs: Track) {
        libraryServer.playlistTracks += playlist.id to songs.toList()
        libraryServer.playlists = libraryServer.playlists.map { if (it.id == playlist.id) it.copy(songCount = songs.size) else it }
    }
}

class DownloadsTest {

    @Test
    fun `pinning an album downloads every track of it`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pinAlbum(FIRST)

        val pins = f.awaitAlbum(FIRST, GroupPinState.All)
        assertEquals(listOf("t1", "t2"), f.requested)
        assertNotNull(f.cache.localPath("t2"))
        assertEquals(GroupPinState.None, pins.album(SECOND))
        assertEquals(GroupPinState.Some, pins.artist(ARTIST, ALBUMS))
    }

    @Test
    fun `pinning an artist downloads every album of it`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pinArtist(ARTIST)

        f.awaitArtist(GroupPinState.All)
        assertEquals(listOf("t1", "t2", "t3"), f.requested)
    }

    @Test
    fun `requests made together download one track at a time`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pinAlbum(FIRST)
        f.downloads.pinAlbum(SECOND)
        f.downloads.pin(T2)

        f.awaitArtist(GroupPinState.All)
        assertEquals(1, f.mostAtOnce.get())
    }

    @Test
    fun `an album and an artist read as downloading until their request ends`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(this, gate = gate)

        f.downloads.pinArtist(ARTIST)
        f.downloads.pinAlbum(SECOND)
        f.downloads.pin(T3)

        val pins = f.downloads.groupPins.first()
        assertEquals(GroupPinState.Downloading, pins.artist(ARTIST, ALBUMS))
        assertEquals(GroupPinState.Downloading, pins.album(SECOND))
        assertEquals(PinState.Downloading, f.downloads.pinStates.first()["t3"])
        gate.complete(Unit)
    }

    @Test
    fun `a track that fails does not stop the tracks after it`() = runBlocking<Unit> {
        val f = Fixture(this, failing = setOf("t1"))

        f.downloads.pinArtist(ARTIST)

        val pins = f.awaitArtist(GroupPinState.Some)
        assertEquals(GroupPinState.Some, pins.album(FIRST))
        assertEquals(GroupPinState.All, pins.album(SECOND))
        assertNull(f.cache.localPath("t1"))
        assertNotNull(f.cache.localPath("t2"))
    }

    @Test
    fun `a second request for an album that is running does nothing new`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(this, gate = gate)

        f.downloads.pinAlbum(FIRST)
        f.downloads.pinAlbum(FIRST)
        gate.complete(Unit)

        f.awaitAlbum(FIRST, GroupPinState.All)
        assertEquals(1, f.libraryServer.albumTrackRequests)
    }

    @Test
    fun `removing an album deletes its downloads and leaves other albums`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinArtist(ARTIST)
        f.awaitArtist(GroupPinState.All)

        f.downloads.unpinAlbums(listOf(FIRST))

        val pins = f.awaitAlbum(FIRST, GroupPinState.None)
        assertNull(f.cache.localPath("t1"))
        assertNull(f.cache.localPath("t2"))
        assertEquals(GroupPinState.All, pins.album(SECOND))
    }

    @Test
    fun `an artist with no known albums reads as not downloaded`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinArtist(ARTIST)
        f.awaitArtist(GroupPinState.All)

        assertEquals(GroupPinState.None, f.downloads.groupPins.first().artist(ARTIST, emptyList()))
    }

    @Test
    fun `a playlist downloaded from its row is listed with all of its songs`() = runBlocking<Unit> {
        val f = Fixture(this)
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())

        f.downloads.pinPlaylist(MIX)

        f.awaitPlaylist(GroupPinState.All)
        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
    }

    @Test
    fun `one song downloaded on a playlist's screen lists the playlist with that song`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pin(T3, from = MIX)

        f.awaitPlaylist(GroupPinState.Some)
        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T3), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertEquals(listOf("t3"), f.requested)
    }

    @Test
    fun `a playlist started from one song also lists its songs that were already on the phone`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T1)

        f.downloads.pin(T3, from = MIX)

        f.awaitPlaylist(GroupPinState.All)
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `songs downloaded with their artist do not make their playlist appear`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pinArtist(ARTIST)

        val pins = f.awaitArtist(GroupPinState.All)
        assertEquals(GroupPinState.None, pins.playlist(MIX))
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `every song of a playlist downloaded one at a time does not make it appear`() = runBlocking<Unit> {
        val f = Fixture(this)

        f.downloads.pin(T3)
        f.downloads.pin(T1)

        f.awaitDownloaded("t1")
        assertEquals(GroupPinState.None, f.downloads.groupPins.first().playlist(MIX))
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `a song downloaded outside a downloaded playlist appears in it`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3, from = MIX)
        f.awaitPlaylist(GroupPinState.Some)

        f.downloads.pin(T1)

        f.awaitPlaylist(GroupPinState.All)
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `a playlist with one song removed stays downloaded and reads as some`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpin("t3")

        f.awaitPlaylist(GroupPinState.Some)
        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `a playlist with a song that failed is recorded and reads as some`() = runBlocking<Unit> {
        val f = Fixture(this, failing = setOf("t3"))

        f.downloads.pinPlaylist(MIX)

        f.awaitPlaylist(GroupPinState.Some)
        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `a playlist whose last song is removed does not come back with a song from Songs`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpin("t3")
        f.downloads.unpinAlbums(listOf(FIRST))
        f.downloads.pin(T3)

        f.awaitDownloaded("t3")
        assertEquals(GroupPinState.None, f.downloads.groupPins.first().playlist(MIX))
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `a playlist of which no song arrived does not come back with a song from Songs`() = runBlocking<Unit> {
        val failing = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf("t1", "t3")) }
        val f = Fixture(this, failing = failing)
        f.downloads.pinPlaylist(MIX)
        f.downloads.groupPins.first { it.playlist(MIX) == GroupPinState.Downloading }
        f.awaitPlaylist(GroupPinState.None)

        failing.clear()
        f.downloads.pin(T3)

        f.awaitDownloaded("t3")
        assertEquals(GroupPinState.None, f.downloads.groupPins.first().playlist(MIX))
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `removing a playlist download deletes the songs downloaded from it`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3, from = MIX)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        f.awaitPlaylist(GroupPinState.None)
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
        assertNull(f.cache.localPath("t1"))
        assertNull(f.cache.localPath("t3"))
    }

    @Test
    fun `removing a playlist download keeps a song that was downloaded on its own`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T1)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        assertNotNull(f.cache.localPath("t1"))
        assertNull(f.cache.localPath("t3"))
    }

    @Test
    fun `removing a playlist download keeps a song that another downloaded playlist lists`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.downloads.pinPlaylist(DRIVE)
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.groupPins.first { it.playlist(DRIVE) == GroupPinState.All }

        f.downloads.unpinPlaylist(MIX.id)

        assertNotNull(f.cache.localPath("t1"))
        assertNull(f.cache.localPath("t3"))
        assertEquals(listOf(DRIVE), f.downloads.downloadedPlaylists.first { it.size == 1 })
    }

    @Test
    fun `downloading its album makes a playlist song an own download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.pinAlbum(SECOND)
        f.downloads.groupPins.first { it.album(SECOND) == GroupPinState.Downloading }
        f.awaitAlbum(SECOND, GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        assertNotNull(f.cache.localPath("t3"))
        assertNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a playlist does not turn an own download into a playlist download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinAlbum(SECOND)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        assertNotNull(f.cache.localPath("t3"))
    }

    @Test
    fun `a song removed and downloaded again with a playlist is a playlist download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T1)
        f.awaitDownloaded("t1")
        f.downloads.unpin("t1")
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        assertNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a rolling copy downloaded with a playlist is a playlist download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.cache.prefetch(listOf(T1))
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)

        f.downloads.unpinPlaylist(MIX.id)

        assertNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a fetched song list replaces the songs and the order of the downloaded playlist`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T1, T3)

        f.open(MIX)

        assertEquals(listOf(T1, T3), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `a fetched playlist list renames the downloaded playlist`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlists = listOf(MIX.copy(name = "Mixed"), DRIVE)

        f.openPlaylists()

        assertEquals(listOf(MIX.copy(name = "Mixed")), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `a playlist downloaded as a whole downloads a song added on the server, as a playlist download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T3, T1, T2)

        f.open(MIX)

        f.awaitSongs(MIX, listOf(T3, T1, T2))
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.unpinPlaylist(MIX.id)
        assertNull(f.cache.localPath("t2"))
    }

    @Test
    fun `a refresh brings a downloaded playlist up to date without its screen being opened`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlists = listOf(MIX)
        f.serverLists(MIX, T3, T1, T2)

        f.downloads.refresh()

        f.awaitSongs(MIX, listOf(T3, T1, T2))
        f.awaitDownloaded("t2")
    }

    @Test
    fun `a playlist with hand-picked songs lists a song added on the server and does not download it`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3, from = MIX)
        f.awaitPlaylist(GroupPinState.Some)
        f.serverLists(MIX, T3, T1, T2)

        f.open(MIX)

        assertEquals(GroupPinState.Some, f.downloads.groupPins.first().playlist(MIX))
        f.downloads.pin(T2)
        f.awaitSongs(MIX, listOf(T3, T2))
        assertEquals(listOf("t3", "t2"), f.requested)
    }

    @Test
    fun `a hand-picked playlist downloaded from its row is brought up to date and becomes whole`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3, from = MIX)
        f.awaitPlaylist(GroupPinState.Some)
        f.serverLists(MIX, T3, T1, T2)

        f.downloads.pinPlaylist(MIX)
        f.awaitSongs(MIX, listOf(T3, T1, T2))
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T3, T1, T2, T4)
        f.open(MIX)

        f.awaitSongs(MIX, listOf(T3, T1, T2, T4))
    }

    @Test
    fun `a song the person removed from a whole playlist does not come back`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.unpin("t3")
        f.serverLists(MIX, T3, T1, T2)

        f.open(MIX)

        f.awaitSongs(MIX, listOf(T1, T2))
        f.awaitPlaylist(GroupPinState.Some)
        assertEquals(listOf("t3", "t1", "t2"), f.requested)
    }

    @Test
    fun `a song removed on the server leaves the downloaded playlist and its playlist download is deleted`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T1)

        f.open(MIX)

        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertEquals(GroupPinState.All, f.downloads.groupPins.first().playlist(MIX))
        assertNull(f.cache.localPath("t3"))
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a song removed on the server stays on the phone when it is an own download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T1)

        f.open(MIX)

        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
        assertEquals(emptyList(), f.libraryServer.songsAsked)
    }

    @Test
    fun `a song that left a playlist keeps its copy when the server no longer has the song`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T1)
        f.libraryServer.lostSongs = setOf("t3")

        f.open(MIX)

        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
        assertEquals(listOf("t3"), f.libraryServer.songsAsked)
    }

    @Test
    fun `a shorter song list changes nothing when the list of playlists gives another count`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlistTracks += MIX.id to listOf(T1, T2)
        f.libraryServer.playlists = listOf(MIX.copy(songCount = 3), DRIVE)

        f.open(MIX)

        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
        assertEquals(listOf("t3", "t1"), f.requested)
    }

    @Test
    fun `a shorter song list changes nothing when the list of playlists lacks the playlist`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlistTracks += MIX.id to listOf(T1)
        f.libraryServer.playlists = listOf(DRIVE)

        f.open(MIX)

        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
    }

    @Test
    fun `a song removed on the server stays on the phone when another downloaded playlist lists it`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.downloads.pinPlaylist(DRIVE)
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.groupPins.first { it.playlist(DRIVE) == GroupPinState.All }
        f.serverLists(MIX, T3)

        f.open(MIX)

        assertEquals(listOf(T3), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a server that cannot be reached changes nothing`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.open(MIX)
        f.serverLists(MIX, T2)
        f.libraryServer.playlists = listOf(DRIVE)
        f.libraryServer.offline = true

        f.open(MIX)
        f.openPlaylists()
        f.downloads.pinPlaylist(MIX)
        f.downloads.groupPins.first { it.playlist(MIX) == GroupPinState.Downloading }
        f.awaitPlaylist(GroupPinState.All)

        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertEquals(listOf("t3", "t1"), f.requested)
    }

    @Test
    fun `an answer with no playlists changes nothing`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlists = emptyList()

        f.openPlaylists()

        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `an answer with no songs changes nothing`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX)

        f.open(MIX)

        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
    }

    @Test
    fun `a playlist deleted on the server has its download removed`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.libraryServer.playlists = listOf(DRIVE)

        f.openPlaylists()

        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
        assertEquals(GroupPinState.None, f.downloads.groupPins.first().playlist(MIX))
        assertNull(f.cache.localPath("t3"))
        assertNull(f.cache.localPath("t1"))
    }

    @Test
    fun `the playlists of another server remove no download`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        val other = FakeLibraryServer(playlists = listOf(DRIVE))
        val onOther = Downloads(f.cache, LibraryRepository(other, FakeMetadataDao()), this, f.playlistDao, server = "other")

        onOther.playlists().collect()

        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertNotNull(f.cache.localPath("t3"))
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a song list for an id recorded under another server changes nothing`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        val other = FakeLibraryServer(
            playlists = listOf(MIX.copy(name = "Theirs")),
            playlistTracks = mapOf(MIX.id to listOf(T2)),
        )
        val onOther = Downloads(f.cache, LibraryRepository(other, FakeMetadataDao()), this, f.playlistDao, server = "other")

        onOther.refresh()
        onOther.playlistTracks(MIX.id).collect()
        onOther.refresh()

        assertEquals(listOf(MIX), f.downloads.downloadedPlaylists.first())
        assertEquals(listOf(T3, T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNotNull(f.cache.localPath("t3"))
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a download from a playlist whose id another server's record has keeps that server's copies`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        val theirs = MIX.copy(name = "Theirs")
        val other = FakeLibraryServer(playlists = listOf(theirs), playlistTracks = mapOf(MIX.id to listOf(T2)))
        val onOther = Downloads(f.cache, LibraryRepository(other, FakeMetadataDao()), this, f.playlistDao, server = "other")

        onOther.pinPlaylist(theirs)
        onOther.downloadedPlaylistTracks(MIX.id).first { it == listOf(T2) }
        onOther.refresh()

        assertEquals(listOf("t3", "t1", "t2"), f.requested)
        assertNotNull(f.cache.localPath("t3"))
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a list of playlists renames a record that names no server and never removes it`() = runBlocking<Unit> {
        val f = Fixture(this)
        val before = Downloads(f.cache, LibraryRepository(f.libraryServer, FakeMetadataDao()), this, f.playlistDao, server = "")
        before.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        val mixed = MIX.copy(name = "Mixed")

        f.libraryServer.playlists = listOf(mixed)
        f.openPlaylists()
        f.libraryServer.playlists = listOf(DRIVE)
        f.openPlaylists()

        assertEquals(listOf(mixed), f.downloads.downloadedPlaylists.first())
        assertNotNull(f.cache.localPath("t3"))
    }

    @Test
    fun `a record that names no server follows the first song list it is given`() = runBlocking<Unit> {
        val f = Fixture(this)
        val before = Downloads(f.cache, LibraryRepository(f.libraryServer, FakeMetadataDao()), this, f.playlistDao, server = "")
        before.pinPlaylist(MIX)
        f.awaitPlaylist(GroupPinState.All)
        f.serverLists(MIX, T1)
        f.libraryServer.playlists = listOf(MIX.copy(songCount = 1))

        f.downloads.refresh()

        assertEquals(listOf(T1), f.downloads.downloadedPlaylistTracks(MIX.id).first())
        assertNull(f.cache.localPath("t3"))
        f.libraryServer.playlists = listOf(DRIVE)
        f.openPlaylists()
        assertEquals(emptyList(), f.downloads.downloadedPlaylists.first())
    }

    @Test
    fun `a playlist deleted on the server keeps own downloads and songs of another downloaded playlist`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T3)
        f.downloads.pinPlaylist(MIX)
        f.downloads.pinPlaylist(DRIVE)
        f.awaitPlaylist(GroupPinState.All)
        f.downloads.groupPins.first { it.playlist(DRIVE) == GroupPinState.All }
        f.libraryServer.playlists = listOf(DRIVE)

        f.openPlaylists()

        assertEquals(listOf(DRIVE), f.downloads.downloadedPlaylists.first())
        assertNotNull(f.cache.localPath("t3"))
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `a downloaded album lists its downloaded tracks in album order`() = runBlocking<Unit> {
        val f = Fixture(this)
        f.downloads.pin(T2)
        f.downloads.pin(T3)
        f.downloads.pinStates.first { it["t3"] == PinState.Downloaded }

        assertEquals(listOf(T2), f.downloads.downloadedAlbumTracks(FIRST.id).first())
    }
}
