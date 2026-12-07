package com.thelightphone.music.jellyfin

import com.thelightphone.music.server.MusicServer
import com.thelightphone.music.server.ServerException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JellyfinClientTest {
    private val signInOk = """{"AccessToken":"tok1","User":{"Id":"u1"}}"""

    /** A server that signs in with [signInOk] and answers every other request through [answer]. */
    private fun engine(answer: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) = MockEngine { request ->
        if (request.url.encodedPath.endsWith("/Users/AuthenticateByName")) respond(signInOk) else answer(request)
    }

    private fun client(engine: MockEngine, bitrate: () -> Int = { 256 }) =
        JellyfinClient("music.example.com/", "alice", "sw0rdfish", HttpClient(engine), bitrate)

    @Test
    fun `signs in once with the name and password, then sends the token`() = runBlocking {
        val engine = engine { respond("""{"Items":[]}""") }
        val sut = client(engine)

        sut.getArtists()
        sut.getPlaylists()

        val (signIn, first, second) = engine.requestHistory
        assertEquals("https://music.example.com/Users/AuthenticateByName", signIn.url.toString())
        assertEquals("""{"Username":"alice","Pw":"sw0rdfish"}""", signIn.body.toByteArray().decodeToString())
        assertTrue(signIn.headers[HttpHeaders.Authorization]!!.startsWith("MediaBrowser Client=\"LightStream\""))
        assertEquals("MediaBrowser Token=\"tok1\"", first.headers[HttpHeaders.Authorization])
        assertEquals("u1", first.url.parameters["userId"])
        assertEquals("MediaBrowser Token=\"tok1\"", second.headers[HttpHeaders.Authorization])
        assertEquals(3, engine.requestHistory.size, "one sign-in serves both requests")
    }

    @Test
    fun `signs in again when the server stops accepting the token`() = runBlocking {
        var refusals = 1
        val engine = engine {
            if (refusals-- > 0) respond("", HttpStatusCode.Unauthorized) else respond("""{"Items":[{"Id":"a1","Name":"Low"}]}""")
        }

        assertEquals("Low", client(engine).getArtists().single().name)
        assertEquals(2, engine.requestHistory.count { it.url.encodedPath.endsWith("/Users/AuthenticateByName") })
    }

    @Test
    fun `pingError tells a wrong password from a server that does not answer`() = runBlocking {
        val refusing = MockEngine { respond("", HttpStatusCode.Unauthorized) }
        assertEquals("Wrong username or password.", client(refusing).pingError())

        val dead = MockEngine { throw IOException("no route") }
        assertEquals(MusicServer.UNREACHABLE, client(dead).pingError())

        assertNull(client(engine { respond("") }).pingError())
    }

    @Test
    fun `maps an audio item to a track, with the album picture as its cover`() = runBlocking {
        val engine = engine {
            respond(
                """{"Items":[{"Id":"t1","Name":"Lullaby","Type":"Audio","Album":"I Could Live in Hope","AlbumId":"al1",
                   "AlbumArtist":"Low","Artists":["Low"],"IndexNumber":7,"RunTimeTicks":2990000000,
                   "AlbumPrimaryImageTag":"abc","ImageTags":{}},
                  {"Id":"t2","Name":"Loose","Type":"Audio","ImageTags":{"Primary":"x"}},
                  {"Id":"t3","Name":"Bare","Type":"Audio"}]}""",
            )
        }

        val (withAlbumArt, withOwnArt, bare) = client(engine).getAlbumTracks("al1")

        assertEquals("Lullaby", withAlbumArt.title)
        assertEquals("Low", withAlbumArt.artist)
        assertEquals(7, withAlbumArt.trackNumber)
        assertEquals(299, withAlbumArt.durationSec)
        assertEquals("al1", withAlbumArt.coverArt)
        assertEquals("t2", withOwnArt.coverArt)
        assertNull(bare.coverArt)
        assertEquals("al1", engine.requestHistory.last().url.parameters["ParentId"])
    }

    @Test
    fun `hasSong is true only for an answer of exactly one audio item`() = runBlocking<Unit> {
        var items = """{"Id":"t1","Name":"Lullaby","Type":"Audio"}"""
        val engine = engine { respond("""{"Items":[$items]}""") }
        val sut = client(engine)

        assertTrue(sut.hasSong("t1"))
        assertEquals("/Items", engine.requestHistory.last().url.encodedPath)
        assertEquals("t1", engine.requestHistory.last().url.parameters["Ids"])

        items = ""
        assertFalse(sut.hasSong("t1"))
        items = """{"Id":"t1","Name":"Folder","Type":"Folder"}"""
        assertFalse(sut.hasSong("t1"))
    }

    @Test
    fun `search splits one answer into artists, albums and tracks`() = runBlocking {
        val engine = engine {
            respond(
                """{"Items":[{"Id":"ar","Name":"Low","Type":"MusicArtist"},
                  {"Id":"al","Name":"Trust","Type":"MusicAlbum","AlbumArtists":[{"Id":"ar","Name":"Low"}],"ChildCount":13},
                  {"Id":"t","Name":"Canada","Type":"Audio"}]}""",
            )
        }

        val found = client(engine).search("low & co")

        assertEquals("Low", found.artists.single().name)
        assertEquals("ar", found.albums.single().artistId)
        assertEquals(13, found.albums.single().songCount)
        assertEquals("Canada", found.tracks.single().title)
        assertEquals("low & co", engine.requestHistory.last().url.parameters["SearchTerm"])
    }

    @Test
    fun `the stream URL asks for MP3 at the configured bitrate and carries the token`() = runBlocking {
        var kbps = 128
        val sut = client(engine { respond("") }) { kbps }

        val url = Url(sut.resolveStreamUrl("t9"))

        assertEquals("/Audio/t9/stream.mp3", url.encodedPath)
        assertEquals("128000", url.parameters["audioBitRate"])
        assertEquals("tok1", url.parameters["ApiKey"])
        kbps = 64
        assertEquals("64000", Url(sut.resolveStreamUrl("t9")).parameters["audioBitRate"])
    }

    @Test
    fun `each track and bitrate gets its own play session, so the server never reuses another's transcode`() = runBlocking {
        var kbps = 128
        val sut = client(engine { respond("") }) { kbps }
        fun session(trackId: String) = runBlocking { Url(sut.resolveStreamUrl(trackId)).parameters["playSessionId"] }

        val first = session("t9")

        assertEquals(first, session("t9"))
        assertTrue(first != session("t8"), "another track")
        kbps = 64
        assertTrue(first != session("t9"), "another bitrate")
    }

    @Test
    fun `downloadTrack streams the audio into the file, and writes nothing when the server refuses`() = runBlocking {
        var status = HttpStatusCode.OK
        val audio = Random(1).nextBytes(8 * 1024 * 1024)
        val engine = engine { respond(ByteReadChannel(audio), status) }
        val sut = client(engine)
        val dir = createTempDirectory("jellyfin-test").toFile()

        sut.downloadTrack("t9", File(dir, "t9"))

        assertContentEquals(audio, File(dir, "t9").readBytes())
        assertEquals("t9-256", engine.requestHistory.last().url.parameters["playSessionId"])

        status = HttpStatusCode.InternalServerError
        assertFailsWith<ServerException> { sut.downloadTrack("t8", File(dir, "t8")) }
        assertFalse(File(dir, "t8").exists())
    }

    @Test
    fun `coverBytes is null when the item has no picture`() = runBlocking {
        var status = HttpStatusCode.OK
        val sut = client(engine { respond(byteArrayOf(1, 2, 3), status) })

        assertEquals(listOf<Byte>(1, 2, 3), sut.coverBytes("al1", 240)?.toList())
        status = HttpStatusCode.NotFound
        assertNull(sut.coverBytes("al1", 240))
    }
}
