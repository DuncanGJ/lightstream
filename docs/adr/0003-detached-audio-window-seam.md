# Detached playback: hand the SDK player a window of the queue

The Light SDK shipped its audio API (light-sdk #148) in the **tool-owned** shape ADR-0002 listed
first: `LightAudio.newPlayer(playback = Detached)` gives the tool a media3 `MediaController` onto a
`MediaSessionService` running in the tool's own process, opted into with
`capabilities = ["detached-audio"]` in `lighttool.toml`. This closes the gap ADR-0002 deferred, so
the `MediaPlayer` shim is gone and `LightAudioPlaybackController` is the seam's implementation.

The seam changed shape with it: `PlaybackController.play` now takes a **window** — the current
track plus what follows it — instead of one track. The Player builds that window from the Queue
(`Queue.playbackWindow`), and the session walks it on its own.

## Why a window rather than one track at a time

Keeping the track-at-a-time seam would have been a smaller change: feed the session one item and
advance it from the tool on completion. But then the tool *is* the thing that starts each track,
and detached playback would stop at the end of the current song the moment the tool stopped
running — which is precisely the case detached audio exists to serve. Handing over a window makes
the session self-sufficient: the tool becomes a bookkeeper that follows playback
(`onAdvance` → the queue cursor steps forward, recording History and honouring Repeat ONE), not
its heartbeat.

It also puts the queue where the platform can see it. The session publishes the window and its
metadata, so Bluetooth, headset buttons and the LightOS now-playing surface get transport and
track info for free — the "play/pause must surface on the LightOS home screen" requirement in
CONTEXT.md.

The Queue stays the tool's own (CONTEXT.md: Queue), because it is lazy over a possibly
library-sized [[Source]], supports Play Next, in-place edits and History, and only the tool knows
whether a track resolves to a cache file or a Stream URL. The window is a projection of it, not a
handover of ownership.

## Consequences

- **Edits land at track boundaries.** *Superseded on 2026-12-05; see "Queue edits replace the
  upcoming entries in place" below.* The SDK player exposes `setMediaQueue`, which re-points
  playback and restarts the current item — there is no insert/append. So a queue edit (Play Next,
  remove, move, repeat-mode change) marks the pushed window stale and is handed over at the next
  advance, where the new track has just started and restarting it costs nothing. A Play Next added
  mid-song therefore takes effect for the *next* song, as its semantics require, without ever
  interrupting the current one.
- **Refills are rare and bounded.** `WINDOW_DEPTH` (50) tracks are pushed; a refill happens once
  `REFILL_THRESHOLD` (10) entries remain, and only when the queue actually has more to give — a
  short queue running out is the session correctly reaching its end.
- **The end of the queue is inferred.** The SDK reports position, duration, index, `isPlaying` and
  errors, but no end-of-queue event. The adapter derives `ENDED` from "last entry, not playing,
  parked at its duration"; `playbackStateOf` isolates that rule so it is testable off-device.
- **Repeat is realized in the window.** Repeat ONE fills the window with the current track and
  Repeat ALL wraps it, so both keep working with no tool process attached — the SDK exposes no
  repeat mode of its own.
- **Playback outlives the screen, not the server.** Releasing a detached handle would leave music
  playing with nothing controlling it, so `release()` stops first. The tool only releases when the
  whole Session is torn down (a credentials change), and that music belongs to the server just
  left.
- **The rolling cache is now a prefetch, not a gate.** Window entries resolve to a cache file or a
  Stream URL *at push time*; a track that finishes downloading afterwards still streams for that
  pass. Bytes are not wasted (the cache is populated by stream-and-save anyway), but the window
  is one more reason the prefetch depth matters.

## Transport controls and failures (added with light-sdk 0.1.2, revised 2026-10-22)

The SDK player's transport surface is wider than play/pause/next: `seekTo`, 15-second
`skipBack`/`skipForward`, and an observed, *classified* `LightAudioError` plus a connection
`availability`. The seam grew by `seekTo(positionMs)` and `clear()`; everything else is derived on
the tool's side so the seam stays small and the Player stays the one owner:

- **Nudges are a Player concern, not a seam one.** `Player.skipBack/skipForward` clamp 15 s against
  the position and duration the UI already shows and call `seekTo`. The SDK has its own nudges, but
  routing them through the seam would make the fake in tests encode SDK clamping rules.
- **Previous is restart-first.** Past `RESTART_THRESHOLD_MS` (1.5 s) into a track, ◀◀ seeks to
  0:00 — a seek, so nothing is re-pushed and History is untouched. Within the threshold it pops
  History as before. The car / headset side already behaves this way on its own (media3's 3 s
  `maxSeekToPreviousPosition`), so both surfaces now agree.
- **Every external step is followed, both ways.** The seam reports each index change the session
  makes by itself (`onIndexChanged`). Forward steps advance the Queue as natural completions;
  backward steps — a car or LightOS "previous" — walk History back the same number of steps. Neither
  re-points the window: the session already moved, and re-pushing would restart the track. A forward
  jump of more than one records each skipped entry as played, which is acceptable.
- **Intent, not instantaneous state, drives the control.** The SDK reports whether audio is
  advancing (`isPlaying`), not whether it is meant to be, and media3 drops out of READY at every
  track boundary. The adapter keeps a `TransportIntent` (PLAY / PAUSE / STOP; observed playback
  sets PLAY whoever asked for it) and maps not-playing-while-PLAY to `BUFFERING`, which the control
  renders as ⏸ (`showsPause`). An **external pause** is invisible except as a stall, so after a
  3 s grace (`STALL_GRACE_MS`) the same gap reads as `PAUSED`. The end-of-window inference still
  wins over buffering so the queue finishes.
- **Stop parks; it does not unload.** `STOPPED` keeps the track current and the window loaded,
  seeks to 0:00 and drops audio focus (the SDK's `stop`); the now-playing surfaces keep the track,
  grayed, and play restarts it from the top. Unloading the session is `clear()`, used only when the
  queue runs out and at Session teardown. `Queue.stop()` is gone: Stop no longer moves anything.
- **Errors are typed, not boolean.** `PlaybackState.error` carries a `PlaybackErrorKind`
  (`SOURCE`, `UNSUPPORTED`, `OUTPUT`, `UNAVAILABLE`, `UNKNOWN`) mapped from the SDK's kinds. The UI
  phrases each as product copy that names what the on-screen buttons can do about it.
- **No auto-skip on failure.** The SDK deliberately stops rather than advancing (unplayable content
  would loop); the tool follows suit. Play on an errored track **retries** it: the window is
  re-pushed from the current cursor, which also re-resolves the source, so a track whose download
  finished in the meantime now plays from the cache.
- **A released or refused handle is `UNAVAILABLE`, not idle.** The SDK releases the player itself
  when the detached controller never connects, and throws on any later command. The reducer maps
  that to an `ERROR/UNAVAILABLE` state ahead of everything else, and the adapter drops commands on a
  released handle instead of crashing the tool.
- **Scrubbing** uses the SDK UI's `LightTouchableProgressBar`; a drag maps the fraction onto the
  resolved duration and lands on zero while the duration is still unknown.

## Queue edits replace the upcoming entries in place (added 2026-12-05)

Handing an edit over at the next track boundary had a flaw: the boundary is the moment the session
has already started the old next entry. The owner heard that song for one to two seconds in a car
before the corrected window arrived (TASK-63).

The SDK player now offers in-place queue edits (`replaceMediaItems` and others). The seam grew by one method,
`PlaybackController.replaceUpcoming(index, tracks)`: replace every entry after `window[index]`,
keep the entries up to and including it, and do not restart or interrupt the entry that is playing.
The adapter implements it with one `replaceMediaItems` call from `index + 1` to the end of the
session's queue.

- **One method, not one per edit.** Play Next, move, remove and a Repeat change all mean "what
  follows the current track changed". The Player rebuilds that part from the Queue, as it already
  does for a window, so the seam does not mirror each Queue operation.
- **The caller names the index.** The Player learns of a track change one dispatch after the
  session makes it. If the session has moved past `index`, the replaced range holds the entry it
  moved to, and it plays `tracks.first()` instead, which is the track the Queue moves to as well.
- **An external previous also replaces.** Play Next items follow the current track, so stepping
  back changes what is ahead of it.
- **The boundary push remains as the fallback.** An edit still resolving when the track ends is
  abandoned and the whole window is pushed at the boundary, as before.
- **An edit during a hand-over is applied to the window being handed over.** `play` returns before
  the session has the window, so the adapter keeps that window until `setMediaQueue` is called and
  edits it there.

## Known gaps

- An external pause is only inferred, after the stall grace; for up to 3 s the control shows ⏸
  while the car has already paused. The SDK exposes no play-when-ready to do better.
- Detached playback lives in the tool's process. If Android kills the process, playback and queue
  go with it; restoring a queue across process death is not implemented.
