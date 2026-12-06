package com.thelightphone.music.cache

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** In-memory stand-in for the Room DAO (our own port interface — the one boundary we fake). */
class FakeCacheDao : CacheDao {
    private val rows = MutableStateFlow(emptyMap<String, CachedTrackEntity>())
    private fun rolling() = rows.value.values.filterNot { it.pinned }
    private fun change(id: String, f: (CachedTrackEntity) -> CachedTrackEntity) =
        rows.update { all -> all[id]?.let { all + (id to f(it)) } ?: all }

    override suspend fun get(id: String): CachedTrackEntity? = rows.value[id]
    override suspend fun insertIfAbsent(entity: CachedTrackEntity) = rows.update { mapOf(entity.trackId to entity) + it }
    override suspend fun pin(id: String, track: String, reason: PinReason) =
        change(id) { it.copy(pinned = true, track = track, reason = reason) }
    override fun pinnedIds(): Flow<List<String>> = rows.map { all -> all.values.filter { it.pinned }.map { it.trackId } }
    override fun pinnedTracks(): Flow<List<String>> =
        rows.map { all -> all.values.filter { it.pinned }.mapNotNull { it.track } }
    override suspend fun touch(id: String, t: Long) = change(id) { it.copy(lastAccessedAt = t) }
    override suspend fun rollingBytes(): Long? = rolling().takeIf { it.isNotEmpty() }?.sumOf { it.bytes }
    override suspend fun rollingLruOrder(): List<CachedTrackEntity> = rolling().sortedBy { it.lastAccessedAt }
    override suspend fun deleteById(id: String) = rows.update { it - id }
    override suspend fun rollingCount(): Int = rolling().size
    override suspend fun clearRolling() = rows.update { all -> all.filterValues { it.pinned } }
}
