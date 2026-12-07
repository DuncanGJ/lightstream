package com.thelightphone.music.queue

import com.thelightphone.music.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class RepeatMode { OFF, ALL, ONE }

/**
 * A lazily-realized ordered sequence of tracks. Bounded sources (album, playlist, artist, search)
 * are backed by [ListSource]; a future paged "all songs A→Z" source can implement the same
 * interface without changing [Queue]. See CONTEXT.md ("Source").
 */
interface Source {
    val title: String

    /** Number of items, or null if not yet known / unbounded. */
    val size: Int?

    /** Realize the track at [index], fetching if necessary. Null if out of range. */
    suspend fun get(index: Int): Track?
}

class ListSource(
    override val title: String,
    private val tracks: List<Track>,
) : Source {
    override val size: Int get() = tracks.size
    override suspend fun get(index: Int): Track? = tracks.getOrNull(index)
}

/**
 * The playback queue (CONTEXT.md, ADR-0002): a cursor over a [Source] plus a Play-Next overlay.
 * [next] drains the overlay first, then advances the Source cursor, then drains the Play-Next
 * items that were queued before the Source was picked, honouring [repeat] (read live from the
 * supplier — [Player] owns the mode, the queue never stores its own copy). Owned by the tool,
 * behind the playback seam. Not thread-safe: [Player] confines every call to its scope.
 */
