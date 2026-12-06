package com.thelightphone.music.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.thelightphone.music.app.MusicApp
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Album
import com.thelightphone.music.model.Artist
import com.thelightphone.music.model.Playlist
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.Player
import com.thelightphone.music.queue.ListSource
import com.thelightphone.music.queue.ShuffledSource
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch

/** Where tapping an artist should go — decided on the freshest available album list. */
sealed interface ArtistDestination {
    /** The artist has exactly one album: skip the album level, open its tracks directly. */
    data class SingleAlbum(val album: Album) : ArtistDestination
    data class Albums(val artist: Artist) : ArtistDestination
}

/**
 * Collects into [into]. [loaded] turns true at the first value, or when the flow ends without one
 * (offline with nothing cached), so a screen can tell "still loading" from "empty".
 */
private suspend fun <T> Flow<T>.collectInto(into: MutableStateFlow<T>, loaded: MutableStateFlow<Boolean>) =
    onCompletion { loaded.value = true }.collect {
        into.value = it
        loaded.value = true
    }

class ArtistsViewModel(private val library: LibraryRepository) : LightViewModel<Unit>() {
    private val _artists = MutableStateFlow<List<Artist>>(emptyList())
    val artists: StateFlow<List<Artist>> = _artists.asStateFlow()
    private val _filter = MutableStateFlow("")
    val filter: StateFlow<String> = _filter.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    // The albums each artist's download state is read from: one cached list, not a call per row.
    private val _albumsByArtist = MutableStateFlow<Map<String, List<Album>>>(emptyMap())
    val albumsByArtist: StateFlow<Map<String, List<Album>>> = _albumsByArtist.asStateFlow()

    init {
        viewModelScope.launch {
            library.artists().collectInto(_artists, _loaded)
        }
        viewModelScope.launch {
            library.albums().collect { all ->
                _albumsByArtist.value = all.filter { it.artistId != null }.groupBy { it.artistId!! }
            }
        }
    }

    fun setFilter(value: String) { _filter.value = value }

    /**
     * Decide the tap-through on [LibraryRepository.artistAlbumsNow] — never the stale-while-
     * revalidate cache, whose first emission could hide an artist's newly-added second album.
     */
    suspend fun destinationFor(artist: Artist): ArtistDestination {
        val only = library.artistAlbumsNow(artist.id)?.singleOrNull()
        return if (only != null) ArtistDestination.SingleAlbum(only) else ArtistDestination.Albums(artist)
    }
}

class ArtistsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, ArtistsViewModel>(sealedActivity) {

    private val listState = retainedListState()

    override val viewModelClass: Class<ArtistsViewModel>
        get() = ArtistsViewModel::class.java

    override fun createViewModel() = ArtistsViewModel(MusicApp.requireSession().library)

    @Composable
    override fun Content() {
        val artists by viewModel.artists.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val albumsByArtist by viewModel.albumsByArtist.collectAsState()
        val groupPins by MusicApp.groupPins.collectAsState()
        val scope = rememberCoroutineScope()
        val shown = if (filter.isBlank()) artists else artists.filter { it.name.contains(filter, ignoreCase = true) }

        // Decided at tap time, not on compose, so back-navigation doesn't bounce forward again.
        fun openArtist(artist: Artist) {
            scope.launch {
                when (val dest = viewModel.destinationFor(artist)) {
                    is ArtistDestination.SingleAlbum ->
                        navigateTo({ TrackListScreen(it, dest.album.name, TrackListRequest.Album(dest.album.id)) })
                    is ArtistDestination.Albums ->
                        navigateTo({ AlbumListScreen(it, dest.artist.name, dest.artist.id) })
                }
            }
        }

        MusicScaffold(
            title = if (filter.isBlank()) "Artists" else "Artists · $filter",
            onBack = { goBack() },
            onSearch = { openTextEntry("Filter Artists", filter) { viewModel.setFilter(it) } },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            when {
                !loaded -> StatusLine("Loading…")
                shown.isEmpty() -> StatusLine("No artists.")
                else -> LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    items(shown) { artist ->
                        val albums = albumsByArtist[artist.id].orEmpty()
                        SwipeRow(
                            key = "artist/${artist.id}",
                            state = groupPins.artist(artist, albums),
                            onPin = { MusicApp.pinArtist(artist) },
                            onUnpin = { MusicApp.unpinAlbums(albums) },
                            onClick = { openArtist(artist) },
                        ) {
                            LightText(artist.name, variant = LightTextVariant.Subheading)
                        }
                    }
                }
            }
        }
    }
}

class AlbumListViewModel(
    library: LibraryRepository,
    artistId: String?,
) : LightViewModel<Unit>() {
    private val _albums = MutableStateFlow<List<Album>>(emptyList())
    val albums: StateFlow<List<Album>> = _albums.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()
    private val _filter = MutableStateFlow("")
    val filter: StateFlow<String> = _filter.asStateFlow()

    init {
        viewModelScope.launch {
            val albums = if (artistId == null) library.albums() else library.artistAlbums(artistId)
            albums.collectInto(_albums, _loaded)
        }
    }

    fun setFilter(value: String) { _filter.value = value }
}

