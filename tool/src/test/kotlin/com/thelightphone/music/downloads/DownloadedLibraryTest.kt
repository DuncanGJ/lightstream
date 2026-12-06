package com.thelightphone.music.downloads

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals

private fun track(id: String, album: String?, artist: String? = "Ann") =
    Track(id, "Title $id", artist, album, album?.let { "al-$it" }, null, null)

class DownloadedLibraryTest {

    @Test
    fun `albums come from the pinned tracks alone, by name`() {
        val pinned = listOf(track("t1", "Zebra"), track("t2", "apple", artist = "Bob"), track("t3", "Zebra"), track("t4", null))

        assertEquals(
            listOf(
                Album("al-apple", "apple", "Bob", artistId = null, year = null, songCount = 1),
                Album("al-Zebra", "Zebra", "Ann", artistId = null, year = null, songCount = 2),
            ),
            downloadedAlbums(pinned, known = emptyList()),
        )
    }

    @Test
    fun `an album the Library knows keeps its own details and adds no album`() {
        val zebra = Album("al-Zebra", "Zebra", "Ann", "ar1", 1999, songCount = 9)
        val never = Album("al-Never", "Never", "Ann", "ar1", 2001, songCount = 3)

        assertEquals(listOf(zebra), downloadedAlbums(listOf(track("t1", "Zebra")), known = listOf(zebra, never)))
    }

    @Test
    fun `artists are the artists of the downloaded albums`() {
        val albums = listOf(
            Album("al1", "One", "Ann", "ar1", null, 1),
            Album("al2", "Two", "Ann", "ar1", null, 1),
            Album("al3", "Three", "bob", null, null, 1),
            Album("al4", "Four", null, null, null, 1),
        )

        assertEquals(listOf(Artist("ar1", "Ann", albumCount = 2), Artist("bob", "bob", albumCount = 1)), downloadedArtists(albums))
    }
}
