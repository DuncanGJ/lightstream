package com.thelightphone.music.playback

import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioError
import com.thelightphone.sdk.audio.LightAudioErrorKind
import com.thelightphone.sdk.audio.LightAudioItem
import com.thelightphone.sdk.audio.LightAudioPlayback
import com.thelightphone.sdk.audio.LightAudioPlayer
import com.thelightphone.sdk.audio.LightAudioPlayerAvailability
import com.thelightphone.sdk.audio.LightAudioSource
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightMediaCache
import com.thelightphone.sdk.audio.LightMediaMetadata
import com.thelightphone.sdk.audio.LightPlayerSpec
import com.thelightphone.sdk.audio.NO_MEDIA_ITEM
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** The queue index the SDK player reports when it holds nothing. */
const val NO_QUEUE_ITEM = NO_MEDIA_ITEM

/**
 * The playback seam over the SDK's **detached** player (ADR-0003): music runs in a media session
 * owned by the SDK's audio service, so it keeps playing after the tool screen — and the tool's own
 * UI — is gone, and reaches the platform's transport surfaces (Bluetooth, headset, LightOS
 * now-playing) for free.
 *
 * The window pushed by [Player] becomes the session's media queue, which the service walks on its
 * own. This adapter only mirrors what the player reports back: five SDK flows reduced into one
 * [PlaybackState], plus the two events [Player] needs to keep its queue cursor in step with the session.
 *
 * Requires `capabilities = ["detached-audio"]` in `lighttool.toml`; constructing it without that
 * throws `LightAudioPlayerException`. Construct on the main thread.
 */
