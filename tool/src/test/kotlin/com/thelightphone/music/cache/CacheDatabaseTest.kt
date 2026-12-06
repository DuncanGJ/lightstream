package com.thelightphone.music.cache

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains

// Room compares a migrated table with the entity only when the database opens on a phone.
// The code Room generates from the entity holds the statement it expects, so compare with that.
class CacheDatabaseTest {
    private val generated =
        File("build/generated/ksp/debug/kotlin/com/thelightphone/music/cache/CacheDatabase_Impl.kt").readText()

    @Test
    fun `migration 3 to 4 creates the table Room generates for the playlist entity`() {
        assertContains(generated, CacheDatabase.CREATE_DOWNLOADED_PLAYLIST)
    }

    @Test
    fun `migration 4 to 5 adds the reason column Room generates, with own download as its default`() {
        assertContains(generated, CacheDatabase.REASON_COLUMN)
        assertContains(CacheDatabase.REASON_COLUMN, "DEFAULT '${PinReason.Own.name}'")
    }
}
