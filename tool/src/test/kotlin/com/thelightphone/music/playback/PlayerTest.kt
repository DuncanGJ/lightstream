package com.thelightphone.music.playback

import com.thelightphone.music.model.Track
import com.thelightphone.music.queue.ListSource
import com.thelightphone.music.queue.ShuffledSource
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private fun track(id: String) = Track(
    id = id,
    title = "Title $id",
    artist = null,
    album = null,
    albumId = null,
    trackNumber = null,
    durationSec = null,
)

/** The Rolling cache, faked: a set of cached ids, and a record of every track it was asked to keep ready. */
private class FakeRollingCache : RollingCache {
    private val cached = CopyOnWriteArrayList<String>()
    val prefetchRequests = CopyOnWriteArrayList<String>()

    /** While set, every lookup waits on it: the gap between a skip and the window reaching the player. */
    var hold: CompletableDeferred<Unit>? = null

    override suspend fun localPath(trackId: String): String? {
        hold?.await()
        return if (trackId in cached) "/cache/$trackId.mp3" else null
    }
    override suspend fun touch(trackId: String) = Unit
    override suspend fun prefetch(tracks: List<Track>) {
        tracks.forEach { prefetchRequests.add(it.id); cached.addIfAbsent(it.id) }
    }
}

/**
 * The playback seam, faked — a detached player that owns a pushed window and walks it by itself,
 * exactly as media3 does inside the SDK's audio service once the tool screen is gone.
 */
private class FakePlaybackController : PlaybackController {
    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state
    override var onIndexChanged: ((Int) -> Unit)? = null
    override var onWindowEnd: (() -> Unit)? = null

    /** Every window handed over, from its start entry on — a new entry means playback was re-pointed, not just advanced. */
    val windows = mutableListOf<List<PlayableTrack>>()

    /** The last window whole, with the History entries the session can step back into. */
    private var loaded = emptyList<PlayableTrack>()
    private var index = 0
    var stopped = false

    /** What the SDK reports as duration once a window starts; 0 = "stream not prepared yet". */
    var durationOnPlay = 100_000

    override fun play(window: List<PlayableTrack>, startIndex: Int, startPositionMs: Int) {
        windows.add(window.drop(startIndex))
        loaded = window
        index = startIndex
        started()
        stopped = false
        _state.value = PlaybackState(PlaybackStatus.PLAYING, positionMs = startPositionMs, durationMs = durationOnPlay)
    }
    override fun replaceUpcoming(index: Int, tracks: List<PlayableTrack>) {
        loaded = loaded.take(index + 1) + tracks
        if (this.index > index) {
            this.index = index + 1
            started()
        }
    }
    override fun pause() { _state.value = _state.value.copy(status = PlaybackStatus.PAUSED) }
    override fun resume() { stopped = false; _state.value = _state.value.copy(status = PlaybackStatus.PLAYING) }
    override fun stop() { stopped = true; _state.value = _state.value.copy(status = PlaybackStatus.STOPPED, positionMs = 0) }
    override fun clear() { cleared = true; stopped = false; _state.value = PlaybackState() }
    var cleared = false
    override fun seekTo(positionMs: Int) {
        seeks.add(positionMs)
        _state.value = _state.value.copy(positionMs = positionMs.coerceIn(0, _state.value.durationMs))
    }
    override fun release() {}

    /** Every seek the player asked for, unclamped — the seam hands over what the tool decided. */
    val seeks = mutableListOf<Int>()

    fun setPosition(ms: Int) { _state.value = _state.value.copy(positionMs = ms) }

    /** Audio advances again, as after a play from a car or headset. */
    fun playing() { _state.value = _state.value.copy(status = PlaybackStatus.PLAYING) }

    /** media3 left READY mid-window (track boundary, network stall) while still meant to play. */
    fun buffer() { _state.value = _state.value.copy(status = PlaybackStatus.BUFFERING) }

    /** The current entry failed: like the SDK, the player stops rather than advancing. */
    fun fail(kind: PlaybackErrorKind) {
        _state.value = _state.value.copy(status = PlaybackStatus.ERROR, error = PlaybackError(kind, "TEST"))
    }

    /** The current entry finishes: the player steps through its window, or runs out of it. */
    fun completeCurrent() {
        if (loaded.isEmpty()) return
        if (index + 1 < loaded.size) {
            index++
            started()
            onIndexChanged?.invoke(index)
        } else {
            _state.value = _state.value.copy(status = PlaybackStatus.ENDED)
            onWindowEnd?.invoke()
        }
    }

    /** A car / headset "previous": the session steps back inside its window by itself. */
    fun retreat() {
        if (index == 0) return
        index--
        started()
        onIndexChanged?.invoke(index)
    }

