package com.thelightphone.music.app

import com.thelightphone.music.server.ServerCredentials
import com.thelightphone.music.server.ServerKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class MusicServerTest {

    @Test
    fun `each server kind signs in the way its own API does`() = runBlocking {
        val signInPath = ServerKind.entries.associateWith { kind ->
            val engine = MockEngine { respond("") }
            val creds = ServerCredentials(kind, "https://music.example.com", "alice", "sw0rdfish")

            musicServer(creds, HttpClient(engine)) { 256 }.pingError()

            engine.requestHistory.first().url.encodedPath
        }

        assertEquals(
            mapOf(ServerKind.Subsonic to "/rest/ping", ServerKind.Jellyfin to "/Users/AuthenticateByName"),
            signInPath,
        )
    }
}