class AlbumListScreen(
    sealedActivity: SealedLightActivity,
    private val title: String,
    private val artistId: String?,
) : LightScreen<Unit, AlbumListViewModel>(sealedActivity) {

    private val listState = retainedListState()

    override val viewModelClass: Class<AlbumListViewModel>
        get() = AlbumListViewModel::class.java

    override fun createViewModel() = AlbumListViewModel(MusicApp.requireSession().library, artistId)

    @Composable
    override fun Content() {
        val albums by viewModel.albums.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val groupPins by MusicApp.groupPins.collectAsState()
        val shown = if (filter.isBlank()) albums else albums.filter { it.name.contains(filter, ignoreCase = true) }

        MusicScaffold(
            title = title,
            onBack = { goBack() },
            onSearch = { openTextEntry("Filter Albums", filter) { viewModel.setFilter(it) } },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            if (!loaded) StatusLine("Loading…") else if (shown.isEmpty()) StatusLine("No albums.")
            else LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(shown) { album ->
                    SwipeRow(
                        key = "album/${album.id}",
                        state = groupPins.album(album),
                        onPin = { MusicApp.pinAlbum(album) },
                        onUnpin = { MusicApp.unpinAlbums(listOf(album)) },
                        onClick = { navigateTo({ TrackListScreen(it, album.name, TrackListRequest.Album(album.id)) }) },
                    ) {
                        Column {
                            LightText(album.name, variant = LightTextVariant.Copy, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            album.artist?.let { LightText(it, variant = LightTextVariant.Detail, lighten = true) }
                        }
                    }
                }
            }
        }
    }
}

sealed interface TrackListRequest {
    data class Album(val id: String) : TrackListRequest
    data class PlaylistTracks(val id: String) : TrackListRequest
}

class TrackListViewModel(
    library: LibraryRepository,
    private val player: Player,
    private val title: String,
    request: TrackListRequest,
) : LightViewModel<Unit>() {
    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    init {
        viewModelScope.launch {
            val flow = when (request) {
                is TrackListRequest.Album -> library.albumTracks(request.id)
                is TrackListRequest.PlaylistTracks -> library.playlistTracks(request.id)
            }
            flow.collectInto(_tracks, _loaded)
        }
    }

    fun play(index: Int) = player.playFrom(ListSource(title, _tracks.value), index)
    fun shuffle() = player.playFrom(ShuffledSource(ListSource(title, _tracks.value)), 0)
    fun queue(track: Track) = player.addToQueue(track)
}

class TrackListScreen(
    sealedActivity: SealedLightActivity,
    private val title: String,
    private val request: TrackListRequest,
) : LightScreen<Unit, TrackListViewModel>(sealedActivity) {

    private val listState = retainedListState()

    override val viewModelClass: Class<TrackListViewModel>
        get() = TrackListViewModel::class.java

    override fun createViewModel(): TrackListViewModel {
        val session = MusicApp.requireSession()
        return TrackListViewModel(session.library, session.player, title, request)
    }

    @Composable
    override fun Content() {
        val tracks by viewModel.tracks.collectAsState()
        val loaded by viewModel.loaded.collectAsState()

        MusicScaffold(
            title = title,
            onBack = { goBack() },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            if (!loaded) StatusLine("Loading…") else if (tracks.isEmpty()) StatusLine("No songs.")
            else LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                item { ShuffleTrackRow { viewModel.shuffle() } }
                itemsIndexed(tracks) { index, track ->
                    TrackRow(
                        track = track,
                        onPlay = { viewModel.play(index) },
                        onQueue = { viewModel.queue(track) },
                    )
                }
            }
        }
    }
}

class PlaylistsViewModel(library: LibraryRepository) : LightViewModel<Unit>() {
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    init {
        viewModelScope.launch { library.playlists().collectInto(_playlists, _loaded) }
    }
}

class PlaylistsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, PlaylistsViewModel>(sealedActivity) {

    private val listState = retainedListState()

    override val viewModelClass: Class<PlaylistsViewModel>
        get() = PlaylistsViewModel::class.java

    override fun createViewModel() = PlaylistsViewModel(MusicApp.requireSession().library)

    @Composable
    override fun Content() {
        val playlists by viewModel.playlists.collectAsState()
        val loaded by viewModel.loaded.collectAsState()

        MusicScaffold(
            title = "Playlists",
            onBack = { goBack() },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            if (!loaded) StatusLine("Loading…") else if (playlists.isEmpty()) StatusLine("No playlists.")
            else LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(playlists) { playlist ->
                    LightText(
                        text = playlist.name,
                        variant = LightTextVariant.Subheading,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { navigateTo({ TrackListScreen(it, playlist.name, TrackListRequest.PlaylistTracks(playlist.id)) }) }
                            .padding(vertical = 12.dp),
                    )
                }
            }
        }
    }
}
