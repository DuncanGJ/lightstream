package com.thelightphone.music.cache

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase

@Entity(tableName = "cached_track")
data class CachedTrackEntity(
    @PrimaryKey val trackId: String,
    val path: String,
    val bytes: Long,
    val lastAccessedAt: Long,
)

@Dao
interface CacheDao {
    @Query("SELECT * FROM cached_track WHERE trackId = :id")
    suspend fun get(id: String): CachedTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CachedTrackEntity)

    @Query("UPDATE cached_track SET lastAccessedAt = :t WHERE trackId = :id")
    suspend fun touch(id: String, t: Long)

    @Query("SELECT SUM(bytes) FROM cached_track")
    suspend fun totalBytes(): Long?

    @Query("SELECT * FROM cached_track ORDER BY lastAccessedAt ASC")
    suspend fun lruOrder(): List<CachedTrackEntity>

    @Query("DELETE FROM cached_track WHERE trackId = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM cached_track")
    suspend fun count(): Int

    @Query("SELECT * FROM cached_track")
    suspend fun all(): List<CachedTrackEntity>

    @Query("DELETE FROM cached_track")
    suspend fun clearAll()
}

@Database(entities = [CachedTrackEntity::class], version = 1, exportSchema = false)
abstract class CacheDatabase : RoomDatabase() {
    abstract fun cacheDao(): CacheDao
}
