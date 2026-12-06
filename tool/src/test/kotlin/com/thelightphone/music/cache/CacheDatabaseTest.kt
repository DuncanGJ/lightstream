package com.thelightphone.music.cache

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains

class CacheDatabaseTest {

    // Room compares a migrated table with the entity only when the database opens on a phone.
    // The code Room generates from the entity holds the statement it expects, so compare with that.
    @Test
    fun `migration 3 to 4 creates the table Room generates for the playlist entity`() {
        val generated = File("build/generated/ksp/debug/kotlin/com/thelightphone/music/cache/CacheDatabase_Impl.kt")

        assertContains(generated.readText(), CacheDatabase.CREATE_DOWNLOADED_PLAYLIST)
    }
}
