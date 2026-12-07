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
  `<track id>.mp3` file, with every character of the id that a file name cannot hold escaped. The
  Player asks `RollingCache.localPath` and gets a pinned or a rolling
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
  Since slice 2 a pin waits its turn in the queue, and reads as downloading while it waits.
- **Three row states, one enum**: `PinState.NotDownloaded`, `Downloading`, `Downloaded`.
  `Downloaded` comes from the index (a Room `Flow`), `Downloading` from the pins in flight.
  Failure is not a state: it is the step from `Downloading` back to `NotDownloaded`.
- **Schema change with a migration.** `CacheDatabase` goes from version 1 to 2 with
  `ALTER TABLE cached_track ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0`. The project has no
  destructive fallback, and tracks cached before the update must survive it.

## Albums and artists

A swipe on an album row or an artist row downloads every track under it, and removes them.

- **One queue, one track at a time.** `Downloads` takes every request (a track, an album, an
  artist) and runs them in the order they were made, behind one lock. Forty tracks are forty
  downloads in a row, not forty at once. A second request for an album or artist that is queued or
  running does nothing.
- **The track list comes from the Library when the request runs.** An album is its track list. An
  artist is the track lists of the albums the server lists for it. Both are fetched network first,
  so a request made offline downloads nothing.
- **A track that fails does not stop the rest.** The row then ends with no mark, which reads as
  "not all downloaded", and the tracks that failed read as not downloaded in the album. A second
  swipe downloads only what is missing. The row does not say "Download failed": the state of a
  group comes from two sources that do not change at the same instant, so a failure cannot be
  told from a success by watching the row.
- **The state of a group is a closed type**, `GroupPinState`: `None`, `Some`, `All`,
  `Downloading`. At rest `All` shows the check mark, `Downloading` shows the ellipsis, and `None`
  and `Some` show nothing. The swipe offers the download arrow on `None` and `Some`, the check
  mark on `All`, and the close icon on `Some` and `All`. The close icon removes every downloaded
  track under the row. `Some` gets it so that a part of an album can be removed from the album row.
- **The state costs no network call per row.** Each pinned row stores its track as JSON (below),
  and the track names its album. An album is `All` when the pinned tracks that name it are as
  many as the `songCount` the album row already carries. An artist is `All` when every album of
  it is. The Artists screen reads the albums of every artist from the Library's one cached album
  list, which it refreshes once when it opens. Until that list has been fetched once, an artist
  row shows nothing at rest and its swipe offers the download arrow. An album row needs no fetch.
  The alternative was an album id column, an artist id column and a stored total for each artist.
  A stored total keeps saying "all" after the server gains an album. Rejected.
- **`Downloading` is the request, not its tracks.** An artist row shows the ellipsis while its
  request is queued or running. The album rows under it show nothing until their tracks are there.
- **Each pinned row stores its track.** `CacheDatabase` goes from version 2 to 3 with
  `ALTER TABLE cached_track ADD COLUMN track TEXT`. `TrackCache.pinnedTracks` lists the pinned
  tracks by title from the index alone, for a list of downloads that works offline. A track pinned
  in slice 1 has no stored track: it plays and shows its check mark, but it is left out of
  `pinnedTracks` and of the album count until it is pinned again, which downloads nothing. A swipe
  on its album does that.
- **Requests do not survive the end of the process.** A request is the track list still to fetch,
  held in memory. Keeping it in the index needs a "requested" row with no file, and `localPath`,
  prefetch and eviction would each have to learn to skip it. Left out. What was downloaded before
  the process ended stays, and the row reads `Some`.
- **Search results are not covered.** Album rows and artist rows in Search open as before and do
  not swipe.

## The "Downloaded" lists and playlists

Songs, Albums, Artists and Playlists each have the two words "All" and "Downloaded" under the
title (`FilterSwitch` and `ListFilter`, one of each for the four screens). Each list opens on
"All". The choice is held by the screen's view model, so it lasts while the screen is open and
nothing is saved.

- **An album is listed when at least one of its songs is downloaded.** So is an artist. This is
  a reading of the request, not something the owner said: the owner may change it to "fully
  downloaded only". The row still tells the two apart: a fully downloaded album shows the check
  mark and a partly downloaded one does not.
- **Which albums and artists are listed comes from the stored tracks alone**
  (`downloadedAlbums`, `downloadedArtists`), so the lists are right with no network and after
  "Clear metadata cache". The Library's cached album list only fills in details. An album in it
  keeps its artist id, year and song count. An album that is not in it is built from its tracks,
  with the track's artist, and counts as fully downloaded.
