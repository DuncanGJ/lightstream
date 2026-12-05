package com.thelightphone.music.cache

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "cached_track")
data class CachedTrackEntity(
    @PrimaryKey val trackId: String,
    val path: String,
    val bytes: Long,
    val lastAccessedAt: Long,
    /** A pinned download (ADR-0007): eviction and "Clear audio cache" skip it. */
    @ColumnInfo(defaultValue = "0") val pinned: Boolean = false,
    /** The pinned track as JSON, so it can be listed with no network. Null on a rolling copy. */
    val track: String? = null,
)

@Dao
interface CacheDao {
    @Query("SELECT * FROM cached_track WHERE trackId = :id")
    suspend fun get(id: String): CachedTrackEntity?

    /** Keeps an existing row, so a prefetch that finishes late cannot unpin a track. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: CachedTrackEntity)

    @Query("UPDATE cached_track SET pinned = 1, track = :track WHERE trackId = :id")
    suspend fun pin(id: String, track: String)

    /** Emits again whenever the set of pinned tracks changes. */
    @Query("SELECT trackId FROM cached_track WHERE pinned = 1")
    fun pinnedIds(): Flow<List<String>>

    /** The stored JSON of every pinned track that has one. A track pinned before version 3 has none. */
    @Query("SELECT track FROM cached_track WHERE pinned = 1 AND track IS NOT NULL")
    fun pinnedTracks(): Flow<List<String>>

    @Query("UPDATE cached_track SET lastAccessedAt = :t WHERE trackId = :id")
    suspend fun touch(id: String, t: Long)

    @Query("SELECT SUM(bytes) FROM cached_track WHERE pinned = 0")
    suspend fun rollingBytes(): Long?

    @Query("SELECT * FROM cached_track WHERE pinned = 0 ORDER BY lastAccessedAt ASC")
    suspend fun rollingLruOrder(): List<CachedTrackEntity>

    @Query("DELETE FROM cached_track WHERE trackId = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM cached_track WHERE pinned = 0")
    suspend fun rollingCount(): Int

    @Query("DELETE FROM cached_track WHERE pinned = 0")
    suspend fun clearRolling()
}

@Database(entities = [CachedTrackEntity::class], version = 3, exportSchema = false)
abstract class CacheDatabase : RoomDatabase() {
    abstract fun cacheDao(): CacheDao

    companion object {
        /** Adds the pinned flag. Every track cached before it stays, as a rolling copy. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_track ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Adds the stored track. Rows from before it keep their copy and have no stored track. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_track ADD COLUMN track TEXT")
            }
        }
    }
}
