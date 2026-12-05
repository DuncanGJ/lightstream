package com.thelightphone.music.cache

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** A server that answers every track with [body] and records which ids were asked for. */
class FakeTrackServer(private val body: String = "12345678") : TrackServer {
    val requested = CopyOnWriteArrayList<String>()

    /** While true every request fails, as it does with the network off. */
    var offline = false

    override suspend fun trackBytes(trackId: String): ByteArray {
        requested.add(trackId)
        if (offline) throw IOException("offline")
        return body.toByteArray()
    }
}