class LightAudioPlaybackController(
    audio: LightAudio,
    private val scope: CoroutineScope,
) : PlaybackController {

    private val player: LightAudioPlayer = audio.newPlayer(
        LightPlayerSpec(
            usage = LightAudioUsage.Music,
            playback = LightAudioPlayback.Detached,
            cache = LightMediaCache(STREAM_CACHE_NAME, STREAM_CACHE_BYTES),
        ),
    )

    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    override var onIndexChanged: ((Int) -> Unit)? = null
    override var onWindowEnd: (() -> Unit)? = null

    private var windowSize = 0
    private var lastIndex = NO_QUEUE_ITEM

    /** True from [play] until the session reports the new window's start entry. */
    private var awaitingStart = false

    /**
     * The window, start index and start position from [play], until the session has been given them. Until then
     * the SDK flows describe the entry being replaced, and [awaitingStart] cannot tell: the new
     * start index is often the old index. The SDK updates its flows inside `setMediaQueue`, so
     * they hold the new entry as soon as that call returns. Only the newest is sent, with any
     * [replaceUpcoming] made while it waited.
     */
    private var handover: Triple<List<PlayableTrack>, Int, Int>? = null
    private var endReported = false

    /** What playback is meant to be doing; see [TransportIntent]. */
    private var intent = TransportIntent.PAUSE

    /**
     * Not-playing while meant to play is a buffering gap — unless it lasts longer than
     * [STALL_GRACE_MS], which is how an external pause (car, headset) shows up, since the SDK
     * exposes no play-when-ready. After the grace the state flips to PAUSED; a resume clears it.
     */
    private var stalled = false
    private var stallJob: Job? = null
    private var lastSnapshot: Snapshot? = null
    private var lastAvailability = LightAudioPlayerAvailability.Initializing

    /** One snapshot of the SDK player's independently-emitted state. */
    private data class Snapshot(
        val isPlaying: Boolean,
        val index: Int,
        val positionMs: Long,
        val durationMs: Long,
        val error: LightAudioError?,
    )

    private val mirror: Job = scope.launch {
        val snapshots = combine(
            player.isPlaying,
            player.currentMediaItemIndex,
            player.positionMs,
            player.durationMs,
            player.error,
        ) { isPlaying, index, positionMs, durationMs, error ->
            Snapshot(isPlaying, index, positionMs, durationMs, error)
        }
        combine(snapshots, player.availability, ::Pair).collect { (snapshot, availability) ->
            lastSnapshot = snapshot
            lastAvailability = availability
            if (snapshot.isPlaying) {
                // Observed playback is play intent, whoever asked for it (car, headset, LightOS).
                intent = TransportIntent.PLAY
                clearStall()
            } else if (intent == TransportIntent.PLAY && stallJob == null) {
                stallJob = scope.launch {
                    delay(STALL_GRACE_MS)
                    stalled = true
                    reduce()
                }
            }
            reduce()
            followIndex(snapshot.index)
            if (_state.value.status == PlaybackStatus.ENDED && !endReported) {
                endReported = true
                onWindowEnd?.invoke()
            }
        }
    }

    private fun reduce() {
        val snapshot = lastSnapshot ?: return
        _state.value = playbackStateOf(
            isPlaying = snapshot.isPlaying,
            index = snapshot.index,
            positionMs = if (handover != null) 0 else snapshot.positionMs,
            durationMs = if (handover != null) 0 else snapshot.durationMs,
            error = snapshot.error,
            availability = lastAvailability,
            windowSize = windowSize,
            intent = intent,
            stalled = stalled,
        )
    }

    private fun clearStall() {
        stallJob?.cancel()
        stallJob = null
        stalled = false
    }

    private fun setIntent(value: TransportIntent) {
        intent = value
        clearStall()
        reduce()
    }

    /**
     * The session moved through its queue on its own: a natural completion, or a transport command
     * from outside the tool (car, headset, LightOS) in either direction. Every step is forwarded;
     * the Player keeps the queue cursor and History in step with what is actually playing.
     */
    private fun followIndex(index: Int) {
        if (awaitingStart) {
            // Still the old window's index: following it would walk the queue to the wrong track.
            if (index != lastIndex) return
            awaitingStart = false
        }
        if (index == lastIndex) return
        val wasLive = lastIndex != NO_QUEUE_ITEM
        lastIndex = index
        if (wasLive) onIndexChanged?.invoke(index)
    }

    override fun play(window: List<PlayableTrack>, startIndex: Int, startPositionMs: Int) {
        windowSize = window.size
        endReported = false
        lastIndex = startIndex
        awaitingStart = true
        handover = Triple(window, startIndex, startPositionMs)
        setIntent(TransportIntent.PLAY)
        scope.launch {
            if (!player.awaitReady()) return@launch
            val (newest, start, positionMs) = handover ?: return@launch
            player.setMediaQueue(newest.map(PlayableTrack::toLightAudioItem), start, positionMs.toLong())
            handover = null
            player.play()
        }
    }

    /** The SDK stops the range at the end of its queue, and leaves an item outside it playing. */
    override fun replaceUpcoming(index: Int, tracks: List<PlayableTrack>) {
        windowSize = index + 1 + tracks.size
        val waiting = handover
        if (waiting != null) {
            handover = waiting.copy(first = waiting.first.take(index + 1) + tracks)
            return
        }
        ifLive { it.replaceMediaItems(index + 1, Int.MAX_VALUE, tracks.map(PlayableTrack::toLightAudioItem)) }
    }

    override fun pause() {
        setIntent(TransportIntent.PAUSE)
        ifLive { it.pause() }
    }

    override fun resume() {
        setIntent(TransportIntent.PLAY)
        ifLive { it.play() }
    }

    override fun seekTo(positionMs: Int) = ifLive { it.seekTo(positionMs.toLong()) }

    /** The SDK's stop keeps the queue, seeks to zero and drops audio focus — exactly the parked state. */
    override fun stop() {
        setIntent(TransportIntent.STOP)
        ifLive { it.stop() }
    }

    override fun clear() {
        windowSize = 0
        lastIndex = NO_QUEUE_ITEM
        awaitingStart = false
        setIntent(TransportIntent.PAUSE)
        ifLive {
            it.stop()
            it.setMediaQueue(emptyList())
        }
    }

    /**
     * The SDK throws on any command after the handle is released (which it does itself if the
     * detached controller never connects). The state already says UNAVAILABLE; a button press
     * must not also crash the tool.
     */
    private inline fun ifLive(command: (LightAudioPlayer) -> Unit) {
        if (player.availability.value != LightAudioPlayerAvailability.Released) command(player)
    }

    /**
     * Ends this session's playback. Releasing a detached handle on its own would leave music
     * playing with nothing to control it — the tool only releases when its whole [Session] is torn
     * down (a credentials change), and that music belongs to the server we just left.
     */
    override fun release() {
        clear()
        clearStall()
        mirror.cancel()
        player.release()
    }
}

