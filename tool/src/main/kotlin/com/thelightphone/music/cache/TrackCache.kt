package com.thelightphone.music.cache

import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.RollingCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URLEncoder

data class CacheUsage(val bytes: Long, val tracks: Int)

/** Where a track stands as a pinned download (CONTEXT.md). */
enum class PinState { NotDownloaded, Downloading, Downloaded }

/**
 * Why a pinned download is on the phone (ADR-0008). Removing a playlist's download deletes its
 * [Playlist] songs and never an [Own] one. The index stores the name, so renaming a value needs a
 * migration.
 */
enum class PinReason {
    /** The person asked for the track outside a playlist, or for its album or its artist. */
    Own,

    /** The person asked for the track from a playlist: by its row, or by the track's row on its screen. */
    Playlist,
}

/** Where the [TrackCache] downloads from: a `MusicServer` in production (ADR-0006). */
fun interface TrackServer {
    /**
     * Writes the whole transcoded audio of [trackId] to [into]. Throws when the server refuses or
     * the connection drops; [into] may then hold part of the track, and the caller discards it.
     */
    suspend fun downloadTrack(trackId: String, into: File)
}

/**
 * The rolling cache (CONTEXT.md): transcoded audio kept on disk under an LRU budget. Playback
 * resolves a track to a local file when cached; [prefetch] fills the upcoming queue window one
 * track at a time (rolling, cancellable) so it never bursts a big download.
 *
 * It also holds the pinned downloads (ADR-0007): copies the person asked for with [pin]. They sit
 * in the same folder and index, so playback finds both kinds the same way, but the budget,
 * eviction, [usage] and [clear] see only the unpinned rows.
 */
