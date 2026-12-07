package com.thelightphone.music.subsonic

import com.thelightphone.music.server.ServerException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val OK_EMPTY = """{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""

private const val ERROR_AUTH =
    """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password."}}}"""

private const val ARTISTS =
    """{"subsonic-response":{"status":"ok","version":"1.16.1","artists":{"index":[
        {"name":"B","artist":[{"id":"ar1","name":"Beatles","albumCount":2}]},
        {"name":"Z","artist":[{"id":"ar2","name":"Zappa","albumCount":5}]}
    ]}}}"""

private const val ALBUM =
    """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{"id":"al1","name":"Blue","artist":"X",
        "song":[
            {"id":"t1","title":"One","artist":"X","album":"Blue","albumId":"al1","track":1,"duration":201,"coverArt":"al1"},
            {"id":"t2","title":"Two","artist":"X","album":"Blue","albumId":"al1","track":2,"duration":95}
        ]}}}"""

private const val SONGS_PAGE =
    """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{
        "song":[{"id":"s40","title":"Forty"},{"id":"s41","title":"FortyOne"}]}}}"""

private fun md5(input: String): String =
    MessageDigest.getInstance("MD5").digest(input.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** A client wired to a fake HTTP server returning [response]; requests are captured on the engine. */
private fun client(
    baseUrl: String = "https://music.example.com",
    response: String = OK_EMPTY,
): Pair<SubsonicClient, MockEngine> {
    val engine = MockEngine {
        respond(
            content = response,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }
    return SubsonicClient(baseUrl, "alice", "sw0rdfish", HttpClient(engine)) to engine
}

class SubsonicClientTest {

    @Test
    fun `requests carry salted-token auth and never the raw password`() = runBlocking {
        val (client, engine) = client()

        client.pingError()

        val url = engine.requestHistory.single().url
        val salt = assertNotNull(url.parameters["s"], "salt must be sent")
        assertEquals("alice", url.parameters["u"])
        assertEquals(md5("sw0rdfish" + salt), url.parameters["t"], "token must be md5(password+salt)")
        assertFalse(url.toString().contains("sw0rdfish"), "the raw password must never appear in a URL")
    }

    @Test
    fun `a scheme-less untrimmed base url is normalized to https`() = runBlocking {
        // Regression: Ktor treats a scheme-less URL as a path on http://localhost.
        val (client, engine) = client(baseUrl = " music.example.com/ ")

        client.pingError()

        val url = engine.requestHistory.single().url
        assertEquals("https", url.protocol.name)
        assertEquals("music.example.com", url.host)
        assertEquals("/rest/ping", url.encodedPath)
    }

    @Test
    fun `getArtists flattens the indexed response`() = runBlocking {
        val (client, _) = client(response = ARTISTS)

        val artists = client.getArtists()

        assertEquals(listOf("Beatles", "Zappa"), artists.map { it.name })
        assertEquals(listOf(2, 5), artists.map { it.albumCount })
    }

    @Test
    fun `getAlbumTracks maps songs with their metadata in order`() = runBlocking {
        val (client, _) = client(response = ALBUM)

        val tracks = client.getAlbumTracks("al1")

        assertEquals(listOf("t1", "t2"), tracks.map { it.id })
        assertEquals(listOf("One", "Two"), tracks.map { it.title })
        assertEquals(listOf(1, 2), tracks.map { it.trackNumber })
        assertEquals(listOf(201, 95), tracks.map { it.durationSec })
    }

    @Test
    fun `hasSong asks for the one song, and fails when the server has no such song`() = runBlocking<Unit> {
        val song = """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"t1","title":"One"}}}"""
        val gone = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Song not found"}}}"""
        val (has, engine) = client(response = song)

        assertTrue(has.hasSong("t1"))

        assertEquals("/rest/getSong", engine.requestHistory.single().url.encodedPath)
        assertEquals("t1", engine.requestHistory.single().url.parameters["id"])
        assertFalse(client(response = OK_EMPTY).first.hasSong("t1"))
        assertFailsWith<ServerException> { client(response = gone).first.hasSong("t1") }
    }

    @Test
    fun `server errors raise ServerException carrying the server's message`() = runBlocking {
        val (client, _) = client(response = ERROR_AUTH)

        val e = assertFailsWith<ServerException> { client.getArtists() }

        assertEquals("Wrong username or password.", e.message)
    }

    @Test
    fun `pingError returns the failure reason instead of throwing`() = runBlocking {
        val (client, _) = client(response = ERROR_AUTH)

        assertEquals("Wrong username or password.", client.pingError())
    }

    @Test
    fun `getSongs walks the albums on a server that lists nothing for the empty search`() = runBlocking {
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.15.0",$body}}"""
        val engine = MockEngine { request ->
            val id = request.url.parameters["id"]
            respond(
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "search3" -> ok(""""searchResult3":{}""")
                    "getAlbumList2" -> ok(""""albumList2":{"album":[{"id":"al1","name":"A","songCount":2},{"id":"al2","name":"B","songCount":1}]}""")
                    else -> ok(
                        if (id == "al1") """"album":{"id":"al1","name":"A","song":[{"id":"t1","title":"One"},{"id":"t2","title":"Two"}]}"""
                        else """"album":{"id":"al2","name":"B","song":[{"id":"t3","title":"Three"}]}""",
                    )
                },
            )
        }
        val sut = SubsonicClient("https://music.example.com", "alice", "sw0rdfish", HttpClient(engine))

        assertEquals(listOf("t1", "t2"), sut.getSongs(offset = 0, count = 2).map { it.id })
        assertEquals(listOf("t2", "t3"), sut.getSongs(offset = 1, count = 2).map { it.id })
        assertEquals(emptyList(), sut.getSongs(offset = 3, count = 2).map { it.id })

        val paths = engine.requestHistory.map { it.url.encodedPath.substringAfterLast('/') }
        assertEquals(1, paths.count { it == "search3" }, "the empty search is tried once")
        assertEquals(1, paths.count { it == "getAlbumList2" }, "the album list is fetched once")
    }

    @Test
    fun `getSongs pages the whole library via empty-query search3`() = runBlocking {
        val (client, engine) = client(response = SONGS_PAGE)

        val songs = client.getSongs(offset = 40, count = 20)

        val url = engine.requestHistory.single().url
        assertEquals("/rest/search3", url.encodedPath)
        assertEquals("", url.parameters["query"])
        assertEquals("40", url.parameters["songOffset"])
        assertEquals("20", url.parameters["songCount"])
        assertEquals("0", url.parameters["artistCount"])
        assertEquals("0", url.parameters["albumCount"])
        assertEquals(listOf("s40", "s41"), songs.map { it.id })
    }

    @Test
    fun `streamUrl honors the configured bitrate supplier`() = runBlocking {
        val engine = MockEngine { respond(OK_EMPTY, HttpStatusCode.OK) }
        var bitrate = 128
        val client = SubsonicClient("https://music.example.com", "alice", "pw",
            HttpClient(engine),
            bitrateKbps = { bitrate },
        )

        assertEquals("128", Url(client.resolveStreamUrl("t1")).parameters["maxBitRate"])
        bitrate = 64 // live: no client rebuild needed
        assertEquals("64", Url(client.resolveStreamUrl("t1")).parameters["maxBitRate"])
    }

    @Test
    fun `streamUrl is self-authenticating and requests 256k mp3`() = runBlocking {
        val (client, _) = client(baseUrl = "music.example.com")

        val url = Url(client.resolveStreamUrl("t9"))

        assertEquals("https", url.protocol.name)
        assertEquals("/rest/stream", url.encodedPath)
        assertEquals("t9", url.parameters["id"])
        assertEquals("256", url.parameters["maxBitRate"])
        assertEquals("mp3", url.parameters["format"])
        assertEquals("1.13.0", url.parameters["v"], "Airsonic-Advanced refuses a newer protocol version")
        assertEquals("alice", url.parameters["u"])
        assertTrue(url.parameters.contains("t") && url.parameters.contains("s"), "auth must live in the URL itself")
    }

    @Test
    fun `cover art URL asks the server for a square of the requested size with the same auth`() {
        val (c, _) = client()

        val url = Url(c.coverArtUrl("al1", 240))

        assertTrue(url.toString().startsWith("https://music.example.com/rest/getCoverArt?"), url.toString())
        assertEquals("al1", url.parameters["id"])
        assertEquals("240", url.parameters["size"])
        assertEquals("alice", url.parameters["u"])
        assertNotNull(url.parameters["t"])
        assertNotNull(url.parameters["s"])
    }

    @Test
    fun `tracks carry the cover art id the server reports`() = runBlocking {
        val (c, _) = client(response = ALBUM)

        val tracks = c.getAlbumTracks("al1")

        assertEquals("al1", tracks[0].coverArt)
        assertEquals(null, tracks[1].coverArt, "absent on the wire stays absent")
        Unit
    }

    @Test
    fun `downloadTrack streams a long track from its stream URL into the file`() = runBlocking {
        val audio = Random(1).nextBytes(8 * 1024 * 1024)
        val engine = MockEngine { respond(ByteReadChannel(audio), HttpStatusCode.OK) }
        val sut = SubsonicClient("https://music.example.com", "alice", "sw0rdfish", HttpClient(engine))
        val into = File(createTempDirectory("subsonic-test").toFile(), "t1")

        sut.downloadTrack("t1", into)

        assertContentEquals(audio, into.readBytes())
        val url = engine.requestHistory.single().url
        assertTrue(url.encodedPath.endsWith("/rest/stream"))
        assertEquals("t1", url.parameters["id"])
    }

    @Test
    fun `downloadTrack throws and writes nothing when the server answers with an error instead of audio`() = runBlocking {
        var status = HttpStatusCode.NotFound
        var type = "audio/mpeg"
        val engine = MockEngine { respond("oops", status, headersOf(HttpHeaders.ContentType, type)) }
        val sut = SubsonicClient("https://music.example.com", "alice", "sw0rdfish", HttpClient(engine))
        val into = File(createTempDirectory("subsonic-test").toFile(), "t1")

        assertFailsWith<ServerException> { sut.downloadTrack("t1", into) }
        assertFalse(into.exists(), "an error status")

        status = HttpStatusCode.OK
        type = "application/json"
        assertFailsWith<ServerException> { sut.downloadTrack("t1", into) }
        assertFalse(into.exists(), "an error document")
    }

    @Test
    fun `coverBytes asks for the sized cover and is null when the server refuses`() = runBlocking {
        var status = HttpStatusCode.OK
        val engine = MockEngine { respond(byteArrayOf(1, 2, 3), status) }
        val sut = SubsonicClient("https://music.example.com", "alice", "sw0rdfish", HttpClient(engine))

        assertEquals(listOf<Byte>(1, 2, 3), sut.coverBytes("al1", 240)?.toList())
        val url = engine.requestHistory.single().url
        assertTrue(url.encodedPath.endsWith("/rest/getCoverArt"))
        assertEquals("al1", url.parameters["id"])
        assertEquals("240", url.parameters["size"])

        status = HttpStatusCode.NotFound
        assertEquals(null, sut.coverBytes("missing", 240))
    }
}
