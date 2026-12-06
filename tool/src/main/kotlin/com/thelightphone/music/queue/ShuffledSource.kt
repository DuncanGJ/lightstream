package com.thelightphone.music.queue

import com.thelightphone.music.model.Track
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * Shuffle (CONTEXT.md): the tracks of [inner], each once, in a random order fixed by [seed].
 * The first [get] builds the order of indexes, and [size] is null until then. A track is fetched
 * from [inner] only when it is asked for.
 *
 * The default order is a uniform shuffle. Over a paged [inner] that fetches a page for nearly
 * every track, so pass its page size as [chunkSize]: whole pages are drawn at random, [spread] at
 * a time, and their tracks mixed. Each run of `spread * chunkSize` tracks costs [spread] fetches.
 */
class ShuffledSource(
    private val inner: Source,
    private val seed: Long = Random.nextLong(),
    private val chunkSize: Int = Int.MAX_VALUE,
    private val spread: Int = 1,
) : Source {
    override val title: String get() = inner.title

    private var order: IntArray? = null
    private val mutex = Mutex() // Overlapping first calls build one order.

    override val size: Int? get() = order?.size

    override suspend fun get(index: Int): Track? {
        val indexes = mutex.withLock { order ?: shuffledIndexes(inner.count()).also { order = it } }
        return indexes.getOrNull(index)?.let { inner.get(it) }
    }

    private fun shuffledIndexes(count: Int): IntArray {
        val random = Random(seed)
        return (0 until count).toList()
            .chunked(chunkSize).shuffled(random)
            .chunked(spread).flatMap { it.flatten().shuffled(random) }
            .toIntArray()
    }
}

/**
 * How many tracks this Source holds. A Source that does not know is probed: the index doubles
 * until it has no track, then the gap is halved. A paged Source answers that with about
 * `2 * log2(pages)` page fetches.
 * shortcut: a page that fails while probing reads as the end, so that queue shuffles only the
 * tracks before it; ask the server for its song count if that shows up.
 */
private suspend fun Source.count(): Int {
    size?.let { return it }
    if (get(0) == null) return 0
    var present = 0
    var absent = 1
    while (get(absent) != null) {
        present = absent
        absent *= 2
    }
    while (absent - present > 1) {
        val middle = present + (absent - present) / 2
        if (get(middle) != null) present = middle else absent = middle
    }
    return absent
}
