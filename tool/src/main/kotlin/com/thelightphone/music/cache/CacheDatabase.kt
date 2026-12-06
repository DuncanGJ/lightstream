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
    /** Why a pinned row is on the phone (ADR-0008). It means nothing on a rolling copy. */
    @ColumnInfo(defaultValue = "Own") val reason: PinReason = PinReason.Own,
)

@Dao
interface CacheDao {
    @Query("SELECT * FROM cached_track WHERE trackId = :id")
    suspend fun get(id: String): CachedTrackEntity?

    /** Keeps an existing row, so a prefetch that finishes late cannot unpin a track. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: CachedTrackEntity)

    @Query("UPDATE cached_track SET pinned = 1, track = :track, reason = :reason WHERE trackId = :id")
    suspend fun pin(id: String, track: String, reason: PinReason)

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

/** The record of a downloaded playlist (ADR-0008): a playlist the person downloaded something from. */
@Entity(tableName = "downloaded_playlist")
data class DownloadedPlaylistEntity(
    @PrimaryKey val playlistId: String,
    val name: String,
    /** Its tracks as JSON, in playlist order, so it can be listed and played with no network. */
    val tracks: String,
    /**
     * True when the person downloaded the playlist from its row, false when they only picked
     * songs on its screen. Only a whole playlist downloads songs added on the server.
     */
    @ColumnInfo(defaultValue = "0") val whole: Boolean = false,
    /**
     * Names the server the playlist was last read from, as [com.thelightphone.music.downloads.Downloads]
     * is given it. Empty for a playlist recorded before the column existed.
     */
    @ColumnInfo(defaultValue = "") val server: String = "",
)

@Dao
interface DownloadedPlaylistDao {
    /** Emits again whenever a playlist download is recorded or removed. */
    @Query("SELECT * FROM downloaded_playlist")
    fun all(): Flow<List<DownloadedPlaylistEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DownloadedPlaylistEntity)

    @Query("DELETE FROM downloaded_playlist WHERE playlistId = :id")
    suspend fun delete(id: String)
}

@Database(entities = [CachedTrackEntity::class, DownloadedPlaylistEntity::class], version = 6, exportSchema = false)
abstract class CacheDatabase : RoomDatabase() {
    abstract fun cacheDao(): CacheDao
    abstract fun downloadedPlaylistDao(): DownloadedPlaylistDao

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

        /** Adds the downloaded playlists. Every cached and pinned track stays as it was. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(CREATE_DOWNLOADED_PLAYLIST)
            }
        }

        /** Adds why each pinned track is on the phone. Every track pinned before it is an own download. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_track ADD COLUMN $REASON_COLUMN")
            }
        }

        /**
         * Adds whether a playlist was downloaded as a whole, and which server it belongs to.
         * Every playlist recorded before it counts as hand-picked, so no update downloads a song
         * the person did not ask for, and belongs to no server, so no server's answer removes it.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloaded_playlist ADD COLUMN $WHOLE_COLUMN")
                db.execSQL("ALTER TABLE downloaded_playlist ADD COLUMN $SERVER_COLUMN")
            }
        }

        /** The table as version 4 created it. [WHOLE_COLUMN] and [SERVER_COLUMN] were added to it later. */
        internal const val CREATE_DOWNLOADED_PLAYLIST =
            "CREATE TABLE IF NOT EXISTS `downloaded_playlist` (`playlistId` TEXT NOT NULL, " +
                "`name` TEXT NOT NULL, `tracks` TEXT NOT NULL, PRIMARY KEY(`playlistId`))"

        /** The column as Room declares it on a new install, so a migrated phone matches. */
        internal const val REASON_COLUMN = "`reason` TEXT NOT NULL DEFAULT 'Own'"

        /** The column as Room declares it on a new install, so a migrated phone matches. */
        internal const val WHOLE_COLUMN = "`whole` INTEGER NOT NULL DEFAULT 0"

        /** The column as Room declares it on a new install, so a migrated phone matches. */
        internal const val SERVER_COLUMN = "`server` TEXT NOT NULL DEFAULT ''"
    }
}
