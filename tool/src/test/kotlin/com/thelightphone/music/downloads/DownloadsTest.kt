package com.thelightphone.music.downloads

import com.thelightphone.music.cache.FakeCacheDao
import com.thelightphone.music.cache.PinState
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.cache.TrackServer
import com.thelightphone.music.library.FakeLibraryServer
import com.thelightphone.music.library.FakeMetadataDao
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.IOException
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

/** An artist with two albums on a server where the tracks in [failing] cannot be downloaded. */
private class Fixture(
    scope: CoroutineScope,
    failing: Set<String> = emptySet(),
    gate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
) {
    val requested = CopyOnWriteArrayList<String>()
    private val running = AtomicInteger()
    val mostAtOnce = AtomicInteger()
    val libraryServer = FakeLibraryServer(
        artistAlbums = ALBUMS,
        albumTracks = mapOf(FIRST.id to listOf(T1, T2), SECOND.id to listOf(T3)),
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
    val downloads = Downloads(cache, LibraryRepository(libraryServer, FakeMetadataDao()), scope)

    suspend fun awaitAlbum(album: Album, state: GroupPinState) = downloads.groupPins.first { it.album(album) == state }
    suspend fun awaitArtist(state: GroupPinState) = downloads.groupPins.first { it.artist(ARTIST, ALBUMS) == state }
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
}
