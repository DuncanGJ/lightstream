package com.thelightphone.music.server

import com.thelightphone.music.art.CoverServer
import com.thelightphone.music.cache.TrackServer
import com.thelightphone.music.library.LibraryServer

/**
 * One music server of any kind (ADR-0006): everything the tool asks of it. The library, the
 * rolling cache and the album art each see only their own slice; the Session holds the whole.
 */
interface MusicServer : LibraryServer, TrackServer, CoverServer {
    /**
     * Null when the server answers and accepts the sign-in. Otherwise the server's own reason, or
     * [UNREACHABLE] when nothing answered.
     */
    suspend fun pingError(): String?

    /**
     * A URL that plays [trackId] as transcoded audio and carries its own sign-in, so a player that
     * adds no headers can fetch it: the Stream URL contract in CONTEXT.md.
     */
    suspend fun resolveStreamUrl(trackId: String): String

    companion object {
        const val UNREACHABLE = "server unreachable"
        const val STREAM_BITRATE_KBPS = 256
    }
}

/**
 * The kinds of server the tool has a client for (ADR-0006). The constant names are stored in
 * Settings and shown to the user, so renaming one loses the saved choice.
 */
enum class ServerKind { Subsonic, Jellyfin }

/** What the user enters in Settings to reach their server. */
data class ServerCredentials(
    val kind: ServerKind,
    val baseUrl: String,
    val username: String,
    val password: String,
)

/** A request the server answered with a refusal. [message] is fit to show the user. */
class ServerException(message: String) : RuntimeException(message)

/**
 * A scheme-less address makes Ktor treat it as a path on http://localhost, which fails with a
 * baffling cleartext error. Trim it, drop trailing slashes, and default the scheme to https.
 */
fun normaliseBaseUrl(raw: String): String = raw.trim().trimEnd('/').let {
    if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) it else "https://$it"
}

/** Android refuses plain HTTP for the tool, so such an address can never be reached. */
fun isPlainHttp(address: String): Boolean = address.trim().startsWith("http://", ignoreCase = true)
