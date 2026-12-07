package com.thelightphone.music.library

import com.thelightphone.music.cache.MetadataCacheEntity
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.SearchResults
import com.thelightphone.music.model.Track
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val ARTISTS = listOf(Artist("ar1", "Beatles", 2), Artist("ar2", "Zappa", 5))

private fun album(id: String, name: String) = Album(id, name, null, null, null, songCount = 1)

/** JSON of the domain list exactly as the repository would persist it. */
private const val CACHED_OLD = """[{"id":"old","name":"Old Artist","albumCount":1}]"""
private const val CACHED_FRESH =
    """[{"id":"ar1","name":"Beatles","albumCount":2},{"id":"ar2","name":"Zappa","albumCount":5}]"""

private fun repository(
    dao: FakeMetadataDao = FakeMetadataDao(),
    offline: Boolean = false,
): Pair<LibraryRepository, FakeMetadataDao> {
    val client = FakeLibraryServer(offline = offline, artists = ARTISTS)
    return LibraryRepository(client, dao, now = { 42L }) to dao
}

class LibraryRepositoryTest {

    @Test
    fun `first load fetches from the server and persists the result`() = runBlocking {
        val (repo, dao) = repository()

        val emissions = repo.artists().toList()

        assertEquals(1, emissions.size)
        assertEquals(listOf("Beatles", "Zappa"), emissions.single().map { it.name })
        assertTrue(dao.rows.containsKey("artists"), "the fresh result must be persisted")
    }

    @Test
    fun `cached metadata is served instantly and then refreshed`() = runBlocking {
        val dao = FakeMetadataDao()
        dao.rows["artists"] = MetadataCacheEntity("artists", CACHED_OLD, 0)
        val (repo, _) = repository(dao)

        val emissions = repo.artists().toList()

        assertEquals(2, emissions.size, "stale first, fresh second")
        assertEquals(listOf("Old Artist"), emissions.first().map { it.name })
        assertEquals(listOf("Beatles", "Zappa"), emissions.last().map { it.name })
        assertEquals(CACHED_FRESH, dao.rows["artists"]?.json, "the cache must be refreshed")
    }

    @Test
    fun `offline browsing serves the cache without failing`() = runBlocking {
        val dao = FakeMetadataDao()
        dao.rows["artists"] = MetadataCacheEntity("artists", CACHED_OLD, 0)
        val (repo, _) = repository(dao, offline = true)

        val emissions = repo.artists().toList()

        assertEquals(1, emissions.size)
        assertEquals(listOf("Old Artist"), emissions.single().map { it.name })
    }

    @Test
    fun `unchanged data does not re-emit`() = runBlocking {
        val dao = FakeMetadataDao()
        dao.rows["artists"] = MetadataCacheEntity("artists", CACHED_FRESH, 0)
        val (repo, _) = repository(dao)

        val emissions = repo.artists().toList()

        assertEquals(1, emissions.size, "identical refresh must not churn the UI")
    }

    // --- albums pagination ---------------------------------------------------

    @Test
    fun `albums pages through the whole library instead of truncating`() = runBlocking {
        val client = FakeLibraryServer(albums = listOf("A", "B", "C").map { album("id-$it", it) })
        val repo = LibraryRepository(client, FakeMetadataDao(), now = { 42L }, albumPageSize = 2)

        val albums = repo.albums().toList().last()

        assertEquals(listOf("A", "B", "C"), albums.map { it.name }, "no silent cap — every page is fetched")
        assertEquals(2, client.albumPageRequests, "a full page of two, then the short page that ends it")
    }

    // --- search policy ---------------------------------------------------------

    @Test
    fun `search is live and returns null offline instead of failing`() = runBlocking {
        val (repo, _) = repository(offline = true)

        assertEquals(null, repo.search("beatles"), "offline search must degrade, not throw")
    }

    @Test
    fun `search maps live results`() = runBlocking {
        val client = FakeLibraryServer(
            searchResults = SearchResults(listOf(Artist("ar1", "Beatles", 2)), emptyList(), emptyList()),
        )
        val repo = LibraryRepository(client, FakeMetadataDao(), now = { 42L })

        assertEquals(listOf("Beatles"), repo.search("beat")?.artists?.map { it.name })
    }

    // --- songs pages: network-first with cache fallback -------------------------

