package com.thelightphone.music.jellyfin

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The Jellyfin wire shape, only the fields the tool reads. Jellyfin names its JSON fields in
// PascalCase.

@Serializable
internal data class JfAuthResult(
    @SerialName("AccessToken") val accessToken: String,
    @SerialName("User") val user: JfUser,
)

@Serializable
internal data class JfUser(@SerialName("Id") val id: String)

@Serializable
internal data class JfItems(@SerialName("Items") val items: List<JfItem> = emptyList())

@Serializable
internal data class JfNamed(
    @SerialName("Id") val id: String,
    @SerialName("Name") val name: String = "",
)

@Serializable
internal data class JfItem(
    @SerialName("Id") val id: String,
    @SerialName("Name") val name: String = "",
    @SerialName("Type") val type: String = "",
    @SerialName("Album") val album: String? = null,
    @SerialName("AlbumId") val albumId: String? = null,
    @SerialName("AlbumArtist") val albumArtist: String? = null,
    @SerialName("AlbumArtists") val albumArtists: List<JfNamed> = emptyList(),
    @SerialName("Artists") val artists: List<String> = emptyList(),
    @SerialName("IndexNumber") val indexNumber: Int? = null,
    /** Length in 100 ns ticks. */
    @SerialName("RunTimeTicks") val runTimeTicks: Long? = null,
    @SerialName("ProductionYear") val productionYear: Int? = null,
    @SerialName("ChildCount") val childCount: Int? = null,
    @SerialName("AlbumPrimaryImageTag") val albumPrimaryImageTag: String? = null,
    @SerialName("ImageTags") val imageTags: Map<String, String> = emptyMap(),
) {
    // Jellyfin has no cheap album count per artist; nothing in the tool reads it.
    fun toArtist() = Artist(id, name, albumCount = 0)

    fun toAlbum() = Album(
        id = id,
        name = name,
        artist = albumArtist ?: albumArtists.firstOrNull()?.name,
        artistId = albumArtists.firstOrNull()?.id,
        year = productionYear,
        songCount = childCount ?: 0,
    )

    fun toTrack() = Track(
        id = id,
        title = name,
        artist = artists.firstOrNull() ?: albumArtist,
        album = album,
        albumId = albumId,
        trackNumber = indexNumber,
        durationSec = runTimeTicks?.let { (it / TICKS_PER_SECOND).toInt() },
        // The album's picture when it has one, else the track's own embedded picture.
        coverArt = albumId?.takeIf { albumPrimaryImageTag != null } ?: id.takeIf { "Primary" in imageTags },
    )

    fun toPlaylist() = Playlist(id, name, songCount = childCount ?: 0)

    private companion object {
        const val TICKS_PER_SECOND = 10_000_000L
    }
}
