package com.thelightphone.music.app

import com.thelightphone.music.cache.FakeCacheDao
import com.thelightphone.music.cache.FakeTrackServer
import com.thelightphone.music.cache.TrackCache
import com.thelightphone.music.library.FakeLibraryServer
import com.thelightphone.music.library.FakeMetadataDao
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track
import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.music.server.ServerKind
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private val HOME = ServerCredentials(ServerKind.Subsonic, "https://home.example.com", "alice", "sw0rdfish")

private fun track(id: String) =
    Track(id = id, title = "Title $id", artist = null, album = null, albumId = null, trackNumber = null, durationSec = null)

/** A phone that has browsed and played from [HOME]: one cached list, one rolling copy, one pinned download. */
private class Phone {
    val settings = DataStoreSettings(FakeDataStore())
    val lists = FakeMetadataDao()
    private val index = FakeCacheDao()
    private val dir = createTempDirectory("server-change-test").toFile()
    val audio = TrackCache(index, FakeTrackServer(), dir)

    suspend fun browseAndPlay() {
        settings.saveCredentials(HOME)
        LibraryRepository(FakeLibraryServer(artists = listOf(Artist("ar1", "Home Artist", 1))), lists).artists().toList()
        audio.prefetch(listOf(track("rolling")))
        audio.pin(track("pinned"))
    }

    suspend fun save(creds: ServerCredentials) = saveServer(creds, settings, lists, audio)

    /** What the Artists screen shows before the server of the next session has answered. */
    suspend fun artistsBeforeTheServerAnswers(): List<List<Artist>> =
        LibraryRepository(FakeLibraryServer(offline = true), lists).artists().toList()

    /** The cache of the next session: it shares the index and the folder with the one before it. */
    fun nextAudio() = TrackCache(index, FakeTrackServer(), dir)
}

class ServerChangeTest {

    @Test
    fun `saving another server serves no list and no rolling copy of the old one`() = runBlocking<Unit> {
        listOf(
            HOME.copy(kind = ServerKind.Jellyfin),
            HOME.copy(baseUrl = "https://work.example.com"),
            HOME.copy(username = "bob"),
        ).forEach { other ->
            val phone = Phone().apply { browseAndPlay() }

            phone.save(other)

            assertEquals(emptyList(), phone.artistsBeforeTheServerAnswers(), "$other")
            assertNull(phone.nextAudio().localPath("rolling"), "$other")
            assertEquals(other, phone.settings.loadCredentials())
        }
    }

    @Test
    fun `saving another server keeps the pinned downloads`() = runBlocking<Unit> {
        val phone = Phone().apply { browseAndPlay() }

        phone.save(HOME.copy(baseUrl = "https://work.example.com"))

        assertNotNull(phone.nextAudio().localPath("pinned"))
    }

    @Test
    fun `saving the same server with a new password clears nothing`() = runBlocking<Unit> {
        val phone = Phone().apply { browseAndPlay() }

        phone.save(HOME.copy(password = "new"))

        assertEquals(listOf("Home Artist"), phone.artistsBeforeTheServerAnswers().single().map { it.name })
        assertNotNull(phone.nextAudio().localPath("rolling"))
        assertEquals("new", phone.settings.loadCredentials()?.password)
    }
}
