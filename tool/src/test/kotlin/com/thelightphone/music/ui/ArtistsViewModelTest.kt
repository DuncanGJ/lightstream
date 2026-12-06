package com.thelightphone.music.ui

import com.thelightphone.music.cache.MetadataCacheEntity
import com.thelightphone.music.library.FakeLibraryServer
import com.thelightphone.music.library.FakeMetadataDao
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Domain-shaped Album JSON exactly as the repository persists it (no field omitted). */
private const val CACHED_SINGLE_ALBUM =
    """[{"id":"al-Only","name":"Only","artist":null,"artistId":null,"year":null,"songCount":1}]"""

@OptIn(ExperimentalCoroutinesApi::class)
class ArtistsViewModelTest {

    private val artist = Artist("ar1", "X", albumCount = 0)
    private val noPins = MutableStateFlow(emptyList<Track>())

    // Main and the repository share one dispatcher, so no load is still running when Main is reset.
    private val dispatcher = UnconfinedTestDispatcher()

    /** A library whose server reports [albumNames] for the artist; offline throws instead. */
    private fun library(
        dao: FakeMetadataDao = FakeMetadataDao(),
        offline: Boolean = false,
        vararg albumNames: String,
    ): LibraryRepository {
        val albums = albumNames.map { Album("al-$it", it, null, null, null, songCount = 1) }
        val client = FakeLibraryServer(offline = offline, artistAlbums = albums)
        return LibraryRepository(client, dao, now = { 42L }, io = dispatcher)
    }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a single-album artist skips the album level`() = runTest {
        val vm = ArtistsViewModel(library(albumNames = arrayOf("Only")), noPins)

        val dest = vm.destinationFor(artist)

        assertEquals("Only", (dest as ArtistDestination.SingleAlbum).album.name)
    }

    @Test
    fun `a multi-album artist opens the album list`() = runTest {
        val vm = ArtistsViewModel(library(albumNames = arrayOf("First", "Second")), noPins)

        assertTrue(vm.destinationFor(artist) is ArtistDestination.Albums)
    }

    @Test
    fun `the tap-through decision sees a new second album despite a stale cache`() = runTest {
        // Regression: deciding on the stale-while-revalidate cache's FIRST emission kept skipping
        // the album level until a refresh happened to complete.
        val dao = FakeMetadataDao()
        dao.rows["artist-albums/ar1"] = MetadataCacheEntity(
            "artist-albums/ar1",
            CACHED_SINGLE_ALBUM, // the artist USED to have one album
            0,
        )
        val vm = ArtistsViewModel(library(dao, albumNames = arrayOf("Only", "Brand New")), noPins)

        assertTrue(
            vm.destinationFor(artist) is ArtistDestination.Albums,
            "the fresh two-album answer must win over the stale one-album cache",
        )
    }

    @Test
    fun `offline the decision falls back to the cached albums`() = runTest {
        val dao = FakeMetadataDao()
        dao.rows["artist-albums/ar1"] = MetadataCacheEntity("artist-albums/ar1", CACHED_SINGLE_ALBUM, 0)
        val vm = ArtistsViewModel(library(dao, offline = true), noPins)

        assertTrue(vm.destinationFor(artist) is ArtistDestination.SingleAlbum)
    }

    @Test
    fun `with the server failing the downloaded artists and albums come from the pinned tracks`() = runTest {
        val pinned = MutableStateFlow(
            listOf(
                Track("t1", "One", "Ann", "First", "al1", 1, null),
                Track("t2", "Two", "Bob", "Second", "al2", 1, null),
            ),
        )
        val vm = ArtistsViewModel(library(offline = true), pinned)

        assertEquals(ListFilter.All, vm.show.value)
        assertEquals(listOf("Ann", "Bob"), vm.downloaded.value.map { it.name })
        assertEquals(listOf("First", "Second"), vm.downloadedAlbums.value.map { it.name })

        pinned.value = pinned.value.drop(1)
        assertEquals(listOf("Bob"), vm.downloaded.value.map { it.name })
    }

    @Test
    fun `offline a downloaded artist opens on its downloaded albums only`() = runTest {
        val pinned = MutableStateFlow(
            listOf(
                Track("t1", "One", "Ann", "First", "al1", 1, null),
                Track("t2", "Two", "Bob", "Second", "al2", 1, null),
            ),
        )
        val all = AlbumListViewModel(library(offline = true), artistId = null, pinned)
        val anns = AlbumListViewModel(library(offline = true), artistId = "Ann", pinned, downloadedOnly = true)

        assertEquals(ListFilter.All, all.show.value)
        assertEquals(listOf("First", "Second"), all.downloaded.value.map { it.name })
        assertEquals(ListFilter.Downloaded, anns.show.value)
        assertEquals(listOf("First"), anns.downloaded.value.map { it.name })
    }
}
