package com.thelightphone.music.cache

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

// Room compares a migrated table with the entity only when the database opens on a phone.
// The code Room generates from the entity holds the statement it expects, so compare with that.
class CacheDatabaseTest {
    private val generated =
        File("build/generated/ksp/debug/kotlin/com/thelightphone/music/cache/CacheDatabase_Impl.kt").readText()

    @Test
    fun `migrations 3 to 4 and 5 to 6 make the table Room generates for the playlist entity`() {
        val migrated = CacheDatabase.CREATE_DOWNLOADED_PLAYLIST
            .replace(", PRIMARY KEY", ", ${CacheDatabase.WHOLE_COLUMN}, ${CacheDatabase.SERVER_COLUMN}, PRIMARY KEY")
        assertContains(generated, migrated)
    }

    @Test
    fun `a playlist recorded before migration 5 to 6 counts as hand-picked`() {
        assertContains(CacheDatabase.WHOLE_COLUMN, "DEFAULT 0")
        assertEquals(false, DownloadedPlaylistEntity("pl1", "Mix", "[]").whole)
    }

    @Test
    fun `migration 4 to 5 adds the reason column Room generates, with own download as its default`() {
        assertContains(generated, CacheDatabase.REASON_COLUMN)
        assertContains(CacheDatabase.REASON_COLUMN, "DEFAULT '${PinReason.Own.name}'")
    }
}
