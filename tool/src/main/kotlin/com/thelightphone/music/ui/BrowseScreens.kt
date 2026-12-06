package com.thelightphone.music.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.thelightphone.music.app.MusicApp
import com.thelightphone.music.downloads.Downloads
import com.thelightphone.music.downloads.artistKey
import com.thelightphone.music.downloads.downloadedAlbums
import com.thelightphone.music.downloads.downloadedArtists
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.stateIn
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

class ArtistsViewModel(
    private val library: LibraryRepository,
    pinned: StateFlow<List<Track>>,
) : LightViewModel<Unit>() {
    private val _artists = MutableStateFlow<List<Artist>>(emptyList())
    val artists: StateFlow<List<Artist>> = _artists.asStateFlow()
    private val _filter = MutableStateFlow("")
    val filter: StateFlow<String> = _filter.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    // The albums each artist's download state is read from: one cached list, not a call per row.
    private val _albumsByArtist = MutableStateFlow<Map<String, List<Album>>>(emptyMap())
    val albumsByArtist: StateFlow<Map<String, List<Album>>> = _albumsByArtist.asStateFlow()

    private val _show = MutableStateFlow(ListFilter.All)
    val show: StateFlow<ListFilter> = _show.asStateFlow()

    private val allAlbums = MutableStateFlow<List<Album>>(emptyList())

    /** The albums with a downloaded song (ADR-0007), read from the phone. */
    val downloadedAlbums: StateFlow<List<Album>> = combine(pinned, allAlbums, ::downloadedAlbums)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The artists of [downloadedAlbums]. */
    val downloaded: StateFlow<List<Artist>> = downloadedAlbums.map(::downloadedArtists)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        viewModelScope.launch {
            library.artists().collectInto(_artists, _loaded)
        }
        viewModelScope.launch {
            library.albums().collect { all ->
                allAlbums.value = all
                _albumsByArtist.value = all.filter { it.artistId != null }.groupBy { it.artistId!! }
            }
        }
    }

    fun setFilter(value: String) { _filter.value = value }
    fun show(filter: ListFilter) { _show.value = filter }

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
    private val downloadedListState = retainedListState()

    override val viewModelClass: Class<ArtistsViewModel>
        get() = ArtistsViewModel::class.java

    override fun createViewModel() = ArtistsViewModel(MusicApp.requireSession().library, MusicApp.pinnedTracks)

    @Composable
    override fun Content() {
        val artists by viewModel.artists.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val albumsByArtist by viewModel.albumsByArtist.collectAsState()
        val show by viewModel.show.collectAsState()
        val downloaded by viewModel.downloaded.collectAsState()
        val downloadedAlbums by viewModel.downloadedAlbums.collectAsState()
        val groupPins by MusicApp.groupPins.collectAsState()
        val scope = rememberCoroutineScope()
        val listed = if (show == ListFilter.All) artists else downloaded
        val shown = if (filter.isBlank()) listed else listed.filter { it.name.contains(filter, ignoreCase = true) }

        // Decided at tap time, not on compose, so back-navigation doesn't bounce forward again.
        fun openArtist(artist: Artist) {
            // A downloaded artist's id may be a name, which the server does not know.
            if (show == ListFilter.Downloaded) {
                navigateTo({ AlbumListScreen(it, artist.name, artist.id, downloadedOnly = true) })
                return
            }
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
            FilterSwitch(show, onShow = viewModel::show)
            when {
                show == ListFilter.Downloaded && shown.isEmpty() -> StatusLine(noDownloads("an artist"))
                show == ListFilter.All && !loaded -> StatusLine("Loading…")
                shown.isEmpty() -> StatusLine("No artists.")
                else -> LazyColumn(
                    state = if (show == ListFilter.All) listState else downloadedListState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    items(shown) { artist ->
                        val albums = albumsByArtist[artist.id] ?: downloadedAlbums.filter { it.artistKey == artist.id }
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

/**
 * Every album, or the albums of [artistId]. With [downloadedOnly] it is the downloaded albums of
 * the artist whose [artistKey] is [artistId], filled in from the whole cached album list.
 */
class AlbumListViewModel(
    library: LibraryRepository,
    artistId: String?,
    pinned: StateFlow<List<Track>>,
    downloadedOnly: Boolean = false,
) : LightViewModel<Unit>() {
    private val _albums = MutableStateFlow<List<Album>>(emptyList())
    val albums: StateFlow<List<Album>> = _albums.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()
    private val _filter = MutableStateFlow("")
    val filter: StateFlow<String> = _filter.asStateFlow()

    private val _show = MutableStateFlow(if (downloadedOnly) ListFilter.Downloaded else ListFilter.All)
    val show: StateFlow<ListFilter> = _show.asStateFlow()

    /** The albums with a downloaded song (ADR-0007), read from the phone. */
    val downloaded: StateFlow<List<Album>> = combine(pinned, _albums) { pinned, known ->
        downloadedAlbums(pinned, known).filter { artistId == null || it.artistKey == artistId }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        viewModelScope.launch {
            val albums = if (artistId == null || downloadedOnly) library.albums() else library.artistAlbums(artistId)
            albums.collectInto(_albums, _loaded)
        }
    }

    fun setFilter(value: String) { _filter.value = value }
    fun show(filter: ListFilter) { _show.value = filter }
}

class AlbumListScreen(
    sealedActivity: SealedLightActivity,
    private val title: String,
    private val artistId: String?,
    private val downloadedOnly: Boolean = false,
) : LightScreen<Unit, AlbumListViewModel>(sealedActivity) {

    private val listState = retainedListState()
    private val downloadedListState = retainedListState()

    override val viewModelClass: Class<AlbumListViewModel>
        get() = AlbumListViewModel::class.java

    override fun createViewModel() =
        AlbumListViewModel(MusicApp.requireSession().library, artistId, MusicApp.pinnedTracks, downloadedOnly)

    @Composable
    override fun Content() {
        val albums by viewModel.albums.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val show by viewModel.show.collectAsState()
        val downloaded by viewModel.downloaded.collectAsState()
        val groupPins by MusicApp.groupPins.collectAsState()
        val listed = if (show == ListFilter.All) albums else downloaded
        val shown = if (filter.isBlank()) listed else listed.filter { it.name.contains(filter, ignoreCase = true) }

        MusicScaffold(
            title = title,
            onBack = { goBack() },
            onSearch = { openTextEntry("Filter Albums", filter) { viewModel.setFilter(it) } },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            // An artist's albums have no switch: the artist row decided which list this is.
            if (artistId == null) FilterSwitch(show, onShow = viewModel::show)
            if (show == ListFilter.Downloaded && shown.isEmpty()) StatusLine(noDownloads("an album"))
            else if (show == ListFilter.All && !loaded) StatusLine("Loading…")
            else if (shown.isEmpty()) StatusLine("No albums.")
            else LazyColumn(
                state = if (show == ListFilter.All) listState else downloadedListState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(shown) { album ->
                    val request = when (show) {
                        ListFilter.All -> TrackListRequest.Album(album.id)
                        ListFilter.Downloaded -> TrackListRequest.DownloadedAlbum(album.id)
                    }
                    SwipeRow(
                        key = "album/${album.id}",
                        state = groupPins.album(album),
                        onPin = { MusicApp.pinAlbum(album) },
                        onUnpin = { MusicApp.unpinAlbums(listOf(album)) },
                        onClick = { navigateTo({ TrackListScreen(it, album.name, request) }) },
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
    data class PlaylistTracks(val playlist: Playlist) : TrackListRequest

    /** The downloaded tracks of an album, read from the phone. */
    data class DownloadedAlbum(val id: String) : TrackListRequest

    /** The tracks of a downloaded playlist that are on the phone. */
    data class DownloadedPlaylist(val id: String) : TrackListRequest
}

class TrackListViewModel(
    library: LibraryRepository,
    downloads: Downloads,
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
                is TrackListRequest.PlaylistTracks -> downloads.playlistTracks(request.playlist.id)
                is TrackListRequest.DownloadedAlbum -> downloads.downloadedAlbumTracks(request.id)
                is TrackListRequest.DownloadedPlaylist -> downloads.downloadedPlaylistTracks(request.id)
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
        return TrackListViewModel(session.library, session.downloads, session.player, title, request)
    }

    @Composable
    override fun Content() {
        val tracks by viewModel.tracks.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val playlist = (request as? TrackListRequest.PlaylistTracks)?.playlist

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
                        onPin = { MusicApp.pin(track, from = playlist) },
                    )
                }
            }
        }
    }
}

class PlaylistsViewModel(
    downloads: Downloads,
    /** The playlists downloaded as playlists (ADR-0007): what [ListFilter.Downloaded] shows. */
    val downloaded: StateFlow<List<Playlist>>,
) : LightViewModel<Unit>() {
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _show = MutableStateFlow(ListFilter.All)
    val show: StateFlow<ListFilter> = _show.asStateFlow()

    init {
        viewModelScope.launch { downloads.playlists().collectInto(_playlists, _loaded) }
    }

    fun show(filter: ListFilter) { _show.value = filter }
}

class PlaylistsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, PlaylistsViewModel>(sealedActivity) {

    private val listState = retainedListState()
    private val downloadedListState = retainedListState()

    override val viewModelClass: Class<PlaylistsViewModel>
        get() = PlaylistsViewModel::class.java

    override fun createViewModel() = PlaylistsViewModel(MusicApp.requireSession().downloads, MusicApp.downloadedPlaylists)

    @Composable
    override fun Content() {
        val playlists by viewModel.playlists.collectAsState()
        val loaded by viewModel.loaded.collectAsState()
        val show by viewModel.show.collectAsState()
        val downloaded by viewModel.downloaded.collectAsState()
        val groupPins by MusicApp.groupPins.collectAsState()
        val shown = if (show == ListFilter.All) playlists else downloaded

        MusicScaffold(
            title = "Playlists",
            onBack = { goBack() },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            FilterSwitch(show, onShow = viewModel::show)
            if (show == ListFilter.Downloaded && shown.isEmpty()) StatusLine(noDownloads("a playlist"))
            else if (show == ListFilter.All && !loaded) StatusLine("Loading…")
            else if (shown.isEmpty()) StatusLine("No playlists.")
            else LazyColumn(
                state = if (show == ListFilter.All) listState else downloadedListState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(shown) { playlist ->
                    val request = when (show) {
                        ListFilter.All -> TrackListRequest.PlaylistTracks(playlist)
                        ListFilter.Downloaded -> TrackListRequest.DownloadedPlaylist(playlist.id)
                    }
                    SwipeRow(
                        key = "playlist/${playlist.id}",
                        state = groupPins.playlist(playlist),
                        onPin = { MusicApp.pinPlaylist(playlist) },
                        onUnpin = { MusicApp.unpinPlaylist(playlist.id) },
                        onClick = { navigateTo({ TrackListScreen(it, playlist.name, request) }) },
                    ) {
                        LightText(playlist.name, variant = LightTextVariant.Subheading)
                    }
                }
            }
        }
    }
}
