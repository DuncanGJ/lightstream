package com.thelightphone.music.queue

import com.thelightphone.music.model.Track
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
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

private fun list(count: Int) = ListSource("List", (0 until count).map { track("s$it") })

/** A paged library of [count] songs that records the offset of every page fetched. */
private class PagedLibrary(private val count: Int, pageSize: Int = 100) {
    val fetchedOffsets = mutableListOf<Int>()
    val source = PagedSource("Songs", pageSize) { offset, size ->
        fetchedOffsets.add(offset)
        (offset until minOf(offset + size, count)).map { track("s$it") }
    }
}

private suspend fun Source.ids(count: Int): List<String?> = (0 until count).map { get(it)?.id }

class ShuffledSourceTest {

    @Test
    fun `every track of a list plays once, in another order`() = runBlocking {
        val shuffled = ShuffledSource(list(50), seed = 1)

        val ids = shuffled.ids(50)

        assertEquals(list(50).ids(50).toSet(), ids.toSet())
        assertNotEquals(list(50).ids(50), ids)
        assertEquals(50, shuffled.size)
        assertNull(shuffled.get(50), "past the end must be null")
        assertNull(shuffled.get(-1))
    }

    @Test
    fun `the order is fixed for one queue and differs for another seed`() = runBlocking {
        val shuffled = ShuffledSource(list(50), seed = 1)

        val first = shuffled.ids(50)

        assertEquals(first, shuffled.ids(50), "reading again must not reshuffle")
        assertEquals(first, ShuffledSource(list(50), seed = 1).ids(50))
        assertNotEquals(first, ShuffledSource(list(50), seed = 2).ids(50))
    }

    @Test
    fun `an empty list has no tracks`() = runBlocking {
        val shuffled = ShuffledSource(list(0), seed = 1)

        assertNull(shuffled.get(0))
        assertEquals(0, shuffled.size)
    }

    @Test
    fun `a paged library starts without fetching every page`() = runBlocking {
        val library = PagedLibrary(count = 10_000)
        val shuffled = ShuffledSource(library.source, seed = 1, chunkSize = 100, spread = 4)

        val firstWindow = shuffled.ids(50)

        assertEquals(50, firstWindow.filterNotNull().toSet().size, "fifty different tracks")
        assertEquals(10_000, shuffled.size, "the probe finds the true size")
        val pagesFetched = library.fetchedOffsets.toSet().size
        assertTrue(pagesFetched <= 20, "fetched $pagesFetched of 100 pages")
    }

    @Test
    fun `a paged library draws its tracks from the whole library`() = runBlocking {
        val library = PagedLibrary(count = 10_000)
        val shuffled = ShuffledSource(library.source, seed = 1, chunkSize = 100, spread = 4)

        val pagesPlayed = shuffled.ids(400).map { it!!.removePrefix("s").toInt() / 100 }.toSet()

        assertEquals(4, pagesPlayed.size, "four pages serve the first four hundred tracks")
        assertTrue(pagesPlayed.max() - pagesPlayed.min() > 3, "pages $pagesPlayed are not neighbours")
    }

    @Test
    fun `every track of a paged library plays once`() = runBlocking {
        val library = PagedLibrary(count = 1_037)
        val shuffled = ShuffledSource(library.source, seed = 1, chunkSize = 100, spread = 4)

        val ids = shuffled.ids(1_037)

        assertEquals((0 until 1_037).map { "s$it" }.toSet(), ids.toSet())
        assertNull(shuffled.get(1_037))
    }
}