class TrackCache(
    private val dao: CacheDao,
    private val server: TrackServer,
    private val dir: File,
    private val budgetBytes: () -> Long = { DEFAULT_BUDGET_BYTES }, // supplier: Settings-tunable live
    private val now: () -> Long = { System.currentTimeMillis() }, // injectable for deterministic LRU tests
) : RollingCache {
    /**
     * Tracks whose pin was asked for and has not failed. A finished pin stays here, so a track
     * never reads as not downloaded between the end of its download and the index reporting it.
     */
    private val pinAsked = MutableStateFlow(emptySet<String>())

    /** The state of every track that is not [PinState.NotDownloaded]. */
    val pinStates: Flow<Map<String, PinState>> = combine(dao.pinnedIds(), pinAsked) { pinned, asked ->
        asked.associateWith { PinState.Downloading } + pinned.associateWith { PinState.Downloaded }
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Every pinned track by title, read from the index alone, so it works with no network. A
     * track pinned before the index stored tracks (ADR-0007) is left out until it is pinned again.
     */
    val pinnedTracks: Flow<List<Track>> = dao.pinnedTracks().map { rows ->
        rows.mapNotNull { runCatching { json.decodeFromString(Track.serializer(), it) }.getOrNull() }
            .sortedBy { it.title.lowercase() }
    }

    init {
        dir.mkdirs()
        synchronized(running) {
            dir.listFiles()?.filter { it.name.endsWith(PART_SUFFIX) && it !in running }?.forEach { it.delete() }
        }
    }

    /** Absolute path of the cached file for [trackId], or null if not cached (self-heals stale rows). */
    override suspend fun localPath(trackId: String): String? = withContext(Dispatchers.IO) {
        val entry = dao.get(trackId) ?: return@withContext null
        val file = File(entry.path)
        if (file.exists()) {
            file.absolutePath
        } else {
            dao.deleteById(trackId)
            null
        }
    }

    /** Mark [trackId] as most-recently-used (drives LRU eviction). */
    override suspend fun touch(trackId: String) = withContext(Dispatchers.IO) {
        dao.touch(trackId, now())
    }

    /** Download any of [tracks] not already cached, one at a time; stops early if cancelled. */
    override suspend fun prefetch(tracks: List<Track>) = withContext(Dispatchers.IO) {
        for (track in tracks) {
            if (!isActive) break
            if (dao.get(track.id) != null) continue
            runCatching { download(track.id) }
        }
    }

    /**
     * Keep [track] until [unpin]: download it unless a copy is already cached, then mark it.
     * A pinned download that is already [PinReason.Own] stays so, whatever [reason] says; any
     * other copy takes [reason].
     * Throws what the download threw, and then the track is as it was before the call.
     * An [unpin] of the track while this runs wins: the copy is deleted when the download ends.
     */
    suspend fun pin(track: Track, reason: PinReason = PinReason.Own) = withContext(Dispatchers.IO) {
        pinAsked.update { it + track.id }
        try {
            val cached = localPath(track.id) != null
            val kept = if (cached && pinReason(track.id) == PinReason.Own) PinReason.Own else reason
            if (!cached) download(track.id, pinned = true)
            dao.pin(track.id, json.encodeToString(Track.serializer(), track), kept)
            if (track.id !in pinAsked.value) unpin(track.id)
        } catch (e: Throwable) {
            pinAsked.update { it - track.id }
            throw e
        }
    }

    /** Why [trackId] is a pinned download, or null when it is not one. */
    suspend fun pinReason(trackId: String): PinReason? = withContext(Dispatchers.IO) {
        dao.get(trackId)?.takeIf { it.pinned }?.reason
    }

    /**
     * Delete the pinned copy of [trackId] and its reason with it. It does not go back to being a
     * rolling copy.
     */
    suspend fun unpin(trackId: String) = withContext(Dispatchers.IO) {
        pinAsked.update { it - trackId }
        val entry = dao.get(trackId) ?: return@withContext
        File(entry.path).delete()
        dao.deleteById(trackId)
    }

    /** Writes beside the target and renames, so a failed write never leaves half a track. */
    private suspend fun download(trackId: String, pinned: Boolean = false) {
        val file = File(dir, fileNameFor(trackId))
        val part = synchronized(running) { File.createTempFile("download", PART_SUFFIX, dir).also { running += it } }
        try {
            server.downloadTrack(trackId, part)
            if (!part.renameTo(file)) throw IOException("could not save track $trackId")
        } finally {
            part.delete()
            synchronized(running) { running -= part }
        }
        dao.insertIfAbsent(CachedTrackEntity(trackId, file.absolutePath, file.length(), now(), pinned))
        evictIfNeeded()
    }

    /**
     * An id of letters, digits, `.`, `_` and `-` is its own file name, so copies saved under the
     * bare id are still found. Any other character is escaped, which keeps the file in [dir] and
     * gives two ids two files. The cover names of `AlbumArt` map every such character to `_`,
     * which would give `a/b` and `a_b` one file.
     */
    private fun fileNameFor(trackId: String) = URLEncoder.encode(trackId, "UTF-8") + ".mp3"

    /** The rolling copies' footprint, for the Settings readout. Pinned downloads are not counted. */
    suspend fun usage(): CacheUsage = withContext(Dispatchers.IO) {
        CacheUsage(bytes = dao.rollingBytes() ?: 0L, tracks = dao.rollingCount())
    }

    /** Delete every rolling copy and its index row. Pinned downloads stay. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        dao.rollingLruOrder().forEach { File(it.path).delete() }
        dao.clearRolling()
    }

    private suspend fun evictIfNeeded() {
        val budget = budgetBytes()
        var total = dao.rollingBytes() ?: 0L
        if (total <= budget) return
        for (entry in dao.rollingLruOrder()) {
            if (total <= budget) break
            File(entry.path).delete()
            dao.deleteById(entry.trackId)
            total -= entry.bytes
        }
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 500L * 1024 * 1024 // 500 MB

        private const val PART_SUFFIX = ".part"

        /**
         * The temporary files of the downloads in flight, in every cache of the process. A cache
         * that starts deletes the temporary files a closed tool left behind, and an earlier cache
         * of the same folder may still be downloading.
         */
        private val running = HashSet<File>()
    }
}
