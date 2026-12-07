package com.thelightphone.music.playback

import com.thelightphone.music.model.Track
import com.thelightphone.music.queue.Queue
import com.thelightphone.music.queue.RepeatMode
import com.thelightphone.music.queue.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the [Player] needs from the Rolling cache (CONTEXT.md). */
interface RollingCache {
    /** Absolute path of the cached file for [trackId], or null if it is not cached. */
    suspend fun localPath(trackId: String): String?

    /** Mark [trackId] as most recently used. */
    suspend fun touch(trackId: String)

    /** Keep [tracks] ready: download any that are not cached yet. */
    suspend fun prefetch(tracks: List<Track>)
}

/**
 * The single owner of playback state. It drives the [Queue] (every queue call is confined to
 * [scope] — the queue itself is not thread-safe), resolves each track to a cached file or a remote
 * Stream URL via [RollingCache] and the music server, and hands the [PlaybackController] seam a
 * *window* of tracks — the current one plus what follows it — so playback survives the tool screen being
 * gone (ADR-0003). The player then walks that window on its own and the queue cursor follows via
 * [PlaybackController.onIndexChanged]; the tool is a bookkeeper for playback, no longer its heartbeat.
 *
 * It also keeps the rolling prefetch window full — re-aimed after every queue edit, so it never
 * downloads a track that was just removed. The UI never touches the queue directly: it renders
 * [current], [state], [upcoming] and [repeatMode], and calls the methods here.
 */