class Queue(
    private val repeat: () -> RepeatMode = { RepeatMode.OFF },
) {

    private var source: Source = ListSource("", emptyList())
    private var cursor: Int = 0
    private val playNext = ArrayDeque<Track>()

    /** Play-Next items from before the last [start]: they play after the Source runs out. */
    private val deferred = ArrayDeque<Track>()

    /** Which segment a track was taken from; [previous] puts it back there. */
    private enum class Origin { SOURCE, OVERLAY, DEFERRED }

    /** A snapshot of what was playing: restoring one restores the full queue context. */
    private data class HistoryEntry(
        val track: Track,
        val source: Source,
        val cursor: Int,
        val origin: Origin,
    )
    private val history = ArrayDeque<HistoryEntry>()

    private var currentOrigin = Origin.SOURCE

    /** Track ids removed from the upcoming view; the cursor scans past them when advancing. */
    private val skippedIds = mutableSetOf<String>()

    private val _current = MutableStateFlow<Track?>(null)
    val current: StateFlow<Track?> = _current

    /**
     * Begin playing [source] at [index], setting the item there as current. Hand-queued Play-Next
     * items survive the context switch, but now follow the rest of [source]: picking a song means
     * "play this and the rest of it". Songs only leave the queue via [removeUpcoming].
     */
    suspend fun start(source: Source, index: Int) {
        _current.value?.let { pushHistory(it) }
        this.source = source
        this.cursor = index.coerceAtLeast(0)
        skippedIds.clear()
        deferred.addAll(playNext)
        playNext.clear()
        currentOrigin = Origin.SOURCE
        _current.value = source.get(cursor)
    }

    /** Insert [track] to play immediately after the current one, then resume the Source. */
    fun addPlayNext(track: Track) {
        playNext.addLast(track)
    }

    /** Natural end: the current track finished — move it to History and clear now-playing. */
    fun finish() {
        _current.value?.let { pushHistory(it) }
        currentOrigin = Origin.SOURCE
        _current.value = null
    }

    /** Empty the queue: nothing is current and nothing is upcoming. History keeps what played. */
    fun clear() {
        finish()
        source = ListSource("", emptyList())
        cursor = 0
        playNext.clear()
        deferred.clear()
        skippedIds.clear()
    }

    /**
     * Advance to the next track — overlay first, then the Source cursor, then the deferred
     * Play-Next items, then the Repeat ALL wrap. Null at the end.
     * Repeat ONE only bites on natural completion: a [userSkip] must always advance, or the
     * next button would trap the listener on the repeating track.
     */
    suspend fun next(userSkip: Boolean = false): Track? {
        if (!userSkip && repeat() == RepeatMode.ONE && _current.value != null) return _current.value
        if (playNext.isNotEmpty()) return advanceTo(playNext.removeFirst(), Origin.OVERLAY)
        val forward = nextSourceIndex(from = cursor + 1)
        if (forward != null) return advanceToSource(forward)
        if (deferred.isNotEmpty()) return advanceTo(deferred.removeFirst(), Origin.DEFERRED)
        if (repeat() != RepeatMode.ALL) return null
        val wrapped = nextSourceIndex(from = 0) ?: return null
        return advanceToSource(wrapped)
    }

    private fun advanceTo(track: Track, origin: Origin): Track {
        _current.value?.let { pushHistory(it) }
        currentOrigin = origin
        _current.value = track
        return track
    }

    private suspend fun advanceToSource(index: Int): Track? {
        _current.value?.let { pushHistory(it) }
        cursor = index
        currentOrigin = Origin.SOURCE
        _current.value = source.get(cursor)
        return _current.value
    }

    /**
     * First playable Source index at or after [from], scanning past skipped tracks. With an
     * unknown size (paged source), probes get() until it returns null (the end).
     */
    private suspend fun nextSourceIndex(from: Int): Int? {
        var i = from
        while (true) {
            val size = source.size // may become known while probing
            if (size != null && i >= size) return null
            val t = source.get(i) ?: return null
            if (t.id !in skippedIds) return i
            i++
        }
    }

    /**
     * Step back to the last *actually played* track (History), restoring its full queue context —
     * source and cursor — so next() resumes from there. A track we skipped INTO from the Play-Next
     * overlay (or the deferred items) is reinstated at the front of its segment: songs only leave the queue via
     * [removeUpcoming], never by navigation. With no history, stays on current.
     */
    suspend fun previous(): Track? {
        val entry = history.removeLastOrNull() ?: return _current.value
        when (currentOrigin) {
            Origin.OVERLAY -> _current.value?.let { playNext.addFirst(it) }
            Origin.DEFERRED -> _current.value?.let { deferred.addFirst(it) }
            Origin.SOURCE -> Unit
        }
        source = entry.source
        cursor = entry.cursor
        currentOrigin = entry.origin
        _current.value = entry.track
        return entry.track
    }

    /** The last [n] tracks of History, oldest first: what [previous] would return, in reverse. */
    fun recentHistory(n: Int): List<Track> = history.takeLast(n).map { it.track }

    private fun pushHistory(track: Track) {
        history.addLast(HistoryEntry(track, source, cursor, currentOrigin))
        while (history.size > MAX_HISTORY) history.removeFirst()
    }

    private companion object {
        const val MAX_HISTORY = 100
    }

    /** One visible upcoming item; [fromOverlay] marks Play-Next items (fresh or deferred) vs Source-derived ones. */
    data class UpcomingItem(val track: Track, val fromOverlay: Boolean)

    /**
     * The next [n] upcoming items in play order (overlay, rest of the Source, deferred) — what
     * the queue page displays. An unknown-size Source is probed only as far as [n] needs.
     */
    suspend fun upcomingItems(n: Int): List<UpcomingItem> {
        val out = ArrayList<UpcomingItem>(n)
        playNext.take(n).forEach { out.add(UpcomingItem(it, fromOverlay = true)) }
        var i = cursor
        while (out.size < n) {
            i = nextSourceIndex(from = i + 1) ?: break
            source.get(i)?.let { out.add(UpcomingItem(it, fromOverlay = false)) }
        }
        deferred.take(n - out.size).forEach { out.add(UpcomingItem(it, fromOverlay = true)) }
        return out
    }

    /** The next [n] upcoming tracks — the rolling prefetch window. */
    suspend fun upcoming(n: Int): List<Track> = upcomingItems(n).map { it.track }

    /**
     * The next [n] tracks in the order they will actually play, current first — the window handed
     * to the detached player, which advances through it on its own once the tool screen is gone.
     */
    suspend fun playbackWindow(n: Int): List<Track> {
        val current = _current.value ?: return emptyList()
        if (repeat() == RepeatMode.ONE) return List(n) { current }
        val window = ArrayList<Track>(n)
        window.add(current)
        window.addAll(upcoming(n - 1))
        if (repeat() == RepeatMode.ALL && window.size < n) {
            val lap = sourceLap()
            var i = 0
            while (lap.isNotEmpty() && window.size < n) {
                window.add(lap[i % lap.size])
                i++
            }
        }
        return window
    }

    /** The source's playable tracks from the top — one wrap of Repeat ALL. Empty if unbounded. */
    private suspend fun sourceLap(): List<Track> {
        val size = source.size ?: return emptyList()
        val lap = ArrayList<Track>(size)
        for (i in 0 until size) {
            val t = source.get(i) ?: break
            if (t.id !in skippedIds) lap.add(t)
        }
        return lap
    }

    /** Where an index of the [upcomingItems] view lands. */
    private sealed interface Slot {
        data class Overlay(val index: Int) : Slot
        data class InSource(val track: Track) : Slot
        data class Deferred(val index: Int) : Slot
    }

    /** Resolve a view [index]. Walks the Source no further than [index] needs. */
    private suspend fun slotAt(index: Int): Slot? {
        if (index < 0) return null
        if (index < playNext.size) return Slot.Overlay(index)
        var remaining = index - playNext.size
        var i = cursor
        while (true) {
            i = nextSourceIndex(from = i + 1) ?: break
            if (remaining == 0) return source.get(i)?.let { Slot.InSource(it) }
            remaining--
        }
        return if (remaining < deferred.size) Slot.Deferred(remaining) else null
    }

    /** Remove the item at [index] of the [upcomingItems] view. Source items go to the skip-set. */
    suspend fun removeUpcoming(index: Int) {
        when (val slot = slotAt(index)) {
            is Slot.Overlay -> playNext.removeAt(slot.index)
            is Slot.InSource -> skippedIds.add(slot.track.id)
            is Slot.Deferred -> deferred.removeAt(slot.index)
            null -> Unit
        }
    }

    /** Pull the item at [index] of the [upcomingItems] view to the FRONT of the Play-Next overlay. */
    suspend fun promoteToNext(index: Int) {
        val track = when (val slot = slotAt(index)) {
            is Slot.Overlay -> playNext.removeAt(slot.index)
            is Slot.InSource -> slot.track.also { skippedIds.add(it.id) } // won't replay at its source position
            is Slot.Deferred -> deferred.removeAt(slot.index)
            null -> return
        }
        playNext.addFirst(track)
    }

    /**
     * Move the item at [from] in the [upcomingItems] view to position [to] (insert semantics).
     * The touched prefix is materialized into the explicit overlay first — after that the visible
     * queue IS a real list, while everything past it stays lazy. A move into or out of the
     * deferred items does nothing: it would have to materialize the whole Source.
     */
    suspend fun moveUpcoming(from: Int, to: Int) {
        if (from == to || from < 0 || to < 0) return
        val last = slotAt(maxOf(from, to))
        if (last == null || last is Slot.Deferred) return
        materializeUpcoming(maxOf(from, to) + 1)
        if (from >= playNext.size || to >= playNext.size) return
        val moved = playNext.removeAt(from)
        playNext.add(to, moved)
    }

    /** Pull view items into the overlay (in order, skip-setting their Source copies) until it holds [count]. */
    private suspend fun materializeUpcoming(count: Int) {
        while (playNext.size < count) {
            val head = (slotAt(playNext.size) as? Slot.InSource)?.track ?: return
            skippedIds.add(head.id)
            playNext.addLast(head)
        }
    }
}
