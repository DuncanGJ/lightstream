package com.thelightphone.music.art

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The platform half of album art: image bytes ↔ luminance. Android-backed in production, faked in tests. */
interface ArtCodec {
    /** Decode an encoded image (whatever the server sent) to 8-bit luminance, or null if it isn't one. */
    fun decode(bytes: ByteArray): Gray?
    /** Encode a luminance image as PNG — lossless, so the dither pattern is stored exactly. */
    fun encodePng(image: Gray): ByteArray
}

/** Where [AlbumArt] gets covers from: a `MusicServer` in production (ADR-0006). */
fun interface CoverServer {
    /** The encoded cover, server-resized to a [sizePx] square, or null if the server has none. */
    suspend fun coverBytes(coverArtId: String, sizePx: Int): ByteArray?
}

/**
 * Album art for Now Playing (ADR-0005): one `getCoverArt` fetch per cover id, server-resized to
 * [ART_SIZE_PX], turned into the dithered iPod look once, and kept as a small PNG under [dir].
 * Nothing is ever re-dithered; a cover seen once is available offline. Failures (no art, server
 * error, unreachable server, undecodable body) are simply "no art" and leave nothing on disk, so a later attempt retries.
 */
class AlbumArt(
    private val server: CoverServer,
    private val dir: File,
    private val codec: ArtCodec,
) {
    /** Covers already produced this session, so Now Playing never waits on disk for the current one. */
    private val memory = HashMap<String, ByteArray>()

    suspend fun png(coverArtId: String): ByteArray? = withContext(Dispatchers.IO) {
        synchronized(memory) { memory[coverArtId] }?.let { return@withContext it }
        val png = produceOrNull(coverArtId)
        png?.also { synchronized(memory) { memory[coverArtId] = it } }
    }

    /** Fetch and dither ahead of need (the track that just started, the one after it). */
    suspend fun warm(coverArtId: String) { png(coverArtId) }

    /**
     * Any failure is "no art", a refused sign-in as much as an unreachable server. Art is warmed
     * from an app-wide job and from Now Playing, neither of which has a handler: an exception
     * thrown here ends the process.
     */
    private suspend fun produceOrNull(coverArtId: String): ByteArray? = try {
        produce(coverArtId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun produce(coverArtId: String): ByteArray? {
        val file = File(dir, fileNameFor(coverArtId))
        if (file.exists()) return file.readBytes()
        val bytes = server.coverBytes(coverArtId, ART_SIZE_PX) ?: return null
        val gray = codec.decode(bytes) ?: return null
        val png = codec.encodePng(dither(autocontrast(gray)))
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(png)
        if (!tmp.renameTo(file)) tmp.delete()
        return png
    }

    /**
     * Put the covers of [coverArtIds] on disk, for downloaded tracks: such a track may first play
     * with no network. A cover that fails is skipped, so a later call retries it.
     */
    suspend fun store(coverArtIds: Collection<String>) = withContext(Dispatchers.IO) {
        coverArtIds.forEach { id ->
            if (!File(dir, fileNameFor(id)).exists()) produceOrNull(id)
        }
    }

    /** Forget every stored cover except [keep] (Settings → clear metadata cache). */
    fun clear(keep: Set<String> = emptySet()) {
        val kept = keep.map(::fileNameFor)
        synchronized(memory) { memory.clear() }
        dir.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    private fun fileNameFor(id: String) = id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png"

    companion object {
        /** The square the server is asked for and the dither runs at; shown at [ART_DISPLAY_SCALE]× device pixels. */
        const val ART_SIZE_PX = 240
        /** Nearest-neighbour upscale on screen, so each dither dot is a visible 2×2 block. */
        const val ART_DISPLAY_SCALE = 2
    }
}