    /** Every entry that started playing, in order: a wrong song heard for a moment shows up here. */
    val played = mutableListOf<String?>()
    private fun started() { played.add(nowPlayingId()) }

    /** The entries the session will walk into after the current one. */
    fun upcomingIds(): List<String?> = loaded.drop(index + 1).map { playedId(it.source) }

    /** What is coming out of the speaker right now. */
    val nowPlaying: PlayableTrack? get() = loaded.getOrNull(index)
}

private class Fixture(scope: CoroutineScope) {
    val cache = FakeRollingCache()
    val controller = FakePlaybackController()
    val player = Player(cache, controller, scope, resolveRemote = { AudioSource.Remote("https://s.test/stream?id=$it") })
}

/** The observable queue window, as ids — the queue page's exact view of the Player. */
private fun Player.upcomingIds(): List<String> = upcoming.value.map { it.track.id }

private suspend fun awaitUntil(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 2_000
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for: $what")
        delay(10)
    }
}

private fun playedId(source: AudioSource): String? = when (source) {
    is AudioSource.Remote -> Url(source.url).parameters["id"]
    is AudioSource.Local -> source.path.substringAfterLast('/').removeSuffix(".mp3")
}

/** The track ids of the window the detached player currently holds. */
private fun FakePlaybackController.windowIds(): List<String?> =
    windows.lastOrNull().orEmpty().map { playedId(it.source) }

private fun FakePlaybackController.nowPlayingId(): String? = nowPlaying?.let { playedId(it.source) }

private fun timed(id: String) = track(id).copy(durationSec = 214)

/**
 * Runs [change] at [fromMs] of a playing track while the next window is still being resolved, and
 * checks the time shown for the track it lands on, [expectedId], is that track's own.
 */
private suspend fun assertNoStaleTime(f: Fixture, fromMs: Int, expectedId: String, change: Player.() -> Unit) {
    val handedOver = f.controller.windows.size
    f.controller.setPosition(fromMs)
    awaitUntil("old position shown") { f.player.state.value.positionMs == fromMs }
    val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

    f.player.change()
    awaitUntil("track changed") { f.player.current.value?.id == expectedId }
    awaitUntil("time reset with the track") { f.player.state.value.positionMs == 0 }
    assertEquals(214_000, f.player.state.value.durationMs, "the new track's library length, not the old track's")

    f.controller.setPosition(fromMs + 250) // the old track is still playing, and still reporting
    delay(50)
    assertEquals(0, f.player.state.value.positionMs, "a late report for the old track is not the new track's time")

    hold.complete(Unit)
    awaitUntil("handed over") { f.controller.windows.size == handedOver + 1 }
    f.controller.setPosition(2_000)
    awaitUntil("the new track's own time") { f.player.state.value.positionMs == 2_000 }
    assertEquals(f.controller.durationOnPlay, f.player.state.value.durationMs)
}

class PlayerTest {

