package com.thelightphone.music.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thelightphone.music.app.MusicApp
import com.thelightphone.music.cache.PinState
import com.thelightphone.music.downloads.GroupPinState
import com.thelightphone.music.model.Track
import com.thelightphone.music.playback.showsPause
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextField
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.delay

/**
 * Standard chrome for every Music screen: theme + background, a top bar (optional back / search),
 * the content column, and a persistent Now-Playing bar that hides itself when nothing is playing.
 */
@Composable
fun MusicScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    onQueue: (() -> Unit)? = null,
    onOpenNowPlaying: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors by LightThemeController.colors.collectAsState()
    DisposableEffect(Unit) { onDispose { openRowKey = null } }
    LightTheme(colors = colors) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(LightThemeTokens.colors.background),
        ) {
            LightTopBar(
                leftButton = onBack?.let { LightBarButton.LightIcon(LightIcons.BACK, onClick = it) },
                center = LightTopBarCenter.Text(title),
                rightButton = when {
                    onSearch != null -> LightBarButton.LightIcon(LightIcons.SEARCH, onClick = onSearch)
                    onQueue != null -> LightBarButton.LightIcon(LightIcons.LIST, onClick = onQueue)
                    else -> null
                },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                content = content,
            )
            if (onOpenNowPlaying != null) NowPlayingBar(onOpen = onOpenNowPlaying)
        }
    }
}

@Composable
private fun NowPlayingBar(onOpen: () -> Unit) {
    val session by MusicApp.session.collectAsState()
    val p = session?.player ?: return
    val track by p.current.collectAsState()
    val t = track ?: return
    val playback by p.state.collectAsState()
    LightBottomBar(
        items = listOf(
            LightBarButton.LightIcon(
                icon = if (playback.status.showsPause()) LightIcons.PAUSE else LightIcons.PLAY,
                onClick = { p.togglePlayPause() },
            ),
            LightBarButton.Text(text = t.title, onClick = onOpen),
            LightBarButton.LightIcon(LightIcons.FAST_FORWARD, onClick = { p.skipNext() }),
        ),
    )
}

/** The one line a list screen shows in place of its rows: loading, empty, or failed. */
@Composable
fun StatusLine(text: String) {
    LightText(text, variant = LightTextVariant.Copy, lighten = true, modifier = Modifier.padding(vertical = 16.dp))
}

@Composable
fun MenuRow(label: String, onClick: () -> Unit) {
    LightText(
        text = label,
        variant = LightTextVariant.Subheading,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = MENU_ROW_PADDING),
    )
}

// 7 dp fits all eight Home rows on the LP3 above the now-playing bar.
private val MENU_ROW_PADDING = 7.dp

/**
 * Starts shuffled playback. The icon before [label] tells it from a menu row or a song row; it is
 * smaller than a line of text, so the row is as tall as its neighbours.
 */
@Composable
private fun ShuffleRow(label: String, variant: LightTextVariant, verticalPadding: Dp, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LightIcon(LightIcons.SHUFFLE, size = 1.5f, contentDescription = "shuffle", modifier = Modifier.padding(end = 12.dp))
        LightText(label, variant = variant, maxLines = 1)
    }
}

/** Shuffle Songs on Home: a [MenuRow] with the shuffle icon. */
@Composable
fun ShuffleMenuRow(label: String, onClick: () -> Unit) =
    ShuffleRow(label, LightTextVariant.Subheading, MENU_ROW_PADDING, onClick)

/** Shuffle at the top of a track list: laid out as a [TrackRow]. */
@Composable
fun ShuffleTrackRow(onClick: () -> Unit) =
    ShuffleRow("Shuffle", LightTextVariant.Copy, TRACK_ROW_PADDING, onClick)

private val TRACK_ROW_PADDING = 12.dp

/**
 * The row whose download actions are showing (ADR-0007). One key, so one row at a time.
 * [MusicScaffold] clears it when its screen leaves, so no row is still open on the way back.
 */
