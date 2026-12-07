---
name: verify
description: Drive LightStream, the music tool for the Light Phone III, on a real phone over adb with scripts/lsctl and capture proof that a change works. Use before calling any change to the tool's screens or playback done.
---

# Verify LightStream on the phone

This is the project verify skill. It lives in `scripts/verify/` because this repository ignores
`.claude/`. The driver is `scripts/lsctl`, a POSIX `sh` script that needs only `adb`. Every
subcommand prints JSON on stdout. On failure it prints what went wrong and what to do on stderr
and exits non-zero. `scripts/lsctl <subcommand> --help` gives the details.

Unit tests (`./gradlew :tool:testDebugUnitTest`) prove the logic. This skill proves the running
tool.

## Before you start

- Export `ANDROID_SERIAL` in your shell. `adb devices` lists the serials. Never write a serial
  into a committed file.
- There is one phone and one installed tool, so two agents cannot drive it at the same time.
- Never uninstall the tool or clear its data: that deletes the owner's server settings and cache.
- The Settings screen shows the owner's server address and user name. Do not type or read
  credentials there, and do not copy its dump, screenshot or logs into a report, a fixture or a
  commit.

## Doctor

`scripts/lsctl doctor` is read-only. Run it first, and again whenever something looks off. It
reports the phone state, the installed `versionName` and `versionCode`, and whether the screen is
awake and unlocked. Its error names the adb command that wakes or unlocks the phone.

## Launch

```sh
scripts/lsctl install   # only when you changed the code: builds and installs the debug APK
scripts/lsctl launch    # prints the pid once the process exists
scripts/lsctl dump      # ready when a node with the text "LightStream" is listed
```

`install` keeps the tool's data. It fails when the installed build was signed with another key;
ask the owner instead of uninstalling.

## Drive

```sh
scripts/lsctl dump          # {"nodes":[{"text":..,"desc":..,"bounds":[l,t,r,b]},..]}
scripts/lsctl tap Albums    # taps the node whose text or content description matches
scripts/lsctl back
scripts/lsctl media previous                  # a media key, as a car or headset sends it
scripts/lsctl session                         # what the media session says is playing
scripts/lsctl covers                          # the album covers stored on the phone
scripts/lsctl wake                            # screen on, lock screen dismissed
scripts/lsctl swipe 540 1000 540 300          # drag in screen pixels: scroll, scrub, swipe a row
scripts/lsctl type --clear "some text"        # into the focused field; tap the field first
scripts/lsctl network off                     # Wi-Fi and mobile data off; turn them on again after
scripts/lsctl wait "Loading…" --gone          # until no node matches; default timeout 15 seconds
scripts/lsctl wait Albums --timeout 30        # until a node matches
scripts/lsctl wait "3:5" --timeout 240 --keep-awake   # a long wait: keep the screen on
```

`tap` prefers a node that equals the text and falls back to the first node that contains it. Run
`dump` after every `tap` or `back`: the next screen loads from the server, so dump again when the
list is still empty, or use `wait`. `dump` lists only what is on screen; scroll with `swipe`.

Drive the phone with these subcommands only. When an action has none, add the subcommand to
`scripts/lsctl` with its `--help` text and a line in `scripts/test-lsctl.sh`, then use it.

## Screens

Home is titled `LightStream`. With a server configured it lists these rows, each of which opens
the screen of the same name: `Artists`, `Albums`, `Songs`, `Playlists`, `Search`, `Now Playing`,
`Settings`. Without a server it shows only `Settings`. `back` returns to Home.

Home also has the row `Shuffle Songs`, after `Playlists`. It opens no screen: it plays the whole
library in a random order, and the now-playing bar appears on Home. All eight rows fit above that
bar.

The track list of an album or a playlist starts with the row `Shuffle`, which plays that list in a
random order and scrolls with the list. This row has an icon with the content description
`shuffle` before the text. `tap shuffle` taps the icon, so it also works in a list that holds a
song named `Shuffle`. `Shuffle Songs` on Home has no icon.

Songs, Albums, Artists and Playlists each have two words under the title, `All` and `Downloaded`;
tap one to switch. Each opens on `All`. `Downloaded` lists what is on the phone with no network,
or the line `No downloads yet. Swipe a song right to download it.` with `an album`, `an artist`
or `a playlist` in place of `a song`. The word that is showing is underlined, which `dump` does
not report: take a `screenshot`.

Under `Downloaded`, an artist opens its downloaded albums (no switch on that screen), an album
opens its downloaded songs only, and a playlist opens its songs that are on the phone.

A row of any of the four lists opens with a `swipe` to the right across it (32 dp is enough). An
open row shows a node with the content description `download`,
or `downloaded` and `remove download`; `tap` them by that description. At rest a downloaded row
has a `downloaded` node and a downloading row a `downloading` node.

A playlist is under `Downloaded` once something was downloaded from it: its own row, or a song
row on its screen under `All`. A song downloaded on any other screen does not put it there. A
playlist row has the `downloaded` node only when every song of the playlist is on the phone; with
a part of them it has no node at rest, and the open row shows `download` and `remove download`.
`remove download` on a playlist row deletes the songs that were downloaded from the playlist and
keeps the songs that were downloaded on another screen, with their album or artist, or that
another downloaded playlist lists.

A downloaded playlist follows the server (ADR-0008). Change the playlist on the server, then
open its screen under `All` with the network on: under `Downloaded` the playlist then lists the
server's songs in the server's order. A playlist downloaded from its row also downloads a song
added on the server, and its row shows `downloading` until the song arrives. A playlist with
only songs picked on its screen downloads nothing new. A song removed on the server leaves the
playlist, and its copy is deleted unless it was downloaded on another screen or another
downloaded playlist lists it. Opening `Playlists` with the network on renames a downloaded
playlist that was renamed on the server and removes the download of one that was deleted there.
Starting the tool with the network on does the same without opening either screen.
With the network off, none of this happens.

## Evidence

A proof shows the action and the state it produced, on the real user path:

```sh
scripts/lsctl screenshot local/verify/albums.png   # a PNG on this computer
scripts/lsctl logs                                 # last 200 logcat lines of the tool's process
```

Keep the `dump` output from before and after the action beside the screenshot. Save evidence in
an ignored folder, never in git.

## Cleanup

`scripts/lsctl cleanup` force-stops the tool and removes `/sdcard/lsctl-dump.xml` from the phone.
It keeps the tool's data and every screenshot. It is safe to run twice.

No subcommand is destructive, so none has `--dry-run`.

## Self-check

`scripts/test-lsctl.sh` checks the help texts, the unknown-subcommand error and the dump parser
without a phone. Run it after every change to `scripts/lsctl`.
