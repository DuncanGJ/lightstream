package com.thelightphone.music.app

import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.music.server.ServerKind
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DataStoreSettingsTest {

    @Test
    fun `saved credentials load back identically`() = runBlocking {
        val store = FakeDataStore()
        val creds = ServerCredentials(ServerKind.Jellyfin, "https://music.example.com", "alice", "sw0rdfish")

        DataStoreSettings(store).saveCredentials(creds)

        assertEquals(creds, DataStoreSettings(store).loadCredentials())
    }

    @Test
    fun `credentials saved before the server type existed load as Subsonic`() = runBlocking {
        val store = FakeDataStore()
        store.edit {
            it[stringPreferencesKey("subsonic_base_url")] = "https://music.example.com"
            it[stringPreferencesKey("subsonic_username")] = "alice"
            it[stringPreferencesKey("subsonic_password")] = "sw0rdfish"
        }

        assertEquals(
            ServerCredentials(ServerKind.Subsonic, "https://music.example.com", "alice", "sw0rdfish"),
            DataStoreSettings(store).loadCredentials(),
        )
    }

    @Test
    fun `load returns null until credentials are complete`() = runBlocking {
        assertNull(DataStoreSettings(FakeDataStore()).loadCredentials(), "no stored creds must mean not configured")
    }

    @Test
    fun `tunables round-trip and default sensibly`() = runBlocking {
        val store = FakeDataStore()

        assertEquals(Tunables(cacheBudgetMb = 500, prefetchDepth = 15, streamBitrateKbps = 256), DataStoreSettings(store).loadTunables())

        val custom = Tunables(cacheBudgetMb = 1000, prefetchDepth = 5, streamBitrateKbps = 128)
        DataStoreSettings(store).saveTunables(custom)
        assertEquals(custom, DataStoreSettings(store).loadTunables())
    }

    @Test
    fun `queued flash duration round-trips and defaults to 800ms`() = runBlocking {
        val store = FakeDataStore()

        assertEquals(800L, DataStoreSettings(store).loadQueuedFlashMs())

        DataStoreSettings(store).saveQueuedFlashMs(400L)
        assertEquals(400L, DataStoreSettings(store).loadQueuedFlashMs())
    }
}
