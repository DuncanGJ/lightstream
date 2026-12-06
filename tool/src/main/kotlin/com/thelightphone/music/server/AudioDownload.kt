package com.thelightphone.music.server

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.jvm.javaio.copyTo
import java.io.File
import java.io.IOException

/**
 * Streams the audio at [url] into [into], so a long track never sits whole in memory.
 *
 * Throws before it writes a byte unless the server answered with audio: an error body must never
 * be cached as a track. Subsonic reports a failed stream as HTTP 200 with a JSON or XML body.
 * Throws when the connection drops midway; [into] then holds part of the track.
 *
 * Reads `rawContent` and checks the close cause and the length because ktor 3.4.2 can end a
 * dropped body without an error: `bodyAsChannel()` loses it, and `copyTo` returns normally.
 */
@OptIn(InternalAPI::class)
internal suspend fun HttpClient.downloadAudio(url: String, into: File) {
    prepareGet(url).execute { response ->
        val subtype = response.contentType()?.contentSubtype
        if (!response.status.isSuccess() || subtype == "json" || subtype == "xml") {
            throw ServerException("stream failed: HTTP ${response.status.value}, ${response.contentType()}")
        }
        val body = response.rawContent
        into.outputStream().use { body.copyTo(it) }
        body.closedCause?.let { throw it }
        val promised = response.contentLength()
        if (promised != null && promised != into.length()) {
            throw IOException("stream cut off: ${into.length()} of $promised bytes")
        }
    }
}