    @Test
    fun `next shows the new track at zero until the player reports for it`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), timed("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        assertNoStaleTime(f, fromMs = 23_000, expectedId = "a2") { skipNext() }
        f.player.release()
    }

    @Test
    fun `stepping back shows the earlier track at zero until the player reports for it`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(timed("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.player.skipNext()
        awaitUntil("second track") { f.controller.nowPlayingId() == "a2" }

        assertNoStaleTime(f, fromMs = 1_000, expectedId = "a1") { skipPrevious() }
        f.player.release()
    }

    @Test
    fun `picking a track shows it at zero until the player reports for it`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        assertNoStaleTime(f, fromMs = 23_000, expectedId = "b1") { playFrom(ListSource("B", listOf(timed("b1"))), 0) }
        f.player.release()
    }

    @Test
    fun `previous straight after next returns to the track that was left`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.setPosition(23_000)
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("skipped") { f.player.current.value?.id == "a2" }
        f.player.skipPrevious() // the 0:23 still reported belongs to a1; a2 is at 0:00, so this steps back
        awaitUntil("stepped back") { f.player.current.value?.id == "a1" }
        hold.complete(Unit)

        awaitUntil("back on a1") { f.controller.nowPlayingId() == "a1" }
        assertEquals(emptyList(), f.controller.seeks, "the track being left is not restarted")
        f.player.release()
    }

    @Test
    fun `a slow track change does not overtake the one made after it`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"), track("a4"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val firstHold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("first skip") { f.player.current.value?.id == "a2" }
        f.cache.hold = null // the second change resolves at once
        val prefetched = f.cache.prefetchRequests.size
        f.player.skipNext()
        awaitUntil("second skip handed over") { f.controller.nowPlayingId() == "a3" }
        firstHold.complete(Unit)
        delay(100) // give the first change's window a chance to (wrongly) arrive

        assertEquals("a3", f.controller.nowPlayingId(), "the player holds the newer track's window")
        assertEquals("a3", f.player.current.value?.id, "the title agrees with what sounds")
        assertEquals(2, f.controller.windows.size, "the overtaken window never reaches the player")
        assertEquals(listOf("a4"), f.player.upcomingIds())
        assertTrue(f.cache.prefetchRequests.size > prefetched, "prefetch runs for the track that won")
        f.controller.setPosition(2_000)
        awaitUntil("the new track's own time") { f.player.state.value.positionMs == 2_000 }
        f.player.release()
    }

    @Test
    fun `a track change overtaken while it resolves is never handed over`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.setPosition(23_000)
        val firstHold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("first skip") { f.player.current.value?.id == "a2" }
        val secondHold = CompletableDeferred<Unit>().also { f.cache.hold = it }
        f.player.skipNext()
        awaitUntil("second skip") { f.player.current.value?.id == "a3" }
        f.cache.hold = null
        firstHold.complete(Unit) // the older change finishes resolving first
        delay(100)

        assertEquals(1, f.controller.windows.size, "a2 is no longer current, so its window is not played")
        assertEquals(0, f.player.state.value.positionMs, "a1 still sounds; its time is not a3's")

        secondHold.complete(Unit)
        awaitUntil("handed over") { f.controller.nowPlayingId() == "a3" }
        assertEquals("a3", f.player.current.value?.id)
        f.controller.setPosition(2_000)
        awaitUntil("the new track's own time") { f.player.state.value.positionMs == 2_000 }
        f.player.release()
    }

    @Test
    fun `the old track ending during a track change does not move past the chosen track`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("skipped") { f.player.current.value?.id == "a2" }
        f.controller.completeCurrent() // a1 ends in the window that is about to be replaced
        delay(100)
        hold.complete(Unit)

        awaitUntil("handed over") { f.controller.windows.size == 2 }
        assertEquals("a2", f.controller.nowPlayingId())
        assertEquals("a2", f.player.current.value?.id, "the title agrees with what sounds")
        f.player.release()
    }

    @Test
    fun `the old window ending during a track change does not end the queue`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.player.skipNext()
        awaitUntil("on the last track") { f.controller.nowPlayingId() == "a2" }
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipPrevious()
        awaitUntil("stepped back") { f.player.current.value?.id == "a1" }
        f.controller.completeCurrent() // a2 ends, and with it the window that is about to be replaced
        delay(100)
        hold.complete(Unit)

        awaitUntil("handed over") { f.controller.nowPlayingId() == "a1" }
        assertEquals("a1", f.player.current.value?.id, "the title agrees with what sounds")
        assertFalse(f.controller.cleared, "the queue did not end")
        f.player.release()
    }

    @Test
    fun `next past the end of the queue during a track change leaves nothing playing`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("skipped") { f.player.current.value?.id == "a2" }
        f.cache.hold = null
        f.player.skipNext()
        awaitUntil("queue finished") { f.controller.cleared }
        hold.complete(Unit)
        delay(100)

        assertEquals(1, f.controller.windows.size, "a2's window must not start after the queue ended")
        assertEquals(null, f.player.current.value)
        f.player.release()
    }

    @Test
    fun `playing hands the detached player the whole upcoming window, not one track`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)

        awaitUntil("window pushed") { f.controller.windows.isNotEmpty() }

        assertEquals(
            listOf("a1", "a2", "a3"),
            f.controller.windowIds(),
            "the player must be able to keep going without the tool screen",
        )
        f.player.release()
    }

    @Test
    fun `the window carries metadata for the platform's now-playing surfaces`() = runBlocking {
        val f = Fixture(this)
        val song = track("a1").copy(title = "Nightswimming", artist = "R.E.M.", album = "Automatic")

        f.player.playFrom(ListSource("A", listOf(song)), 0)
        awaitUntil("window pushed") { f.controller.windows.isNotEmpty() }

        val entry = f.controller.windows.last().single()
        assertEquals("Nightswimming", entry.title)
        assertEquals("R.E.M.", entry.artist)
        assertEquals("Automatic", entry.album)
        f.player.release()
    }

    @Test
    fun `a window entry is identified by its track id, not its salted stream URL`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("window pushed") { f.controller.windows.isNotEmpty() }

        assertEquals(
            listOf("a1", "a2"),
            f.controller.windows.last().map { it.id },
            "the session caches streamed bytes under this id; the URL changes on every resolve",
        )
        f.player.release()
    }

    @Test
    fun `an uncached track streams via its self-authenticating URL`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)

        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        val played = f.controller.nowPlaying!!.source
        assertTrue(played is AudioSource.Remote, "uncached tracks must stream")
        assertEquals("a1", playedId(played))
        f.player.release()
    }

    @Test
    fun `a cached track plays from the local file`() = runBlocking {
        val f = Fixture(this)
        f.cache.prefetch(listOf(track("a1")))

        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        assertTrue(f.controller.nowPlaying!!.source is AudioSource.Local, "cached tracks must play from disk")
        f.player.release()
    }

    @Test
    fun `the queue cursor follows the player advancing through the window on its own`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.controller.completeCurrent() // the detached player moved on by itself

        awaitUntil("cursor follows") { f.player.current.value?.id == "a2" }
        assertEquals("a2", f.controller.nowPlayingId())
        assertEquals(1, f.controller.windows.size, "an ordinary advance must not re-point playback")
        f.player.release()
    }

    @Test
    fun `previous deep into a track restarts it without touching history or the window`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("auto-advance") { f.player.current.value?.id == "a2" }

        f.controller.setPosition(5_000) // well past the restart threshold
        f.player.skipPrevious()

        awaitUntil("restarted") { f.controller.seeks == listOf(0) }
        assertEquals("a2", f.player.current.value?.id, "still the same track")
        assertEquals(1, f.controller.windows.size, "a restart is a seek, never a re-push")
        f.player.release()
    }

    @Test
    fun `previous twice in quick succession steps back a track`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("auto-advance") { f.player.current.value?.id == "a2" }
        f.controller.setPosition(5_000)

        f.player.skipPrevious() // restart → position is now 0
        awaitUntil("restarted") { f.player.state.value.positionMs == 0 }
        f.player.skipPrevious() // within the threshold → History

        awaitUntil("previous") { f.controller.nowPlayingId() == "a1" }
        assertEquals("a1", f.player.current.value?.id)
        f.player.release()
    }

    @Test
    fun `skipPrevious steps back through history when just started`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("auto-advance") { f.player.current.value?.id == "a2" }

        f.controller.setPosition(1_000)
        f.player.skipPrevious()
        awaitUntil("previous") { f.controller.nowPlayingId() == "a1" }
        f.player.release()
    }

    @Test
    fun `adding to the queue while idle queues without starting playback`() = runBlocking {
        val f = Fixture(this)

        f.player.addToQueue(track("x")) // nothing is playing
        awaitUntil("queued") { f.player.upcomingIds() == listOf("x") }

        assertTrue(f.controller.windows.isEmpty(), "nothing may start on its own")
        assertTrue(f.cache.prefetchRequests.isEmpty(), "idle queueing must not prefetch or stream")
        f.player.release()
    }

    @Test
    fun `stop parks the current track at the start and keeps it current`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.player.addToQueue(track("x"))
        awaitUntil("queued") { f.player.upcomingIds() == listOf("x", "a2") }

        f.player.stop()
        awaitUntil("stopped") { f.player.state.value.status == PlaybackStatus.STOPPED }

        assertEquals("a1", f.player.current.value?.id, "the stopped track stays on the now-playing surfaces")
        assertEquals(listOf("x", "a2"), f.player.upcomingIds(), "nothing moves in the queue")
        assertEquals(0, f.player.state.value.positionMs)

        f.player.togglePlayPause()
        awaitUntil("resumed") { f.player.state.value.status == PlaybackStatus.PLAYING }
        assertEquals(1, f.controller.windows.size, "resume plays the loaded window from the top of a1, no re-push")
        assertEquals("a1", f.controller.nowPlayingId())
        f.player.release()
    }

    @Test
    fun `adding to the queue while playing never restarts the current song`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.addToQueue(track("x"))
        awaitUntil("queued") { f.player.upcomingIds().firstOrNull() == "x" }
        delay(100) // give any (wrong) re-point a chance to happen

        assertEquals(1, f.controller.windows.size, "re-pointing mid-song would restart it")
        assertEquals("a1", f.controller.nowPlayingId(), "the current song must keep playing")
        f.player.release()
    }

    @Test
    fun `a track queued to play next is the only one heard after the current song`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.addToQueue(track("x"))
        awaitUntil("the session holds x next") { f.controller.upcomingIds() == listOf("x", "a2", "a3") }
        f.controller.completeCurrent()

        awaitUntil("x current") { f.player.current.value?.id == "x" }
        delay(50) // give any (wrong) re-point a chance to happen
        assertEquals(listOf<String?>("a1", "x"), f.controller.played, "the old next song must never start")
        assertEquals(1, f.controller.windows.size, "x plays on from the window, not from a re-point")
        f.player.release()
    }

    @Test
    fun `a reordered queue is the order heard after the current song`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.moveUpcoming(0, 1)
        awaitUntil("the session holds a3 next") { f.controller.upcomingIds() == listOf("a3", "a2") }
        f.controller.completeCurrent()

        awaitUntil("a3 current") { f.player.current.value?.id == "a3" }
        delay(50)
        assertEquals(listOf<String?>("a1", "a3"), f.controller.played, "the old next song must never start")
        f.player.release()
    }

    @Test
    fun `a removed next song is never heard`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.removeUpcoming(0)
        awaitUntil("the session holds a3 next") { f.controller.upcomingIds() == listOf("a3") }
        f.controller.completeCurrent()

        awaitUntil("a3 current") { f.player.current.value?.id == "a3" }
        delay(50)
        assertEquals(listOf<String?>("a1", "a3"), f.controller.played, "the removed song must never start")
        f.player.release()
    }

    @Test
    fun `repeat ONE switched on mid-song replays it without the next song starting`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.cycleRepeat() // OFF → ONE
        awaitUntil("the session holds a1 next") { f.controller.upcomingIds().firstOrNull() == "a1" }
        f.controller.completeCurrent()
        delay(50)

        assertEquals(listOf<String?>("a1", "a1"), f.controller.played, "a2 must never start")
        assertEquals("a1", f.player.current.value?.id)
        f.player.release()
    }

    @Test
    fun `a queue edit keeps the history a car previous steps back into`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("a2 current") { f.player.current.value?.id == "a2" }

        f.player.addToQueue(track("x"))
        awaitUntil("the session holds x next") { f.controller.upcomingIds() == listOf("x", "a3") }
        f.controller.retreat()

        awaitUntil("a1 current") { f.player.current.value?.id == "a1" }
        assertEquals("a1", f.controller.nowPlayingId(), "history stays behind the current track")
        awaitUntil("the session follows the queue from a1") {
            f.controller.upcomingIds() == f.player.upcomingIds()
        }
        assertEquals(1, f.controller.windows.size, "nothing was re-pointed")
        f.player.release()
    }

    @Test
    fun `an edit still resolving when the song ends is handed over at the boundary`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.addToQueue(track("x"))
        awaitUntil("queued") { f.player.upcomingIds().firstOrNull() == "x" }
        f.controller.completeCurrent() // the session moves on before it could be told about x
        awaitUntil("x current") { f.player.current.value?.id == "x" }
        hold.complete(Unit)

        awaitUntil("x playing") { f.controller.nowPlayingId() == "x" }
        delay(50) // give the overtaken edit a chance to land on the wrong entry
        assertEquals("x", f.controller.nowPlayingId())
        assertEquals(listOf<String?>("a2", "a3"), f.controller.upcomingIds())
        f.player.release()
    }

    @Test
    fun `an edit made while a skip resolves reaches the session`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }

        f.player.skipNext()
        awaitUntil("skipped") { f.player.current.value?.id == "a2" }
        f.player.addToQueue(track("x")) // the skip's window was built without x
        awaitUntil("queued") { f.player.upcomingIds() == listOf("x", "a3") }
        hold.complete(Unit)

        awaitUntil("a2 playing") { f.controller.nowPlayingId() == "a2" }
        awaitUntil("the session holds x next") { f.controller.upcomingIds() == listOf("x", "a3") }
        assertEquals(2, f.controller.windows.size, "the edit is handed over in place, without restarting a2")
        f.player.release()
    }

    @Test
    fun `a Play Next track plays before the rest of a shuffled list`() = runBlocking {
        val f = Fixture(this)
        val album = ListSource("A", (1..6).map { track("a$it") })
        val shuffled = (0 until 6).map { ShuffledSource(album, seed = 7).get(it)!!.id }
        f.player.playFrom(ShuffledSource(album, seed = 7), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.addToQueue(track("x"))
        awaitUntil("queued") { f.player.upcomingIds().firstOrNull() == "x" }
        assertEquals(listOf("x") + shuffled.drop(1), f.player.upcomingIds())

        val played = mutableListOf(f.player.current.value?.id)
        repeat(6) { step ->
            f.controller.completeCurrent()
            awaitUntil("track ${step + 2} current") { f.player.current.value?.id != played.last() }
            played.add(f.player.current.value?.id)
        }

        assertEquals<List<String?>>(listOf(shuffled.first(), "x") + shuffled.drop(1), played)
        assertNotEquals((1..6).map { "a$it" }, shuffled, "the fixture seed must not give album order")
        f.player.release()
    }

    @Test
    fun `the queue resumes via playNextInQueue after it ends`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("unloaded at end") { f.controller.cleared }

        f.player.addToQueue(track("x"))
        delay(100)
        assertEquals(1, f.controller.windows.size, "adding must not auto-play")
        assertEquals(null, f.player.current.value, "a finished song leaves now-playing")

        f.player.playNextInQueue()
        awaitUntil("resume") { f.controller.nowPlayingId() == "x" }

        f.player.skipPrevious()
        awaitUntil("previous") { f.controller.nowPlayingId() == "a1" }
        f.player.release()
    }

    @Test
    fun `repeat ONE replays on completion but the next button still advances`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.cycleRepeat() // OFF → ONE
        f.controller.completeCurrent()
        awaitUntil("replay") { f.controller.nowPlayingId() == "a1" }
        assertEquals("a1", f.player.current.value?.id, "natural completion must replay")

        f.player.skipNext()
        awaitUntil("user skip") { f.controller.nowPlayingId() == "a2" }
        assertEquals("a2", f.player.current.value?.id, "the next button must escape Repeat One")
        f.player.release()
    }

    @Test
    fun `queue edits re-emit the observable upcoming window`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("initial window") { f.player.upcomingIds() == listOf("a2", "a3") }

        f.player.moveUpcoming(0, 1)
        awaitUntil("move re-emits") { f.player.upcomingIds() == listOf("a3", "a2") }

        f.player.removeUpcoming(1)
        awaitUntil("remove re-emits") { f.player.upcomingIds() == listOf("a3") }
        f.player.release()
    }

    @Test
    fun `queue edits re-aim the rolling prefetch window`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.addToQueue(track("x")) // now up next — the prefetch window must include it
        awaitUntil("x prefetched") {
            "x" in f.cache.prefetchRequests
        }
        f.player.release()
    }

    @Test
    fun `reaching the end of the queue stops playback`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.controller.completeCurrent()
        awaitUntil("unloaded") { f.controller.cleared }

        assertEquals(1, f.controller.windows.size, "nothing further must play")
        assertEquals(null, f.player.current.value, "a finished queue leaves now-playing")
        f.player.release()
    }

    @Test
    fun `a long queue is refilled before the detached player runs out of window`() = runBlocking {
        val f = Fixture(this)
        val songs = (1..Player.WINDOW_DEPTH + 10).map { track("a$it") }
        f.player.playFrom(ListSource("A", songs), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        assertEquals(Player.WINDOW_DEPTH, f.controller.windows.last().size, "the window is bounded")

        repeat(Player.WINDOW_DEPTH - Player.REFILL_THRESHOLD) { f.controller.completeCurrent() }

        awaitUntil("refilled") { f.controller.windows.size == 2 }
        assertEquals(
            "a${Player.WINDOW_DEPTH - Player.REFILL_THRESHOLD + 1}",
            f.controller.nowPlayingId(),
            "the refilled window must open on the track that is playing",
        )
        f.player.release()
    }

    @Test
    fun `seeking moves within the current track without re-pointing the window`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.player.seekTo(42_000)
        awaitUntil("seek reached the player") { f.player.state.value.positionMs == 42_000 }

        assertEquals(listOf(42_000), f.controller.seeks)
        assertEquals(1, f.controller.windows.size, "a seek must never restart the window")
        assertEquals("a1", f.controller.nowPlayingId())
        f.player.release()
    }

    @Test
    fun `a seek on a stream with no duration is reported and fetches the track`() = runBlocking {
        val f = Fixture(this)
        f.controller.durationOnPlay = 0 // the server sent the stream without its length
        f.player.playFrom(ListSource("A", listOf(timed("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        val refused = async(start = CoroutineStart.UNDISPATCHED) { f.player.seekUnavailable.first() }

        f.player.skipForward()

        withTimeout(2_000) { refused.await() }
        awaitUntil("the track's file is fetched") { "a1" in f.cache.prefetchRequests }
        assertEquals(emptyList(), f.controller.seeks, "the player would drop it without a word")
        assertEquals(1, f.controller.windows.size)
        f.player.release()
    }

    @Test
    fun `a seek on a stream with no duration restarts the track from its file at that position`() = runBlocking {
        val f = Fixture(this)
        f.controller.durationOnPlay = 0
        f.player.playFrom(ListSource("A", listOf(timed("a1"), timed("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.player.seekTo(60_000) // refused; the file arrives
        awaitUntil("the track's file is fetched") { "a1" in f.cache.prefetchRequests }

        f.player.seekTo(60_000)

        awaitUntil("restarted from the file") { f.controller.windows.size == 2 }
        assertEquals(AudioSource.Local("/cache/a1.mp3"), f.controller.nowPlaying?.source)
        assertEquals(60_000, f.player.state.value.positionMs)
        assertEquals(listOf("a1", "a2"), f.controller.windowIds(), "the queue is unchanged")
        f.player.release()
    }

    @Test
    fun `skip forward and back nudge the position by fifteen seconds`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.setPosition(30_000)

        f.player.skipForward()
        awaitUntil("forward") { f.player.state.value.positionMs == 45_000 }
        f.player.skipBack()
        awaitUntil("back") { f.player.state.value.positionMs == 30_000 }

        assertEquals(listOf(45_000, 30_000), f.controller.seeks)
        assertEquals(1, f.controller.windows.size, "nudging must never restart the window")
        f.player.release()
    }

    @Test
    fun `nudges clamp to the track bounds`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0) // fake duration: 100s
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.controller.setPosition(5_000)
        f.player.skipBack()
        awaitUntil("clamped at start") { f.controller.seeks == listOf(0) }

        f.controller.setPosition(95_000)
        f.player.skipForward()
        awaitUntil("clamped at end") { f.controller.seeks == listOf(0, 100_000) }
        f.player.release()
    }

    @Test
    fun `play on a failed track retries it rather than skipping`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        f.controller.fail(PlaybackErrorKind.SOURCE) // the stream URL did not answer
        awaitUntil("error surfaced") { f.player.state.value.error?.kind == PlaybackErrorKind.SOURCE }
        f.player.togglePlayPause()

        awaitUntil("retried") { f.controller.windows.size == 2 }
        assertEquals("a1", f.controller.nowPlayingId(), "the failed track is retried, not skipped")
        assertEquals(PlaybackStatus.PLAYING, f.player.state.value.status)
        f.player.release()
    }

    @Test
    fun `a stream address that cannot be made fails the track, and play retries it`() = runBlocking {
        val f = Fixture(this)
        var signedIn = false
        val player = Player(f.cache, f.controller, this) {
            if (signedIn) AudioSource.Remote("https://s.test/stream?id=$it") else throw IllegalStateException("sign-in failed")
        }

        player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("error surfaced") { player.state.value.error?.kind == PlaybackErrorKind.SOURCE }

        assertEquals(PlaybackStatus.ERROR, player.state.value.status)
        assertEquals("a1", player.current.value?.id, "the track that failed stays current")
        assertTrue(f.controller.windows.isEmpty(), "nothing was handed to the player")

        signedIn = true
        player.togglePlayPause()
        awaitUntil("retried") { f.controller.windows.size == 1 }
        awaitUntil("error gone") { player.state.value.status == PlaybackStatus.PLAYING }
        assertEquals("a1", f.controller.nowPlayingId())
        assertEquals(null, player.state.value.error)
        player.release()
        f.player.release()
    }

    @Test
    fun `a skip to a track whose stream address cannot be made silences the old track`() = runBlocking {
        val f = Fixture(this)
        var signedIn = true
        val player = Player(f.cache, f.controller, this) {
            if (signedIn) AudioSource.Remote("https://s.test/stream?id=$it") else throw IllegalStateException("sign-in failed")
        }
        player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        signedIn = false
        player.skipNext()
        awaitUntil("error surfaced") { player.state.value.status == PlaybackStatus.ERROR }

        assertEquals("a2", player.current.value?.id)
        assertTrue(f.controller.cleared, "a1 must not keep playing under a2's name")
        player.release()
        f.player.release()
    }

    @Test
    fun `a queue edit whose stream addresses cannot be made leaves the current track playing`() = runBlocking {
        val f = Fixture(this)
        var signedIn = true
        val player = Player(f.cache, f.controller, this) {
            if (signedIn) AudioSource.Remote("https://s.test/stream?id=$it") else throw IllegalStateException("sign-in failed")
        }
        player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        signedIn = false
        player.addToQueue(track("x"))
        awaitUntil("queued") { player.upcomingIds() == listOf("x", "a2") }
        delay(50)

        assertEquals(PlaybackStatus.PLAYING, player.state.value.status)
        assertEquals("a1", f.controller.nowPlayingId())
        assertFalse(f.controller.cleared)
        player.release()
        f.player.release()
    }

    @Test
    fun `an external previous walks the queue back without re-pointing the window`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("advanced") { f.player.current.value?.id == "a2" }

        f.controller.retreat() // the car's ◀◀ — media3 already moved back to a1

        awaitUntil("followed back") { f.player.current.value?.id == "a1" }
        assertEquals(1, f.controller.windows.size, "the session already moved; re-pushing would restart a1")
        awaitUntil("up next is a2 again") { f.player.upcomingIds().take(2) == listOf("a2", "a3") }
        f.player.release()
    }

    @Test
    fun `a head unit's commands on the first track never restart it from the tool`() = runBlocking {
        val f = Fixture(this)
        val hold = CompletableDeferred<Unit>().also { f.cache.hold = it }
        f.player.playFrom(ListSource("A", listOf(timed("a1"), timed("a2"), timed("a3"))), 0)
        awaitUntil("a1 current") { f.player.current.value?.id == "a1" }
        f.controller.setPosition(700)
        f.controller.retreat()
        hold.complete(Unit)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }

        repeat(3) { // play, then previous: with no History behind a1 the session seeks to 0:00
            f.controller.buffer()
            f.controller.playing()
            f.controller.setPosition(3_000)
            awaitUntil("a1's own time") { f.player.state.value.positionMs == 3_000 }
            f.controller.retreat()
            f.controller.setPosition(0)
            awaitUntil("restarted by the car") { f.player.state.value.positionMs == 0 }
        }
        f.controller.setPosition(42_000)
        awaitUntil("plays on") { f.player.state.value.positionMs == 42_000 }

        assertEquals(1, f.controller.windows.size, "no outside command re-points the window")
        assertEquals(emptyList(), f.controller.seeks, "the tool adds no seek of its own")
        assertEquals("a1", f.player.current.value?.id)
        assertEquals(listOf("a2", "a3"), f.player.upcomingIds())
        f.player.release()
    }

    @Test
    fun `an external previous still steps back after an on-screen skip`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.player.skipNext() // re-points the session at a2
        awaitUntil("skipped") { f.controller.nowPlayingId() == "a2" }

        f.controller.retreat()

        awaitUntil("followed back") { f.player.current.value?.id == "a1" }
        assertEquals("a1", f.controller.nowPlayingId())
        f.player.release()
    }

    @Test
    fun `after an external previous the on-screen previous never jumps forward`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"), track("a3"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        f.controller.completeCurrent()
        awaitUntil("on a3") { f.player.current.value?.id == "a3" }
        f.controller.retreat()
        awaitUntil("on a2") { f.player.current.value?.id == "a2" }

        f.player.skipPrevious()

        awaitUntil("history is a1") { f.controller.nowPlayingId() == "a1" }
        assertEquals("a1", f.player.current.value?.id)
        f.player.release()
    }

    @Test
    fun `after an external previous a natural completion records history once`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"), track("a2"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.completeCurrent()
        awaitUntil("on a2") { f.player.current.value?.id == "a2" }
        f.controller.retreat()
        awaitUntil("back on a1") { f.player.current.value?.id == "a1" }

        f.controller.completeCurrent() // a1 plays out again
        awaitUntil("forward to a2") { f.player.current.value?.id == "a2" }
        f.player.skipPrevious()
        awaitUntil("back to a1") { f.player.current.value?.id == "a1" }
        f.player.skipPrevious()
        delay(100)

        assertEquals("a1", f.player.current.value?.id, "a1 was in history once; a second previous restarts it, not an older copy")
        f.player.release()
    }

    @Test
    fun `the play-pause button pauses even while buffering`() = runBlocking {
        val f = Fixture(this)
        f.player.playFrom(ListSource("A", listOf(track("a1"))), 0)
        awaitUntil("first play") { f.controller.windows.isNotEmpty() }
        f.controller.buffer()

        f.player.togglePlayPause()

        awaitUntil("paused") { f.player.state.value.status == PlaybackStatus.PAUSED }
        f.player.release()
    }

    @Test
    fun `the restart-or-step-back rule is position based`() {
        assertTrue(previousRestarts(positionMs = Player.RESTART_THRESHOLD_MS))
        assertTrue(previousRestarts(positionMs = 90_000))
        assertFalse(previousRestarts(positionMs = Player.RESTART_THRESHOLD_MS - 1))
        assertFalse(previousRestarts(positionMs = 0))
    }

    @Test
    fun `the library duration shows until the stream reports its own`() = runBlocking {
        val f = Fixture(this)
        f.controller.durationOnPlay = 0 // cold start on a stream: media3 has not prepared yet
        f.player.addToQueue(track("a1").copy(durationSec = 214))
        awaitUntil("queued") { f.player.upcomingIds() == listOf("a1") }

        f.player.playNextInQueue()
        awaitUntil("playing") { f.player.state.value.status == PlaybackStatus.PLAYING }

        assertEquals(214_000, f.player.state.value.durationMs, "the length is known from the library already")
        f.player.release()
    }

    @Test
    fun `the resolved duration wins once the stream reports it`() {
        assertEquals(214_000, displayDurationMs(resolvedMs = 0, track = track("a1").copy(durationSec = 214)))
        assertEquals(213_870, displayDurationMs(resolvedMs = 213_870, track = track("a1").copy(durationSec = 214)))
        assertEquals(0, displayDurationMs(resolvedMs = 0, track = track("a1")))
        assertEquals(0, displayDurationMs(resolvedMs = 0, track = null))
    }
}
