package com.thelightphone.music.cache

import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.RollingCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

data class CacheUsage(val bytes: Long, val tracks: Int)

/** Where the [TrackCache] downloads from: the Subsonic API in production (ADR-0001). */
fun interface TrackServer {
    /** The whole transcoded audio of [trackId]. */
    suspend fun trackBytes(trackId: String): ByteArray
}

/**
 * The rolling cache (CONTEXT.md): transcoded audio kept on disk under an LRU budget. Playback
 * resolves a track to a local file when cached; [prefetch] fills the upcoming queue window one
 * track at a time (rolling, cancellable) so it never bursts a big download. beets/Navidrome own
 * the library — this is opportunistic and evictable, never pinned offline.
 */
class TrackCache(
    private val dao: CacheDao,
    private val server: TrackServer,
    private val dir: File,
    private val budgetBytes: () -> Long = { DEFAULT_BUDGET_BYTES }, // supplier: Settings-tunable live
    private val now: () -> Long = { System.currentTimeMillis() }, // injectable for deterministic LRU tests
) : RollingCache {
    init {
        dir.mkdirs()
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

    private suspend fun download(trackId: String) {
        val bytes = server.trackBytes(trackId)
        val file = File(dir, "$trackId.mp3")
        file.writeBytes(bytes)
        dao.upsert(CachedTrackEntity(trackId, file.absolutePath, bytes.size.toLong(), now()))
        evictIfNeeded()
    }

    /** Current cache footprint, for the Settings readout. */
    suspend fun usage(): CacheUsage = withContext(Dispatchers.IO) {
        CacheUsage(bytes = dao.totalBytes() ?: 0L, tracks = dao.count())
    }

    /** Delete every cached file and index row (dev/debug reset). */
    suspend fun clear() = withContext(Dispatchers.IO) {
        dao.all().forEach { File(it.path).delete() }
        dao.clearAll()
    }

    private suspend fun evictIfNeeded() {
        val budget = budgetBytes()
        var total = dao.totalBytes() ?: 0L
        if (total <= budget) return
        for (entry in dao.lruOrder()) {
            if (total <= budget) break
            File(entry.path).delete()
            dao.deleteById(entry.trackId)
            total -= entry.bytes
        }
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 500L * 1024 * 1024 // 500 MB
    }
}