class Player(
    private val cache: RollingCache,
    private val controller: PlaybackController,
    private val scope: CoroutineScope,
    private val prefetchDepth: () -> Int = { DEFAULT_PREFETCH_DEPTH }, // supplier: Settings-tunable live
    private val resolveRemote: suspend (trackId: String) -> AudioSource.Remote,
) {
    private val _repeat = MutableStateFlow(RepeatMode.OFF)
    val repeatMode: StateFlow<RepeatMode> = _repeat

    // The queue reads repeat live from us — one copy of the mode, nothing to hand-sync.
    private val queue = Queue(repeat = { _repeat.value })

    val current: StateFlow<Track?> = queue.current

    /**
     * The track a button is moving playback away from, from the tap until the seam has been handed
     * the new window. The seam's reports carry no track, and until then they are still this one's:
     * its index and window-end reports are for the window being replaced, and are ignored.
     */
    private val leaving = MutableStateFlow<Track?>(null)

    /**
     * The window being resolved for the seam, or null when the seam holds the one it should. Only
     * the newest is handed over: one replaced while it resolved is for a track no longer current.
     */
    private var pendingWindow: List<Track>? = null

    /** The same for the entries [syncUpcoming] is resolving: only the newest is handed over. */
    private var pendingUpcoming: List<Track>? = null

    /**
     * Why the last window could not be resolved for the seam, until one is handed over. The seam
     * was never asked to play it, so it has no error of its own to report.
     */
    private val resolveFailure = MutableStateFlow<PlaybackError?>(null)

    /**
     * Long-lived collectors of this Player's own. A child of [scope] so they stop with it, but
     * cancelled by [release] on their own: an eager `stateIn` would otherwise keep the caller's
     * scope alive forever (a test's `runBlocking` never returns).
     */
    private val ownScope = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))

    /**
     * Playback state as the UI and the nudges see it: the seam's state, with the library's track
     * length standing in for the duration until the stream has prepared and reports its own
     * (now-playing-duration-delay #01). A cold start on a stream otherwise shows 0:00 / 0:00.
     */
    val state: StateFlow<PlaybackState> = combine(controller.state, queue.current, leaving, resolveFailure, ::displayState)
        .stateIn(ownScope, SharingStarted.Eagerly, controller.state.value)

    /**
     * The same merged state, read synchronously from the seam. Decisions made in response to a
     * button (previous, nudges, play/pause) use this rather than [state], which is one dispatch
     * behind the seam by construction.
     */
    private fun snapshot(): PlaybackState =
        displayState(controller.state.value, queue.current.value, leaving.value, resolveFailure.value)

    /** The queue page's window, re-emitted after every queue mutation — no manual invalidation. */
    private val _upcoming = MutableStateFlow<List<Queue.UpcomingItem>>(emptyList())
    val upcoming: StateFlow<List<Queue.UpcomingItem>> = _upcoming

    private var prefetchJob: Job? = null

    /** Where the player is inside the window we pushed, and how big that window was. */
    private var windowIndex = 0
    private var windowSize = 0

    /**
     * A queue edit landed after the window was pushed and [syncUpcoming] has not handed it over.
     * Re-pointing playback mid-song would restart it, so the edited window is pushed at the next
     * track boundary instead.
     */
    private var windowStale = false

    init {
        controller.onIndexChanged = { index -> scope.launch { if (leaving.value == null) followIndex(index) } }
        controller.onWindowEnd = { scope.launch { if (leaving.value == null) finishQueue() } }
    }

    /** Begin playing [source] at [index]; the rest of the source becomes the up-next queue. */
    fun playFrom(source: Source, index: Int) = repoint {
        queue.start(source, index)
        pushWindow()
    }

    /**
     * Runs a button's [move] of the queue cursor and its hand-over to the seam, with [leaving] set
     * until the seam has the window. A re-point already in flight keeps its [leaving], and one
     * overtaken by a newer re-point leaves it set: the seam still reports that track.
     */
    private fun repoint(move: suspend () -> Unit) {
        scope.launch {
            if (leaving.value == null) leaving.value = queue.current.value
            try {
                move()
            } finally {
                if (pendingWindow == null) leaving.value = null
            }
        }
    }

    /**
     * Play/pause, and on a failed track **retry**: the window is re-pushed from the current cursor,
     * which also re-resolves every entry — a track whose download finished since now plays from
     * the cache. Nothing skips on its own (unplayable content would loop); next is a button away.
     */
    fun togglePlayPause() {
        when (snapshot().status) {
            PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING -> controller.pause()
            PlaybackStatus.PAUSED, PlaybackStatus.STOPPED -> controller.resume()
            PlaybackStatus.ERROR -> if (queue.current.value != null) scope.launch { pushWindow() }
            else -> Unit
        }
    }

    private val _seekUnavailable = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits once per seek that could not be honoured. */
    val seekUnavailable: SharedFlow<Unit> = _seekUnavailable

    private var seekFetch: Job? = null

    /**
     * Scrub within the current track; a no-op with nothing playing.
     *
     * A stream sent without its length never resolves a duration, and the SDK player drops every
     * seek on it. Such a track restarts at [positionMs] from its cache file. Without a file, the
     * seek is reported on [seekUnavailable] and the file is fetched, so a later seek works.
     * shortcut: the restart also resumes a paused track; give the seam a paused start if that matters.
     */
    fun seekTo(positionMs: Int) {
        val track = queue.current.value ?: return
        val seam = controller.state.value
        if (seam.durationMs > 0 || seam.status !in SEEK_NEEDS_DURATION) {
            controller.seekTo(positionMs)
            return
        }
        scope.launch {
            if (queue.current.value != track) return@launch
            if (cache.localPath(track.id) != null) {
                pushWindow(queue.playbackWindow(WINDOW_DEPTH), positionMs)
            } else {
                _seekUnavailable.tryEmit(Unit)
                if (seekFetch?.isActive != true) seekFetch = launch { cache.prefetch(listOf(track)) }
            }
        }
    }

    /** The 15-second nudges. Clamped here, from the state the UI already shows, so the seam stays one `seekTo`. */
    fun skipForward() = nudge(NUDGE_MS)
    fun skipBack() = nudge(-NUDGE_MS)

    private fun nudge(deltaMs: Int) {
        val s = snapshot()
        seekTo(nudgedPosition(s.positionMs, s.durationMs, deltaMs))
    }

    /** The next button: always advances — Repeat ONE only bites on natural completion. */
    fun skipNext() = repoint {
        if (queue.next(userSkip = true) != null) pushWindow() else finishQueue()
    }

    /**
     * The player moved inside the window by itself. Forward: it finished `windowIndex` and moved on
     * — one natural completion per step, so the queue records exactly what played (History, Repeat
     * ONE) even while the tool screen was gone. Backward: a car / headset / LightOS "previous" —
     * History is walked back the same number of steps, so the cursor, History and the UI agree
     * with the session, and what is ahead is replaced in place: Play Next items follow the current
     * track. Neither direction re-points playback (the session already moved); only a
     * stale or nearly-exhausted window is refilled, at the boundary, where the track that just
     * started restarts at zero, which is where it already is.
     */
    private suspend fun followIndex(index: Int) {
        if (index < windowIndex) {
            repeat(windowIndex - index) { queue.previous() }
            windowIndex = index
            refreshUpcoming()
            refreshPrefetch()
            syncUpcoming()
            return
        }
        repeat(index - windowIndex) { queue.next(userSkip = false) }
        windowIndex = index
        queue.current.value?.let { cache.touch(it.id) }
        val remaining = windowSize - index // entries the player still holds, current included
        if (windowStale || remaining <= REFILL_THRESHOLD) {
            val window = queue.playbackWindow(WINDOW_DEPTH)
            // Re-point only when it changes what will play: a short queue running out is the
            // player correctly reaching its end, not a window that needs refilling.
            if (windowStale || window.size > remaining) {
                pushWindow(window)
                return
            }
        }
        refreshUpcoming()
        refreshPrefetch()
    }

    /** The queue ran out: the last song completed, so it belongs in History, not back in the queue. */
    private suspend fun finishQueue() {
        queue.finish()
        pendingWindow = null
        pendingUpcoming = null
        controller.clear()
        windowSize = 0
        refreshUpcoming()
    }

    /**
     * User stop: the track parks at 0:00 and the speaker is released, but it stays *current* — the
     * now-playing surfaces keep showing it (grayed) and play restarts it from the top. The queue
     * and the loaded window are untouched; only the prefetch pauses, since nothing is advancing.
     */
    fun stop() {
        prefetchJob?.cancel()
        controller.stop()
    }

    /** Start the front of the queue when nothing is playing (the queue page's play button). */
    fun playNextInQueue() = repoint {
        if (queue.next(userSkip = true) != null) pushWindow()
    }

    /**
     * iPod-style previous: deep into a track it restarts the track (a seek — nothing is re-pushed,
     * History and the queue are untouched); pressed again within [RESTART_THRESHOLD_MS] of the
     * start it steps back through History. The queue is a temporary playlist: navigation never
     * loses your place or drops songs (only ✕ removes).
     */
    fun skipPrevious() {
        if (previousRestarts(snapshot().positionMs)) {
            seekTo(0)
            return
        }
        repoint {
            queue.previous()
            pushWindow()
        }
    }

    /**
     * "Add to queue" == play immediately after the current track (CONTEXT.md: Play Next).
     * Never starts playback by itself — with nothing playing, the queue page offers a play
     * button on the first queued item instead.
     */
    fun addToQueue(track: Track) = editQueue { queue.addPlayNext(track) }

    // Queue-page edits. Each runs on our scope, then re-emits [upcoming] and re-aims the prefetch.
    fun removeUpcoming(index: Int) = editQueue { queue.removeUpcoming(index) }
    fun promoteToNext(index: Int) = editQueue { queue.promoteToNext(index) }
    fun moveUpcoming(from: Int, to: Int) = editQueue { queue.moveUpcoming(from, to) }

    /** Steps repeat in the iPod's order: off, one, all, off. */
    fun cycleRepeat() {
        _repeat.value = when (_repeat.value) {
            RepeatMode.OFF -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.OFF
        }
        windowStale = true // the pushed window was built under the old mode
        scope.launch { syncUpcoming() }
    }

    fun release() {
        prefetchJob?.cancel()
        seekFetch?.cancel()
        ownScope.cancel()
        controller.release()
    }

    private fun editQueue(edit: suspend () -> Unit) {
        scope.launch {
            edit()
            windowStale = true
            refreshUpcoming()
            refreshPrefetch()
            syncUpcoming()
        }
    }

    /**
     * Brings the entries after the current one in line with the Queue, in place: the current track
     * keeps playing. Abandoned when playback moved or was re-pointed while the entries resolved;
     * [windowStale] or the re-point's own window then carries the edit.
     */
    private suspend fun syncUpcoming() {
        if (windowSize == 0) return
        val upcoming = queue.playbackWindow(WINDOW_DEPTH).drop(1)
        val index = windowIndex
        pendingUpcoming = upcoming
        val playable = resolveAll(upcoming).getOrNull()
        if (pendingUpcoming !== upcoming) return
        pendingUpcoming = null
        if (playable == null) return // still stale, so the next track boundary resolves it again
        if (leaving.value != null || pendingWindow != null || windowIndex != index) return
        controller.replaceUpcoming(index, playable)
        windowSize = index + 1 + upcoming.size
        windowStale = false
    }

    /**
     * Hand the player the current track plus what follows it, and start there. Called whenever
     * playback is (re-)pointed — a new source, a skip, or a refill at a track boundary.
     */
    private suspend fun pushWindow() = pushWindow(queue.playbackWindow(WINDOW_DEPTH))

    private suspend fun pushWindow(tracks: List<Track>, startPositionMs: Int = 0) {
        if (tracks.isEmpty()) return
        // History rides along behind the start entry, so a car or headset "previous" can step back.
        val behind = queue.recentHistory(HISTORY_DEPTH)
        val window = behind + tracks
        pendingWindow = window
        pendingUpcoming = null
        windowStale = false // before resolving, so an edit made meanwhile stays marked
        try {
            val playable = resolveAll(window).getOrElse { failure ->
                if (pendingWindow === window) failResolve(failure)
                return
            }
            if (pendingWindow !== window) return
            resolveFailure.value = null
            controller.play(playable, startIndex = behind.size, startPositionMs = startPositionMs)
        } finally {
            if (pendingWindow === window) pendingWindow = null
        }
        leaving.value = null
        windowIndex = behind.size
        windowSize = behind.size + tracks.size
        cache.touch(tracks.first().id)
        refreshUpcoming()
        refreshPrefetch()
        if (windowStale) syncUpcoming()
    }

    /**
     * The seam's entries for [tracks], or the reason one could not be resolved: making a Stream
     * URL can need a sign-in over the network.
     */
    private suspend fun resolveAll(tracks: List<Track>): Result<List<PlayableTrack>> = try {
        Result.success(tracks.map { playable(it) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Ends the play attempt in the error state: whatever the seam still holds is not this window. */
    private fun failResolve(failure: Throwable) {
        controller.clear()
        windowSize = 0
        resolveFailure.value = PlaybackError(PlaybackErrorKind.SOURCE, failure.toString())
    }

    private suspend fun playable(track: Track) =
        PlayableTrack(track.id, resolve(track), track.title, track.artist, track.album, track.durationMs())

    private suspend fun resolve(track: Track): AudioSource {
        val local = cache.localPath(track.id)
        return if (local != null) AudioSource.Local(local) else resolveRemote(track.id)
    }

    private suspend fun refreshUpcoming() {
        _upcoming.value = queue.upcomingItems(UPCOMING_WINDOW)
    }

    /** (Re)start the rolling prefetch against the current window — only while something plays. */
    private fun refreshPrefetch() {
        if (queue.current.value == null) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch { cache.prefetch(queue.upcoming(prefetchDepth())) }
    }

    companion object {
        const val DEFAULT_PREFETCH_DEPTH = 15
        const val UPCOMING_WINDOW = 50

        /** How many History tracks each pushed window carries behind its start entry. */
        const val HISTORY_DEPTH = 5

        /**
         * How many tracks the player is handed at once. Deep enough that a refill is rare (each one
         * restarts the track at the boundary it lands on), shallow enough that a queue edit reaches
         * the player without materializing a whole lazy [Source].
         */
        const val WINDOW_DEPTH = 50

        /** Refill once this few entries are left, so the player never runs the window dry. */
        const val REFILL_THRESHOLD = 10

        /** How far the skip-back / skip-forward buttons move, matching the SDK player's own nudge. */
        const val NUDGE_MS = 15_000

        /** Previous restarts the track at or past this position; before it, it steps back. */
        const val RESTART_THRESHOLD_MS = 1_500

        /** The states in which a seek moves loaded audio, and so needs a resolved duration. */
        private val SEEK_NEEDS_DURATION = setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING, PlaybackStatus.PAUSED)
    }
}

/** The previous button's rule, on playback position (so Previous right after a seek to 0:00 steps back). */
internal fun previousRestarts(positionMs: Int): Boolean = positionMs >= Player.RESTART_THRESHOLD_MS

/** Where a nudge lands: clamped to the track, and to zero while the duration is still unknown. */
internal fun nudgedPosition(positionMs: Int, durationMs: Int, deltaMs: Int): Int =
    (positionMs + deltaMs).coerceIn(0, durationMs.coerceAtLeast(0))

/** The library's duration, in the milliseconds the platform's now-playing surfaces expect. */
private fun Track.durationMs(): Long? = durationSec?.let { it * 1000L }

/**
 * What the UI shows for [track]: the seam's [reported] state. Once the cursor has left [leaving],
 * the reported time is still that track's, so [track] shows 0:00 of its library length instead.
 * A [failure] to resolve [track] for the seam shows as the error the seam never got to report.
 * shortcut: the same track twice in a row is not told apart, so the second copy shows the first
 * one's time until the seam reports; give queue entries an identity if that matters.
 */
internal fun displayState(
    reported: PlaybackState,
    track: Track?,
    leaving: Track?,
    failure: PlaybackError? = null,
): PlaybackState {
    val stale = leaving != null && track != leaving
    val error = failure.takeIf { track != null }
    return reported.copy(
        status = if (error != null) PlaybackStatus.ERROR else reported.status,
        error = error ?: reported.error,
        positionMs = if (stale) 0 else reported.positionMs,
        durationMs = displayDurationMs(if (stale) 0 else reported.durationMs, track),
    )
}

/** The resolved stream duration when known (it is exact), else the library's rounded one, else 0. */
internal fun displayDurationMs(resolvedMs: Int, track: Track?): Int =
    if (resolvedMs > 0) resolvedMs else track?.durationSec?.times(1000) ?: 0
