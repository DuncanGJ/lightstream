package com.thelightphone.music.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.thelightphone.music.app.MusicApp
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.Player
import com.thelightphone.music.queue.ListSource
import com.thelightphone.music.queue.SourceWindow
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Which songs the Songs screen lists. */
enum class SongsFilter(val label: String) { All("All"), Downloaded("Downloaded") }

/**
 * The whole library A→Z. One Library songs Source backs BOTH the visible list (via [SourceWindow])
 * and the queue: playing the midpoint queues the rest of the library without materializing it.
 *
 * Under [SongsFilter.Downloaded] the list is [downloaded], the pinned downloads (ADR-0007) read
 * from the phone, and playing one queues that list instead of the library.
 */
class SongsViewModel(
    library: LibraryRepository,
    private val player: Player,
    val downloaded: StateFlow<List<Track>>,
) : LightViewModel<Unit>() {
    private val source = library.songs() // page cache lives here, retained across back-navigation
    private val window = SourceWindow(source)

    val tracks: StateFlow<List<Track>> = window.items
    val endReached: StateFlow<Boolean> = window.endReached

    /** Keep the realized window ahead of the scroll position. */
    fun ensure(count: Int) {
        viewModelScope.launch { window.ensure(count) }
    }

    private val _filter = MutableStateFlow(SongsFilter.All)
    val filter: StateFlow<SongsFilter> = _filter.asStateFlow()

    fun show(filter: SongsFilter) { _filter.value = filter }

    /** Play the row at [index] of the list [filter] shows; the rest of that list is up next. */
    fun play(index: Int) = when (_filter.value) {
        SongsFilter.All -> player.playFrom(source, index)
        SongsFilter.Downloaded -> player.playFrom(ListSource("Downloaded", downloaded.value), index)
    }
    fun queue(track: Track) = player.addToQueue(track)
}

class SongsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SongsViewModel>(sealedActivity) {

    private val listState = retainedListState()
    private val downloadedListState = retainedListState()

    override val viewModelClass: Class<SongsViewModel>
        get() = SongsViewModel::class.java

    override fun createViewModel(): SongsViewModel {
        val session = MusicApp.requireSession()
        return SongsViewModel(session.library, session.player, MusicApp.pinnedTracks)
    }

    @Composable
    override fun Content() {
        val tracks by viewModel.tracks.collectAsState()
        val endReached by viewModel.endReached.collectAsState()
        val filter by viewModel.filter.collectAsState()
        val downloaded by viewModel.downloaded.collectAsState()

        // The realization logic lives (tested) in SourceWindow; this only reports scroll position.
        LaunchedEffect(Unit) {
            snapshotFlow { listState.firstVisibleItemIndex + listState.layoutInfo.visibleItemsInfo.size }
                .collect { lastVisible -> viewModel.ensure(lastVisible + PRELOAD) }
        }

        MusicScaffold(
            title = "Songs",
            onBack = { goBack() },
            // Songs is paged from the server, so it cannot filter in place like Artists and Albums.
            onSearch = { navigateTo({ SearchScreen(it) }) },
            onOpenNowPlaying = { navigateTo({ NowPlayingScreen(it) }) },
        ) {
            FilterSwitch(filter, onShow = viewModel::show)
            when (filter) {
                SongsFilter.All -> {
                    if (tracks.isEmpty()) StatusLine(if (endReached) "No songs." else "Loading…")
                    LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                        itemsIndexed(tracks) { index, track ->
                            TrackRow(
                                track = track,
                                onPlay = { viewModel.play(index) },
                                onQueue = { viewModel.queue(track) },
                            )
                        }
                    }
                }
                SongsFilter.Downloaded ->
                    if (downloaded.isEmpty()) {
                        StatusLine("No downloads yet. Swipe a song right to download it.")
                    } else {
                        LazyColumn(state = downloadedListState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                            // Keyed, so a row's own state leaves with it when its download is removed.
                            itemsIndexed(downloaded, key = { _, track -> track.id }) { index, track ->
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
    }

    private companion object {
        const val PRELOAD = 40
    }
}

/** The two words under the Songs title. The one that is showing is bright and underlined. */
@Composable
private fun FilterSwitch(shown: SongsFilter, onShow: (SongsFilter) -> Unit) {
    Row {
        SongsFilter.entries.forEach { filter ->
            LightText(
                text = filter.label,
                variant = LightTextVariant.Detail,
                lighten = filter != shown,
                underline = filter == shown,
                modifier = Modifier
                    .lightClickable(role = Role.Tab) { onShow(filter) }
                    .semantics { selected = filter == shown }
                    .padding(end = 24.dp, top = 4.dp, bottom = 8.dp),
            )
        }
    }
}
