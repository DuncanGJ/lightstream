package com.thelightphone.music.ui

import com.thelightphone.music.library.FakeLibraryServer
import com.thelightphone.music.library.FakeMetadataDao
import com.thelightphone.music.library.LibraryRepository
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.AudioSource
import com.thelightphone.music.playback.PlayableTrack
import com.thelightphone.music.playback.PlaybackController
import com.thelightphone.music.playback.PlaybackState
import com.thelightphone.music.playback.Player
import com.thelightphone.music.playback.RollingCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private fun track(id: String) = Track(id, "Title $id", null, null, null, null, null)

private class NothingCached : RollingCache {
    override suspend fun localPath(trackId: String): String? = null
    override suspend fun touch(trackId: String) = Unit
    override suspend fun prefetch(tracks: List<Track>) = Unit
}

private class SilentController : PlaybackController {
    override val state = MutableStateFlow(PlaybackState())
    override var onIndexChanged: ((Int) -> Unit)? = null
    override var onWindowEnd: (() -> Unit)? = null
    override fun play(window: List<PlayableTrack>, startIndex: Int, startPositionMs: Int) = Unit
    override fun replaceUpcoming(index: Int, tracks: List<PlayableTrack>) = Unit
    override fun pause() = Unit
    override fun resume() = Unit
    override fun stop() = Unit
    override fun clear() = Unit
    override fun seekTo(positionMs: Int) = Unit
    override fun release() = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class SongsViewModelTest {

    // Main, the repository and the player share one dispatcher, so every call has finished when it returns.
    private val dispatcher = UnconfinedTestDispatcher()

    private val librarySongs = listOf("a", "b", "c", "d").map(::track)
    private val pinned = MutableStateFlow(listOf(track("b"), track("d")))

    private lateinit var player: Player

    private fun TestScope.viewModel(offline: Boolean = false): SongsViewModel {
        player = Player(NothingCached(), SilentController(), backgroundScope) { AudioSource.Remote("https://s.test/$it") }
        val server = FakeLibraryServer(offline = offline, songs = librarySongs)
        val library = LibraryRepository(server, FakeMetadataDao(), now = { 42L }, io = dispatcher)
        return SongsViewModel(library, player, pinned)
    }

    private fun queued(): List<String?> = listOf(player.current.value?.id) + player.upcoming.value.map { it.track.id }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `Songs opens on All and plays through the library`() = runTest(dispatcher) {
        val vm = viewModel()

        vm.play(1)

        assertEquals(SongsFilter.All, vm.filter.value)
        assertEquals(listOf("b", "c", "d"), queued())
    }

    @Test
    fun `Downloaded lists the downloaded tracks with the server unreachable`() = runTest(dispatcher) {
        val vm = viewModel(offline = true)

        vm.show(SongsFilter.Downloaded)

        assertEquals(SongsFilter.Downloaded, vm.filter.value)
        assertEquals(listOf("b", "d"), vm.downloaded.value.map { it.id })
    }

    @Test
    fun `nothing downloaded is an empty Downloaded list`() = runTest(dispatcher) {
        pinned.value = emptyList()
        val vm = viewModel()

        vm.show(SongsFilter.Downloaded)

        assertEquals(emptyList(), vm.downloaded.value)
    }

    @Test
    fun `playing from Downloaded queues the downloaded list, not the library`() = runTest(dispatcher) {
        val vm = viewModel(offline = true)
        vm.show(SongsFilter.Downloaded)

        vm.play(0)

        assertEquals(listOf("b", "d"), queued())
    }

    @Test
    fun `a removed download leaves the list and the next queue`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.show(SongsFilter.Downloaded)

        pinned.value = listOf(track("d"))
        vm.play(0)

        assertEquals(listOf("d"), vm.downloaded.value.map { it.id })
        assertEquals(listOf("d"), queued())
    }
}