- **A stored track has no artist id.** Albums are grouped under an artist by the album's artist
  id when the cached list gave one, and by the artist's name otherwise. An artist with one album
  of each kind would show as two rows. Storing the artist id with each pinned track fixes that
  and is left out until it is seen.
- **A list opened from "Downloaded" is read from the phone.** A downloaded artist opens its
  downloaded albums, with no switch and without skipping the album level for an artist with one
  album. A downloaded album opens its downloaded tracks only, in track order. Neither waits
  for the server.
- **A playlist is downloaded by the swipe on its row**, like an album: it pins each of its tracks
  through the same queue. The track list is fetched network first, with the cached list as the
  fallback.
- **A playlist counts as downloaded only when the person downloaded the playlist itself and
  every track of it arrived.** *Changed by ADR-0008: a playlist is downloaded from the first song
  downloaded on its screen, and its row can be `Some`.* The download is then recorded in a table
  of its own, `downloaded_playlist`: the playlist id, its name, and its tracks as JSON in playlist
  order. Songs downloaded on their own, or with their album or artist, never make a playlist
  appear, even when they are all of its songs. A playlist with a track that failed is not
  recorded and its row shows no mark: a second swipe downloads only what is missing. A playlist
  row is never `Some`. *Changed by ADR-0008: the record is written when the request starts, and
  the row reads `Some` until the missing songs arrive.*
- **The record is a copy from the day of the download.** *Changed by ADR-0008: the record
  follows the playlist on the server.* A song added to the playlist on the
  server later is not downloaded and not listed under "Downloaded" until the download is removed
  and made again.
- **A downloaded playlist lists its recorded tracks that are still on the phone.** A track of it
  that was removed from its own row leaves the list, and the playlist stays downloaded.
- **Removing a playlist's download removes the record and no song.** *Changed by ADR-0008: each
  pinned track records why it is on the phone, and removing a playlist's download deletes the
  songs that were downloaded from the playlist.* Nothing records why a track
  is pinned, so the tool cannot tell a song that only the playlist wanted from one the person
  also downloaded on its own or with its album. Deleting on a guess loses downloads, so none is
  deleted. The songs stay under Songs, "Downloaded", and are removed there or from their album.
  The alternative is a column for what asked for each pin. Left out.
- **Schema change with a migration.** `CacheDatabase` goes from version 3 to 4 by creating
  `downloaded_playlist` with the statement Room itself generates for the entity. A unit test
  compares the two. `cached_track` is not touched.

## The gesture

The gesture is one composable, `SwipeRow`, for track rows, album rows, artist rows and playlist
rows.

- A swipe to the right of 32 dp on a row opens it. A swipe to the left closes it. The row
  does not follow the finger and nothing animates: it is open or closed.
- An open row shows its actions at its start, and the title moves right to make room. There is
  no divider. The + (Play Next) stays where it was and works.
- Not downloaded: a download arrow. Tapping it starts the pin and closes the row.
- Downloaded: a check mark, then a close icon. Tapping the close icon removes the copy
  and closes the row. `LightIcons` has no check mark, so the tool draws one.
- Downloading: the row does not open. There is nothing to do until the download ends. Cancelling
  is not offered.
- A tap on the title of an open row closes it and does not play. A closed row plays on tap, as
  before.
- One row is open at a time. Opening another closes the first, and leaving the screen closes it.
- At rest, a downloaded row shows the check mark before the +, and a downloading row shows
  an ellipsis there.
- The gesture is `pointerInput` with `detectHorizontalDragGestures`. The plugin's blocked list
  does not name it, and the SDK's own components use `pointerInput`.

## Slices

1. **Storage, pin, unpin, and the swipe on track rows** (album tracks, playlist tracks, Songs,
   Search results). One `TrackRow` serves all four. This slice.
2. **Album rows and artist rows.** A swipe pins every track under the row, one at a time. See
   "Albums and artists". Done.
3. **The "Downloaded" lists and playlist downloads.** See that section. Done.
4. **What is left.** A Settings line for the size of pinned downloads, a button that removes all
   of them, progress, cancelling, requests that survive the end of the process, and the swipe in
   Search results.

## Considered and left out

- **A check mark icon of our own.** The tool uses the SDK's icons only.
- **A row that follows the finger.** It needs an offset, a background to hide the actions, and a
  snap. Open-or-closed is in keeping with a phone that does not animate.
- **Cancelling a download from the row.** One track is a few megabytes. Slice 2 may need it.
