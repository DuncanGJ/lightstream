package com.thelightphone.music.cache

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** An in-memory downloaded playlists table. */
class FakeDownloadedPlaylistDao : DownloadedPlaylistDao {
    private val rows = MutableStateFlow(emptyMap<String, DownloadedPlaylistEntity>())
    override fun all(): Flow<List<DownloadedPlaylistEntity>> = rows.map { it.values.toList() }
    override suspend fun upsert(entity: DownloadedPlaylistEntity) = rows.update { it + (entity.playlistId to entity) }
    override suspend fun delete(id: String) = rows.update { it - id }
}