    @Test
    fun `a songs page is persisted and served from cache offline`() = runBlocking {
        val dao = FakeMetadataDao()
        val songs = listOf("s1", "s2").map { Track(it, "T $it", null, null, null, null, null) }
        val online = LibraryRepository(
            FakeLibraryServer(songs = songs),
            dao,
            now = { 42L },
        )
        assertEquals(listOf("s1", "s2"), online.songsPage(0, 2)?.map { it.id })

        val (offlineRepo, _) = repository(dao, offline = true)
        assertEquals(
            listOf("s1", "s2"),
            offlineRepo.songsPage(0, 2)?.map { it.id },
            "a page you have scrolled must stay browsable offline",
        )
        assertEquals(null, offlineRepo.songsPage(2, 2), "an unseen page offline is unavailable, not empty")
    }

    @Test
    fun `shuffled songs plays every song of the library once`() = runBlocking {
        val songs = (0 until 250).map { Track("s$it", "T $it", null, null, null, null, null) }
        val repo = LibraryRepository(FakeLibraryServer(songs = songs), FakeMetadataDao(), now = { 42L })

        val shuffled = repo.shuffledSongs(seed = 1)
        val ids = (0 until 250).map { shuffled.get(it)?.id }

        assertEquals(songs.map { it.id }.toSet(), ids.toSet())
        assertTrue(ids != songs.map { it.id }, "library order is not a shuffle")
        assertEquals(null, shuffled.get(250))
    }

    // --- artistAlbumsNow: decisions must not act on a stale cache ---------------

    @Test
    fun `a playlist listener hears each answer from the server and never the cached copy`() = runBlocking {
        val server = FakeLibraryServer(playlists = listOf(Playlist("pl1", "Mix", 1)), playlistTracks = mapOf("pl1" to emptyList()))
        val repo = LibraryRepository(server, FakeMetadataDao(), now = { 42L })
        var heard = 0

        repo.playlists { heard++ }.toList()
        repo.playlists { heard++ }.toList()
        repo.playlistTracks("pl1") { heard++ }.toList()
        repo.playlistTracksNow("pl1") { heard++ }
        assertEquals(4, heard, "an unchanged answer is still an answer")

        server.offline = true
        assertEquals(1, repo.playlists { heard++ }.toList().size)
        repo.playlistTracks("pl1") { heard++ }.toList()
        repo.playlistTracksNow("pl1") { heard++ }
        assertEquals(4, heard)
    }

    @Test
    fun `the song count of a playlist and the check of a song are answered by the server or not at all`() = runBlocking {
        val server = FakeLibraryServer(playlists = listOf(Playlist("pl1", "Mix", 3)), lostSongs = setOf("gone"))
        val repo = LibraryRepository(server, FakeMetadataDao(), now = { 42L })
        repo.playlists().toList()

        assertEquals(3, repo.playlistSongCountNow("pl1"))
        assertEquals(null, repo.playlistSongCountNow("pl2"))
        assertEquals(true, repo.serverHasSong("t1"))
        assertEquals(false, repo.serverHasSong("gone"))

        server.offline = true
        assertEquals(null, repo.playlistSongCountNow("pl1"))
        assertEquals(false, repo.serverHasSong("t1"))
    }

    /** Domain-shaped Album JSON exactly as the repository persists it (no field omitted). */
    private fun cachedAlbumJson(id: String, name: String) =
        """[{"id":"$id","name":"$name","artist":null,"artistId":null,"year":null,"songCount":1}]"""

    @Test
    fun `artistAlbumsNow prefers the server over a stale cache`() = runBlocking {
        val dao = FakeMetadataDao()
        // Stale cache: the artist used to have one album.
        dao.rows["artist-albums/ar1"] =
            MetadataCacheEntity("artist-albums/ar1", cachedAlbumJson("al1", "Old"), 0)
        val client = FakeLibraryServer(artistAlbums = listOf(album("al1", "Old"), album("al2", "New")))
        val repo = LibraryRepository(client, dao, now = { 42L })

        val albums = repo.artistAlbumsNow("ar1")

        assertEquals(2, albums?.size, "a second album must be seen immediately, not after a cache refresh")
    }

    @Test
    fun `artistAlbumsNow falls back to the cache offline`() = runBlocking {
        val dao = FakeMetadataDao()
        dao.rows["artist-albums/ar1"] =
            MetadataCacheEntity("artist-albums/ar1", cachedAlbumJson("al1", "Old"), 0)
        val (repo, _) = repository(dao, offline = true)

        assertEquals(listOf("Old"), repo.artistAlbumsNow("ar1")?.map { it.name })
    }
}
