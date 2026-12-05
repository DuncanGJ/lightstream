# Pinned downloads

A person can keep a track on the phone by swiping its row to the right and tapping the download
icon. That copy is a pinned download: it stays until the person removes it, and it plays with no
network. It is stored in the prefetch cache (`TrackCache`) as a row with a `pinned` flag.

## Why

The rolling cache keeps what was played and what comes next, and evicts on its own. It cannot
promise that an album is there before a flight. CONTEXT.md named the missing piece
"pinned-download" from the start.

## Decisions

- **A pinned copy is a flagged row in the prefetch cache.** Same folder, same index, same
  `<track id>.mp3` file. The Player asks `RollingCache.localPath` and gets a pinned or a rolling
  copy the same way, so playback did not change. Pinning a track the cache already holds sets the
  flag and downloads nothing. The alternative was a second store with its own table and folder.
  It needs a second lookup in the Player, and a rule for a track that is in both stores. Rejected.
- **Eviction skips pinned rows.** The eviction query and the byte total it compares with the
  budget both read only unpinned rows.
- **Pinned bytes do not count against the cache size limit.** The limit in Settings is the
  budget of the rolling copies. If pinned bytes counted, pinning two albums could leave no room
  for prefetch, and the cache would stop working without saying why. Nothing limits pinned
  downloads except the phone's storage. "Using X MB of Y" keeps showing rolling copies only.
- **"Clear audio cache" leaves pinned copies.** A pinned copy is removed from its row, one at a
  time. A button that removes all of them is slice 3.
- **Unpin deletes the copy.** It does not go back to being a rolling copy, even when the rolling
  cache would have kept it. The track can still play from the SDK's stream cache if it is there,
  which the tool cannot see into.
- **A failed pin leaves nothing behind.** A pin uses the download the prefetch uses
  (`TrackServer.trackBytes`, with its HTTP status check). Offline or refused, the download throws,
  no row is written, and the track is not downloaded again. Every download is now written to a
  temporary file and renamed, so a write that fails halfway leaves no file under the track's name.
  The row shows "Download failed" for three seconds.
- **A pin runs in the app scope**, so it continues when the person leaves the screen. It does not
  continue when the tool's process ends: that pin is lost and the track reads as not downloaded.
- **Three row states, one enum**: `PinState.NotDownloaded`, `Downloading`, `Downloaded`.
  `Downloaded` comes from the index (a Room `Flow`), `Downloading` from the pins in flight.
  Failure is not a state: it is the step from `Downloading` back to `NotDownloaded`.
- **Schema change with a migration.** `CacheDatabase` goes from version 1 to 2 with
  `ALTER TABLE cached_track ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0`. The project has no
  destructive fallback, and tracks cached before the update must survive it.

## The gesture

- A swipe to the right of 32 dp on a track row opens it. A swipe to the left closes it. The row
  does not follow the finger and nothing animates: it is open or closed.
- An open row shows its actions at its start, and the title moves right to make room. There is
  no divider. The + (Play Next) stays where it was and works.
- Not downloaded: a download arrow. Tapping it starts the pin and closes the row.
- Downloaded: the downloaded arrow, then a close icon. Tapping the close icon removes the copy
  and closes the row. `LightIcons` has no check mark, so the SDK's downloaded arrow stands for it.
- Downloading: the row does not open. There is nothing to do until the download ends. Cancelling
  is not offered.
- A tap on the title of an open row closes it and does not play. A closed row plays on tap, as
  before.
- One row is open at a time. Opening another closes the first, and leaving the screen closes it.
- At rest, a downloaded row shows the downloaded arrow before the +, and a downloading row shows
  an ellipsis there.
- The gesture is `pointerInput` with `detectHorizontalDragGestures`. The plugin's blocked list
  does not name it, and the SDK's own components use `pointerInput`.

## Slices

1. **Storage, pin, unpin, and the swipe on track rows** (album tracks, playlist tracks, Songs,
   Search results). One `TrackRow` serves all four. This slice.
2. **Album rows and artist rows.** A swipe pins every track under the row. This needs the track
   list of an album or an artist from the Library, a queue that downloads one track at a time (a
   pin today starts at once, so forty pins would start forty downloads), a row state for "some of
   these are downloaded", and progress. Pins that should survive the end of the process belong
   here too: record the request in the index before the bytes arrive.
3. **What is left.** A Settings line for the size of pinned downloads, a button that removes all
   of them, and a list of what is downloaded.

## Considered and left out

- **A check mark icon of our own.** The tool uses the SDK's icons only.
- **A row that follows the finger.** It needs an offset, a background to hide the actions, and a
  snap. Open-or-closed is in keeping with a phone that does not animate.
- **Cancelling a download from the row.** One track is a few megabytes. Slice 2 may need it.