/**
 * Reduce the SDK player's six state flows into the tool's one [PlaybackState].
 *
 * A released or refused handle wins over everything: the SDK refuses (and then releases) the
 * player itself when the detached controller fails to connect, and from then on nothing can play,
 * so reporting IDLE — or BUFFERING, while a handed-over window waits forever — would invite a
 * `play()` that is never honoured.
 * The SDK reports no explicit end-of-queue, so the end of the window is inferred: the last entry,
 * not playing, parked at its own duration — and that wins over buffering so the queue finishes.
 * Otherwise not-playing while [intent] is PLAY is BUFFERING (the handover gap, every track
 * boundary, a network stall) until it has [stalled] past the grace, which is the only way an
 * external pause shows up.
 */
internal fun playbackStateOf(
    isPlaying: Boolean,
    index: Int,
    positionMs: Long,
    durationMs: Long,
    error: LightAudioError?,
    availability: LightAudioPlayerAvailability,
    windowSize: Int,
    intent: TransportIntent,
    stalled: Boolean,
): PlaybackState {
    when (availability) {
        LightAudioPlayerAvailability.Released -> return unavailable("PLAYER_RELEASED")
        LightAudioPlayerAvailability.Refused -> return unavailable("PLAYER_REFUSED")
        LightAudioPlayerAvailability.Initializing, LightAudioPlayerAvailability.Ready -> Unit
    }
    val status = when {
        error != null -> PlaybackStatus.ERROR
        index == NO_QUEUE_ITEM -> PlaybackStatus.IDLE
        isPlaying -> PlaybackStatus.PLAYING
        atEndOfWindow(index, windowSize, positionMs, durationMs) -> PlaybackStatus.ENDED
        intent == TransportIntent.STOP -> PlaybackStatus.STOPPED
        intent == TransportIntent.PLAY && !stalled -> PlaybackStatus.BUFFERING
        else -> PlaybackStatus.PAUSED
    }
    return PlaybackState(
        status = status,
        positionMs = positionMs.toInt(),
        durationMs = durationMs.toInt(),
        error = error?.toPlaybackError(),
    )
}

private fun unavailable(diagnostic: String) = PlaybackState(
    status = PlaybackStatus.ERROR,
    error = PlaybackError(PlaybackErrorKind.UNAVAILABLE, diagnostic),
)

private fun LightAudioError.toPlaybackError() = PlaybackError(
    kind = when (kind) {
        LightAudioErrorKind.Source -> PlaybackErrorKind.SOURCE
        LightAudioErrorKind.Unsupported -> PlaybackErrorKind.UNSUPPORTED
        LightAudioErrorKind.Output -> PlaybackErrorKind.OUTPUT
        LightAudioErrorKind.Unknown -> PlaybackErrorKind.UNKNOWN
    },
    diagnostic = diagnostic,
)

private fun atEndOfWindow(index: Int, windowSize: Int, positionMs: Long, durationMs: Long): Boolean =
    index == windowSize - 1 && durationMs > 0 && positionMs >= durationMs - END_OF_ITEM_TOLERANCE_MS

/**
 * The SDK files cached bytes and attributes errors under [LightAudioItem.id]; a Stream URL is
 * re-salted on every resolve, so the library's track id is the only stable key there is.
 */
internal fun PlayableTrack.toLightAudioItem(): LightAudioItem = LightAudioItem(
    id = id,
    source = when (val source = source) {
        is AudioSource.Remote -> LightAudioSource.UrlSource(source.url)
        is AudioSource.Local -> LightAudioSource.FileSource(File(source.path))
    },
    metadata = LightMediaMetadata(
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
    ),
)

/** How close to its duration a parked item counts as finished, absorbing decoder rounding. */
private const val END_OF_ITEM_TOLERANCE_MS = 500L

/** How long not-playing-while-meant-to-play reads as buffering before it is taken for an external pause. */
internal const val STALL_GRACE_MS = 3_000L

/**
 * The stream-and-save half of the Rolling cache (CONTEXT.md): the session reads through this
 * store before the network and keeps what it streamed, keyed by track id. Local files bypass it,
 * so prefetched tracks are never stored twice. The SDK pins a name to the first size it sees in
 * the process and throws on any other, so this is a constant, not a Settings-tunable budget.
 */
internal const val STREAM_CACHE_NAME = "stream"
internal const val STREAM_CACHE_BYTES: Long = 256L * 1024 * 1024
