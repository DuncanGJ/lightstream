package com.thelightphone.music.cache

import com.thelightphone.music.model.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun track(id: String) = Track(
    id = id,
    title = "Title $id",
    artist = null,
    album = null,
    albumId = null,
    trackNumber = null,
    durationSec = null,
)

private const val BODY = "12345678" // 8 bytes per "track"

private class Fixture(budgetBytes: Long = Long.MAX_VALUE) {
    val server = FakeTrackServer(BODY)
    val dao = FakeCacheDao()
    val dir: File = createTempDirectory("trackcache-test").toFile()
    private var clock = 0L
    val cache = TrackCache(
        dao = dao,
        server = server,
        dir = dir,
        budgetBytes = { budgetBytes },
        now = { ++clock },
    )
}

class TrackCacheTest {

    @Test
    fun `a prefetched track is served from disk`() = runBlocking {
        val f = Fixture()

        f.cache.prefetch(listOf(track("t1")))

        val path = assertNotNull(f.cache.localPath("t1"))
        assertEquals(BODY, File(path).readText())
    }

    @Test
    fun `prefetch downloads each track only once`() = runBlocking {
        val f = Fixture()

        f.cache.prefetch(listOf(track("t1")))
        f.cache.prefetch(listOf(track("t1")))

        assertEquals(1, f.server.requested.size)
    }

    @Test
    fun `a stale row self-heals and the track re-downloads`() = runBlocking<Unit> {
        val f = Fixture()
        f.cache.prefetch(listOf(track("t1")))
        val path = assertNotNull(f.cache.localPath("t1"))

        File(path).delete() // disk and index now disagree

        assertNull(f.cache.localPath("t1"), "missing file must not be served")
        f.cache.prefetch(listOf(track("t1")))
        assertEquals(2, f.server.requested.size, "self-heal must allow a re-download")
        assertNotNull(f.cache.localPath("t1"))
    }

    @Test
    fun `usage reports the cache and clear empties it`() = runBlocking {
        val f = Fixture()
        f.cache.prefetch(listOf(track("t1"), track("t2")))

        val usage = f.cache.usage()
        assertEquals(2, usage.tracks)
        assertEquals(2L * BODY.length, usage.bytes)

        f.cache.clear()

        assertEquals(0, f.cache.usage().tracks)
        assertNull(f.cache.localPath("t1"), "cleared tracks must not be served")
    }

    @Test
    fun `eviction drops the least-recently-used track beyond the budget`() = runBlocking<Unit> {
        val f = Fixture(budgetBytes = 2L * BODY.length) // room for two tracks

        f.cache.prefetch(listOf(track("t1")))
        f.cache.prefetch(listOf(track("t2")))
        f.cache.touch("t1")                  // t1 is now fresher than t2
        f.cache.prefetch(listOf(track("t3"))) // over budget → evict LRU

        assertNull(f.cache.localPath("t2"), "t2 was least-recently-used and must be evicted")
        assertNotNull(f.cache.localPath("t1"), "touched t1 must survive")
        assertNotNull(f.cache.localPath("t3"), "the newest track must survive")
    }

    @Test
    fun `a pinned track plays from disk with the network off`() = runBlocking<Unit> {
        val f = Fixture()

        f.cache.pin(track("t1"))
        f.server.offline = true

        val path = assertNotNull(f.cache.localPath("t1"))
        assertEquals(BODY, File(path).readText())
        assertEquals(mapOf("t1" to PinState.Downloaded), f.cache.pinStates.first())
    }

    @Test
    fun `pinning a track the rolling cache holds keeps that copy without a second download`() = runBlocking<Unit> {
        val f = Fixture()
        f.cache.prefetch(listOf(track("t1")))

        f.cache.pin(track("t1"))

        assertEquals(1, f.server.requested.size)
        assertEquals(PinState.Downloaded, f.cache.pinStates.first()["t1"])
    }

    @Test
    fun `eviction never removes a pinned track and its bytes are outside the budget`() = runBlocking<Unit> {
        val f = Fixture(budgetBytes = 2L * BODY.length) // room for two rolling tracks

        f.cache.pin(track("p1")) // the oldest entry of all
        f.cache.prefetch(listOf(track("t1"), track("t2"), track("t3")))

        assertNotNull(f.cache.localPath("p1"), "a pinned track must survive eviction")
        assertNull(f.cache.localPath("t1"), "the oldest rolling track is the one evicted")
        assertNotNull(f.cache.localPath("t2"), "two rolling tracks still fit beside the pinned one")
        assertNotNull(f.cache.localPath("t3"))
    }

    @Test
    fun `usage and clear leave pinned tracks out`() = runBlocking<Unit> {
        val f = Fixture()
        f.cache.pin(track("p1"))
        f.cache.prefetch(listOf(track("t1")))

        assertEquals(CacheUsage(bytes = BODY.length.toLong(), tracks = 1), f.cache.usage())

        f.cache.clear()

        assertNull(f.cache.localPath("t1"))
        assertNotNull(f.cache.localPath("p1"), "clearing the audio cache must keep pinned downloads")
    }

