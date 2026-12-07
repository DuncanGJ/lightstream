package com.thelightphone.music.jellyfin

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.SearchResults
import com.thelightphone.music.model.Track
import com.thelightphone.music.server.MusicServer
import com.thelightphone.music.server.ServerException
import com.thelightphone.music.server.downloadAudio
import com.thelightphone.music.server.normaliseBaseUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * A minimal Jellyfin client (ADR-0006). Jellyfin signs in once with the user name and password
 * and answers with an access token; every later request carries that token. The token is kept in
 * memory only and fetched again after a restart or when the server stops accepting it.
 *
 * Checked against Jellyfin 12.4: it takes the token in the `Authorization: MediaBrowser` header
 * or the `ApiKey` query parameter, and refuses the older `X-Emby-Token` header and `api_key`
 * parameter. Emby is a different server and is not covered.
 */
class JellyfinClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
    private val http: HttpClient,
    private val bitrateKbps: () -> Int = { MusicServer.STREAM_BITRATE_KBPS },
) : MusicServer {
    private val json = Json { ignoreUnknownKeys = true }
    private val baseUrl = normaliseBaseUrl(baseUrl)

    // Jellyfin lists one session per device id. A stable id per server and user avoids a new
    // session entry on every sign-in, without storing anything.
    private val deviceId = md5("$baseUrl|$username").take(16)
    private val clientHeader = """MediaBrowser Client="LightStream", Device="Light Phone", DeviceId="$deviceId", Version="1""""

    private class SignIn(val token: String, val userId: String)
    private val signInLock = Mutex()
    private var signIn: SignIn? = null

    override suspend fun pingError(): String? = try {
        signInLock.withLock { signIn = null }
        signedIn()
        null
    } catch (e: ServerException) {
        e.message
    } catch (e: Exception) {
        MusicServer.UNREACHABLE
    }

    override suspend fun getArtists(): List<Artist> =
        items("/Artists/AlbumArtists", "SortBy" to "SortName").map { it.toArtist() }

    override suspend fun getAlbums(size: Int, offset: Int): List<Album> =
        items(
            "/Items",
            "IncludeItemTypes" to "MusicAlbum", "Recursive" to "true", "SortBy" to "SortName",
            "Fields" to "ChildCount", "StartIndex" to offset.toString(), "Limit" to size.toString(),
        ).map { it.toAlbum() }

    override suspend fun getArtistAlbums(artistId: String): List<Album> =
        items(
            "/Items",
            "IncludeItemTypes" to "MusicAlbum", "Recursive" to "true", "AlbumArtistIds" to artistId,
            "SortBy" to "ProductionYear,SortName", "Fields" to "ChildCount",
        ).map { it.toAlbum() }

    override suspend fun getAlbumTracks(albumId: String): List<Track> =
        items(
            "/Items",
            "ParentId" to albumId, "IncludeItemTypes" to "Audio",
            "SortBy" to "ParentIndexNumber,IndexNumber,SortName",
        ).map { it.toTrack() }

    override suspend fun getPlaylists(): List<Playlist> =
        items(
            "/Items",
            "IncludeItemTypes" to "Playlist", "Recursive" to "true", "SortBy" to "SortName", "Fields" to "ChildCount",
        ).map { it.toPlaylist() }

    override suspend fun getPlaylistTracks(playlistId: String): List<Track> =
        items("/Playlists/${playlistId.encodeURLParameter()}/Items").filter { it.type == "Audio" }.map { it.toTrack() }

    /** Asked by a list of ids: Jellyfin 12.4 answers `/Items/{id}` for an unknown id with an item that is no song. */
    override suspend fun hasSong(trackId: String): Boolean =
        items("/Items", "Ids" to trackId).singleOrNull()?.type == "Audio"

    override suspend fun search(query: String): SearchResults {
        val found = items(
            "/Items",
            "SearchTerm" to query, "Recursive" to "true", "IncludeItemTypes" to "MusicArtist,MusicAlbum,Audio",
            "Fields" to "ChildCount", "Limit" to SEARCH_LIMIT.toString(),
        )
        return SearchResults(
            artists = found.filter { it.type == "MusicArtist" }.map { it.toArtist() },
            albums = found.filter { it.type == "MusicAlbum" }.map { it.toAlbum() },
            tracks = found.filter { it.type == "Audio" }.map { it.toTrack() },
        )
    }

    override suspend fun getSongs(offset: Int, count: Int): List<Track> =
        items(
            "/Items",
            "IncludeItemTypes" to "Audio", "Recursive" to "true", "SortBy" to "SortName",
            "StartIndex" to offset.toString(), "Limit" to count.toString(), "EnableTotalRecordCount" to "false",
        ).map { it.toTrack() }

    /**
     * Always transcoded to MP3 at the configured bitrate; the token rides in the query.
     *
     * Jellyfin 12.4 serves a finished transcode again to the same device and play session,
     * whatever track or bitrate the request names. Hence one play session per track and bitrate.
     */
    override suspend fun resolveStreamUrl(trackId: String): String {
        val s = signedIn()
        val kbps = bitrateKbps()
        val track = trackId.encodeURLParameter()
        return "$baseUrl/Audio/$track/stream.mp3?audioCodec=mp3&audioBitRate=${kbps * 1000}" +
            "&deviceId=$deviceId&playSessionId=$track-$kbps&ApiKey=${s.token.encodeURLParameter()}"
    }

    override suspend fun downloadTrack(trackId: String, into: File) =
        http.downloadAudio(resolveStreamUrl(trackId), into)

    override suspend fun coverBytes(coverArtId: String, sizePx: Int): ByteArray? {
        val response = authed { token ->
            http.get("$baseUrl/Items/${coverArtId.encodeURLParameter()}/Images/Primary?fillWidth=$sizePx&fillHeight=$sizePx&quality=90") {
                header(HttpHeaders.Authorization, tokenHeader(token))
            }
        }
        return if (response.status.isSuccess()) response.body<ByteArray>() else null
    }

    // --- internals ---------------------------------------------------------

    private suspend fun items(path: String, vararg params: Pair<String, String>): List<JfItem> = withContext(Dispatchers.IO) {
        val response = authed { token ->
            val query = (listOf("userId" to signedIn().userId) + params)
                .joinToString("&") { (k, v) -> "$k=${v.encodeURLParameter()}" }
            http.get("$baseUrl$path?$query") { header(HttpHeaders.Authorization, tokenHeader(token)) }
        }
        if (!response.status.isSuccess()) throw ServerException("Jellyfin '$path' failed: HTTP ${response.status.value}")
        json.decodeFromString(JfItems.serializer(), response.bodyAsText()).items
    }

    /** Runs [call] with the token; when the server no longer accepts it, signs in again and retries once. */
    private suspend fun authed(call: suspend (token: String) -> HttpResponse): HttpResponse {
        val first = call(signedIn().token)
        if (first.status != HttpStatusCode.Unauthorized) return first
        signInLock.withLock { signIn = null }
        return call(signedIn().token)
    }

    private suspend fun signedIn(): SignIn = signInLock.withLock {
        signIn ?: withContext(Dispatchers.IO) {
            val response = http.post("$baseUrl/Users/AuthenticateByName") {
                header(HttpHeaders.Authorization, clientHeader)
                setBody(
                    TextContent(
                        buildJsonObject { put("Username", username); put("Pw", password) }.toString(),
                        ContentType.Application.Json,
                    ),
                )
            }
            if (response.status == HttpStatusCode.Unauthorized) throw ServerException("Wrong username or password.")
            if (!response.status.isSuccess()) throw ServerException("Sign-in failed: HTTP ${response.status.value}")
            val result = json.decodeFromString(JfAuthResult.serializer(), response.bodyAsText())
            SignIn(result.accessToken, result.user.id)
        }.also { signIn = it }
    }

    private fun tokenHeader(token: String) = """MediaBrowser Token="$token""""

    private fun md5(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    companion object {
        private const val SEARCH_LIMIT = 60
    }
}