private var openRowKey by mutableStateOf<String?>(null)

private val SWIPE_DISTANCE = 32.dp
private const val PIN_FAILED_MS = 3000L

/**
 * A list row that can be downloaded (ADR-0007): a track, an album or an artist. A swipe right
 * opens its download actions at its start, and [label] moves right to make room, so nothing is
 * drawn between them. A swipe left or a tap on [label] closes the row; that tap does not call
 * [onClick]. A row that is downloading does not open. At rest the row shows its [state] after
 * [label]. [key] names the row among every row of the screen.
 */
@Composable
fun SwipeRow(
    key: String,
    state: GroupPinState,
    onPin: () -> Unit,
    onUnpin: () -> Unit,
    onClick: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {},
    label: @Composable () -> Unit,
) {
    val open = openRowKey == key
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(key, state) {
                var dragged = 0f
                detectHorizontalDragGestures(onDragStart = { dragged = 0f }) { _, delta ->
                    dragged += delta
                    if (dragged > SWIPE_DISTANCE.toPx() && state != GroupPinState.Downloading) openRowKey = key
                    if (dragged < -SWIPE_DISTANCE.toPx() && openRowKey == key) openRowKey = null
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (open && (state == GroupPinState.None || state == GroupPinState.Some)) {
            LightIcon(
                icon = LightIcons.DOWNLOAD_ARROW,
                contentDescription = "download",
                modifier = Modifier
                    .padding(end = 16.dp)
                    .lightClickable {
                        onPin()
                        openRowKey = null
                    },
            )
        }
        if (open && state == GroupPinState.All) CheckMark(Modifier.padding(end = 16.dp))
        if (open && (state == GroupPinState.All || state == GroupPinState.Some)) {
            LightIcon(
                icon = LightIcons.CLOSE,
                contentDescription = "remove download",
                modifier = Modifier
                    .padding(end = 16.dp)
                    .lightClickable {
                        onUnpin()
                        openRowKey = null
                    },
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .lightClickable(onClick = { if (open) openRowKey = null else onClick() })
                .padding(vertical = TRACK_ROW_PADDING),
        ) { label() }
        if (!open && state == GroupPinState.All) CheckMark(Modifier.padding(start = 16.dp))
        if (!open && state == GroupPinState.Downloading) {
            LightIcon(
                icon = LightIcons.ELLIPSES,
                contentDescription = "downloading",
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        trailing()
    }
}

/** Which rows a list shows: everything the Library has, or what is downloaded to the phone. */
enum class ListFilter(val label: String) { All("All"), Downloaded("Downloaded") }

/** The two words under a list's title. The one that is showing is bright and underlined. */
@Composable
fun FilterSwitch(shown: ListFilter, onShow: (ListFilter) -> Unit) {
    Row {
        ListFilter.entries.forEach { filter ->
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

/** The line a "Downloaded" list shows when it is empty. [row] is "a song", "an album" and so on. */
fun noDownloads(row: String) = "No downloads yet. Swipe $row right to download it."

/** One track in a list: tap the title to play, tap the + to play next, swipe to download. */
@Composable
fun TrackRow(
    track: Track,
    onPlay: () -> Unit,
    onQueue: () -> Unit,
    // Default-arg wiring: the one place this leaf touches the app object, overridable by callers.
    flashMs: Long = MusicApp.queuedFlashMs.collectAsState().value,
    pinState: PinState = MusicApp.pinStates.collectAsState().value[track.id] ?: PinState.NotDownloaded,
    onPin: () -> Unit = { MusicApp.pin(track) },
    onUnpin: () -> Unit = { MusicApp.unpin(track.id) },
) {
    // A step from downloading back to not downloaded is a download that failed.
    var lastPinState by remember(track.id) { mutableStateOf(pinState) }
    var pinFailed by remember(track.id) { mutableStateOf(false) }
    LaunchedEffect(pinState) {
        val failed = lastPinState == PinState.Downloading && pinState == PinState.NotDownloaded
        lastPinState = pinState
        if (failed) {
            pinFailed = true
            delay(PIN_FAILED_MS)
            pinFailed = false
        }
    }
    // The ＋ flips to a filled dot (CAMERA_RECORDING) for a moment after queueing — quiet
    // feedback, no system toast (Toast needs a Context, which the Light plugin blocks).
    // SELECT_ON would be the semantic fit but its asset renders cropped (SDK bug).
    var queuedFlash by remember { mutableStateOf(false) }
    LaunchedEffect(queuedFlash) {
        if (queuedFlash) {
            delay(flashMs)
            queuedFlash = false
        }
    }
    SwipeRow(
        key = "track/${track.id}",
        state = when (pinState) {
            PinState.NotDownloaded -> GroupPinState.None
            PinState.Downloading -> GroupPinState.Downloading
            PinState.Downloaded -> GroupPinState.All
        },
        onPin = onPin,
        onUnpin = onUnpin,
        onClick = onPlay,
        trailing = {
            LightIcon(
                icon = if (queuedFlash) LightIcons.CAMERA_RECORDING else LightIcons.ADD,
                contentDescription = if (queuedFlash) "queued" else "play next",
                modifier = Modifier
                    .padding(start = 16.dp)
                    .lightClickable {
                        onQueue()
                        queuedFlash = true
                    },
            )
        },
    ) {
        LightText(
            text = if (pinFailed) "Download failed" else track.title,
            variant = LightTextVariant.Copy,
            lighten = pinFailed,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SectionHeader(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

fun formatTime(ms: Int): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}

/**
 * A [LazyListState] owned by the SCREEN INSTANCE, not the composition: LightActivity disposes
 * non-current screens entirely, so `rememberLazyListState` would forget the scroll position on
 * every navigation. Hold this in a screen property to retain scrolling across back-navigation.
 */
fun retainedListState() = LazyListState()

/**
 * A [LightTextField] that opens the full-screen keyboard editor and routes the submitted text to
 * [onResult]. The caller's composition is DISPOSED while the editor is on screen, so [onResult]
 * must write ViewModel-held state — never `remember`. The round-trip lives here so call sites
 * can't hold it wrong. [display] masks the shown value (e.g. a password) without changing what
 * the editor opens with.
 */
@Composable
fun SimpleLightScreen<*>.TextEntryField(
    label: String,
    value: String,
    placeholder: String = "",
    display: String = value,
    password: Boolean = false,
    modifier: Modifier = Modifier,
    onResult: (String) -> Unit,
) {
    LightTextField(
        label = label,
        value = display,
        placeholder = placeholder,
        onClick = { openTextEntry(label, value, password, onResult) },
        modifier = modifier,
    )
}

/** Open the keyboard editor from any affordance (e.g. the top-bar filter icon). Same invariant as [TextEntryField]. */
fun SimpleLightScreen<*>.openTextEntry(
    title: String,
    initial: String,
    password: Boolean = false,
    onResult: (String) -> Unit,
) {
    editText(title, initial, singleLine = true, password = password) {
        if (it is LightTextEditResult.Submitted) onResult(it.text)
    }
}

/** Marks a downloaded track. The SDK icon set has no check mark, so this one is drawn. */
@Composable
private fun CheckMark(modifier: Modifier = Modifier) {
    val color = LightThemeTokens.colors.content
    Canvas(modifier.size(CHECK_SIZE).semantics { contentDescription = "downloaded" }) {
        val stroke = CHECK_STROKE.toPx()
        val turn = Offset(size.width * 0.4f, size.height * 0.75f)
        drawLine(color, Offset(size.width * 0.15f, size.height * 0.5f), turn, stroke, StrokeCap.Square)
        drawLine(color, turn, Offset(size.width * 0.85f, size.height * 0.25f), stroke, StrokeCap.Square)
    }
}

private val CHECK_SIZE = 24.dp
private val CHECK_STROKE = 2.dp
