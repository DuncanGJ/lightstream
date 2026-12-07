package com.thelightphone.music.art

import com.thelightphone.music.server.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Stands in for the Android bitmap codec: "decodes" any 4+ byte body to a 2×2 gray, "encodes" as the raw pixels. */
private class FakeCodec : ArtCodec {
    override fun decode(bytes: ByteArray): Gray? =
        if (bytes.size < 4) null else Gray(2, 2, IntArray(4) { bytes[it].toInt() and 0xFF })
    override fun encodePng(image: Gray): ByteArray = ByteArray(image.pixels.size) { image.pixels[it].toByte() }
}

/** [body] is what the server sends for any cover; null is a server with no art for it. */
private class Fixture(
    body: ByteArray? = byteArrayOf(0, 0, -1, -1),
    var unreachable: Boolean = false,
    failure: Exception = IOException("unreachable"),
) {
    /** Every cover asked of the server, as (id, size). */
    val requests = mutableListOf<Pair<String, Int>>()
    val dir = createTempDirectory("art-test").toFile()
    val art = AlbumArt(
        { id, size ->
            if (unreachable) throw failure
            requests.add(id to size)
            body
        },
        dir,
        FakeCodec(),
    )
}

class AlbumArtTest {

    @Test
    fun `the cover is fetched once, dithered, and stored for next time`() = runBlocking {
        val f = Fixture()

        val first = assertNotNull(f.art.png("al1"))
        val second = assertNotNull(f.art.png("al1"))

        assertContentEquals(first, second)
        assertEquals(listOf("al1" to AlbumArt.ART_SIZE_PX), f.requests, "second call must come from disk")
        assertTrue(f.dir.resolve("al1.png").exists())
        Unit
    }

    @Test
    fun `a stored cover is already processed - black stays black, white stays white`() = runBlocking {
        val f = Fixture(body = byteArrayOf(0, 0, -1, -1)) // two black, two white pixels

        val png = assertNotNull(f.art.png("al1"))

        assertContentEquals(byteArrayOf(0, 0, -1, -1), png, "the fake codec stores raw pixels; dither must keep the extremes")
        Unit
    }

    @Test
    fun `a server error yields no art and leaves nothing on disk`() = runBlocking {
        val f = Fixture(body = null)

        assertNull(f.art.png("missing"))
        assertTrue(f.dir.listFiles().isNullOrEmpty())
        Unit
    }

    @Test
    fun `an undecodable body yields no art`() = runBlocking {
        val f = Fixture(body = byteArrayOf(1))

        assertNull(f.art.png("al1"))
        Unit
    }

    @Test
    fun `an unreachable server yields no art instead of throwing, and a later attempt retries`() = runBlocking {
        val f = Fixture(unreachable = true)

        assertNull(f.art.png("al1"), "art is warmed from an app-wide job; a throw there ends the process")
        assertTrue(f.dir.listFiles().isNullOrEmpty())

        f.unreachable = false
        assertNotNull(f.art.png("al1"))
        Unit
    }

    @Test
    fun `a cover produced this session is served from memory even if its file is gone`() = runBlocking {
        val f = Fixture()
        val first = assertNotNull(f.art.png("al1"))
        f.dir.resolve("al1.png").delete()

        val again = assertNotNull(f.art.png("al1"))

        assertContentEquals(first, again)
        assertEquals(1, f.requests.size, "no refetch")
        Unit
    }

    @Test
    fun `storing covers fetches only the ones not on disk`() = runBlocking {
        val f = Fixture()
        f.art.png("al1")

        f.art.store(listOf("al1", "al2"))

        assertEquals(listOf("al1", "al2"), f.requests.map { it.first })
        assertTrue(f.dir.resolve("al2.png").exists())
    }

    @Test
    fun `storing covers with no network skips them, and a later call fetches them`() = runBlocking {
        val f = Fixture(unreachable = true)

        f.art.store(listOf("al1"))
        assertTrue(f.dir.listFiles().isNullOrEmpty())

        f.unreachable = false
        f.art.store(listOf("al1"))
        assertTrue(f.dir.resolve("al1.png").exists())
    }

    @Test
    fun `a refused sign-in yields no art instead of throwing, and a later attempt retries`() = runBlocking {
        val f = Fixture(unreachable = true, failure = ServerException("sign-in refused"))

        assertNull(f.art.png("al1"))
        f.art.store(listOf("al1"))
        assertTrue(f.dir.listFiles().isNullOrEmpty())

        f.unreachable = false
        assertNotNull(f.art.png("al1"))
        Unit
    }

    @Test
    fun `cancellation is not swallowed as a missing cover`() = runBlocking<Unit> {
        val f = Fixture(unreachable = true, failure = CancellationException("cancelled"))

        assertFailsWith<CancellationException> { f.art.png("al1") }
        assertFailsWith<CancellationException> { f.art.store(listOf("al1")) }
    }

    @Test
    fun `clearing keeps the covers it is told to keep`() = runBlocking {
        val f = Fixture()
        f.art.store(listOf("al1", "al2"))

        f.art.clear(keep = setOf("al2"))

        assertEquals(listOf("al2.png"), f.dir.listFiles()!!.map { it.name })
    }
}