    @Test
    fun `unpin deletes the copy`() = runBlocking<Unit> {
        val f = Fixture()
        f.cache.pin(track("t1"))
        val path = assertNotNull(f.cache.localPath("t1"))

        f.cache.unpin("t1")

        assertNull(f.cache.localPath("t1"))
        assertEquals(false, File(path).exists())
        assertEquals(emptyMap(), f.cache.pinStates.first())
    }

    @Test
    fun `a track unpinned during its download is not downloaded when the download ends`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val dao = FakeCacheDao()
        val dir = createTempDirectory("trackcache-test").toFile()
        val cache = TrackCache(dao, { _, into -> started.complete(Unit); gate.await(); into.writeText(BODY) }, dir)
        val pin = launch { cache.pin(track("t1")) }
        started.await()

        cache.unpin("t1")
        gate.complete(Unit)
        pin.join()

        assertNull(cache.localPath("t1"))
        assertEquals(emptyMap(), cache.pinStates.first())
        assertEquals(emptyList(), dir.list().orEmpty().toList())

        cache.pin(track("t1"))
        assertEquals(PinState.Downloaded, cache.pinStates.first()["t1"])
        assertEquals(BODY, File(assertNotNull(cache.localPath("t1"))).readText())
    }

    @Test
    fun `a pin that fails offline leaves the track not downloaded and no file behind`() = runBlocking<Unit> {
        val f = Fixture()
        f.server.offline = true

        assertFailsWith<IOException> { f.cache.pin(track("t1")) }

        assertNull(f.cache.localPath("t1"))
        assertEquals(emptyMap(), f.cache.pinStates.first())
        assertEquals(emptyList(), f.dir.list().orEmpty().toList())
    }

    @Test
    fun `a download cut off midway leaves no file and no row`() = runBlocking<Unit> {
        val dao = FakeCacheDao()
        val dir = createTempDirectory("trackcache-test").toFile()
        val cache = TrackCache(dao, { _, into -> into.writeText("1234"); throw IOException("connection reset") }, dir)

        assertFailsWith<IOException> { cache.pin(track("t1")) }
        cache.prefetch(listOf(track("t2")))

        assertEquals(emptyList(), dir.list().orEmpty().toList())
        assertNull(dao.get("t1"))
        assertNull(dao.get("t2"))
    }

    @Test
    fun `a track whose id is not a file name downloads into the cache folder`() = runBlocking<Unit> {
        val f = Fixture()

        listOf("a/b", "../escape", "a_b", "a%2Fb").forEach { f.cache.pin(track(it)) }

        val files = listOf("a/b", "../escape", "a_b", "a%2Fb").map { File(assertNotNull(f.cache.localPath(it))) }
        assertEquals(4, files.distinct().size, "two ids must not share a file")
        files.forEach { assertEquals(f.dir.canonicalFile, it.canonicalFile.parentFile) }
    }

    @Test
    fun `a track whose id is a file name keeps the file name it had`() = runBlocking<Unit> {
        val f = Fixture()

        f.cache.prefetch(listOf(track("al-3f9c_0.B")))

        assertEquals(File(f.dir, "al-3f9c_0.B.mp3").absolutePath, f.cache.localPath("al-3f9c_0.B"))
    }

    @Test
    fun `a part file left by a download that never ended is deleted when the cache starts`() {
        val dir = createTempDirectory("trackcache-test").toFile()
        File(dir, "download123.part").writeText("1234")
        File(dir, "t1.mp3").writeText(BODY)

        TrackCache(FakeCacheDao(), FakeTrackServer(), dir)

        assertEquals(listOf("t1.mp3"), dir.list().orEmpty().toList())
    }

    @Test
    fun `a cache that starts in the same folder leaves a running download alone`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val dao = FakeCacheDao()
        val dir = createTempDirectory("trackcache-test").toFile()
        val cache = TrackCache(dao, { _, into -> into.writeText(BODY); started.complete(Unit); gate.await() }, dir)
        val pin = launch { cache.pin(track("t1")) }
        started.await()

        TrackCache(dao, FakeTrackServer(), dir)
        gate.complete(Unit)
        pin.join()

        assertEquals(BODY, File(assertNotNull(cache.localPath("t1"))).readText())
    }

    @Test
    fun `a track reads as downloading until its pin finishes`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val dao = FakeCacheDao()
        val cache = TrackCache(
            dao = dao,
            server = { _, into -> gate.await(); into.writeText(BODY) },
            dir = createTempDirectory("trackcache-test").toFile(),
        )

        val pin = launch { cache.pin(track("t1")) }
        assertEquals(PinState.Downloading, cache.pinStates.first { it.isNotEmpty() }["t1"])

        gate.complete(Unit)
        pin.join()
        assertEquals(PinState.Downloaded, cache.pinStates.first()["t1"])
    }

    @Test
    fun `pinned tracks are listed by title with the network off`() = runBlocking<Unit> {
        val f = Fixture()
        f.cache.pin(track("t2"))
        f.cache.pin(track("t1"))
        f.cache.prefetch(listOf(track("rolling")))
        f.server.offline = true

        assertEquals(listOf(track("t1"), track("t2")), f.cache.pinnedTracks.first())
    }
}
