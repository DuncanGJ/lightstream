package com.thelightphone.music.downloads

import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Track

/**
 * The albums that have at least one pinned track (ADR-0007), by name. The stored tracks alone
 * decide which albums appear, so the list is right with no network. [known] is the Library's
 * album list, which may be empty: an album in it keeps its artist id, year and song count, and
 * any other album is built from its tracks and counts as fully downloaded.
 */
fun downloadedAlbums(pinned: List<Track>, known: List<Album>): List<Album> {
    val knownById = known.associateBy { it.id }
    return pinned.filter { it.albumId != null }.groupBy { it.albumId!! }.map { (id, tracks) ->
        val first = tracks.first()
        knownById[id] ?: Album(id, first.album ?: "Unknown album", first.artist, artistId = null, year = null, songCount = tracks.size)
    }.sortedBy { it.name.lowercase() }
}

/** What puts albums under one artist row: the artist id when the Library gave one, else the name. */
val Album.artistKey: String? get() = artistId ?: artist

/**
 * The artists of [albums], by name. An artist's id is its [artistKey].
 *
 * shortcut: an artist with one album from the Library and one built from tracks shows as two
 * rows. Store the artist id with each pinned track if that is seen.
 */
fun downloadedArtists(albums: List<Album>): List<Artist> =
    albums.filter { it.artistKey != null }.groupBy { it.artistKey!! }.map { (key, of) ->
        Artist(key, of.first().artist ?: "Unknown artist", albumCount = of.size)
    }.sortedBy { it.name.lowercase() }
