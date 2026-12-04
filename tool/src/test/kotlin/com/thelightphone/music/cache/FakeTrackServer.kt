package com.thelightphone.music.cache

import java.util.concurrent.CopyOnWriteArrayList

/** A server that answers every track with [body] and records which ids were asked for. */
class FakeTrackServer(private val body: String = "12345678") : TrackServer {
    val requested = CopyOnWriteArrayList<String>()

    override suspend fun trackBytes(trackId: String): ByteArray {
        requested.add(trackId)
        return body.toByteArray()
    }
}
