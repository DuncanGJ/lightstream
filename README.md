# LightStream ![Release](https://img.shields.io/github/v/release/DuncanGJ/lightstream)

LightStream is a music player for the Light Phone III. It streams from a music server that you
run yourself: one that speaks the Subsonic API, such as
[Navidrome](https://www.navidrome.org/), or a [Jellyfin](https://jellyfin.org/) server.

It is built with the [Light SDK](https://github.com/lightphone/light-sdk). This repository is a
fork of that SDK; the tool's own code is in [`tool/`](tool).

## What it does

- Browse your library by artist, album, song or playlist, and search it.
- Play an album, a playlist or the whole library, with a queue you can edit and a Play Next action.
- Keep playing after you leave the tool.
- Follow play, pause, next and previous from a car or headset.
- Show album art dithered to the phone's display.
- Keep recently played tracks on the phone, so they play again without the network.
- Keep the lists you have browsed, so you can still browse them offline.

LightStream has no feed, no recommendations and no account of its own. It shows your library and
plays what you pick.

## What you need

- A Light Phone III on a LightOS version that runs SDK tools.
- A server that speaks the Subsonic API, or a Jellyfin server. You choose which in Settings, under
  Server type. LightStream is developed against Navidrome and is also checked against Gonic,
  Airsonic-Advanced and [LMS](https://github.com/epoupon/lms) (Lightweight Music Server).
- For LMS, an API key in place of your password. LMS refuses your account password over the
  Subsonic API. Make a key in the LMS web page, in your settings under Subsonic API, and enter it
  in LightStream as the password.
- An `https://` address for that server that the phone can reach. Plain `http://` servers are not
  supported. An address typed without a scheme is treated as `https://`.

## Privacy

LightStream talks to one host: the server address you enter in Settings. It contacts no other
service. It has no analytics, no tracking, no crash reporting and no advertising, and its only
code dependency is the Light SDK.

What leaves the phone, and only to your server:

- To a Subsonic server: your user name, and a token made from your password and a random salt.
  Both are in the address of every request, including the address a track is streamed from. This
  is the standard Subsonic sign-in. Your password itself is never sent.
- To a Jellyfin server: your user name and password, once per sign-in, over HTTPS. The server
  answers with a token, and every later request carries that token instead. It is in the address a
  track is streamed from. The token is kept in memory only, so the tool signs in again after a
  restart.
- The requests needed to do what you ask: list artists, albums, songs and playlists, run a search
  you type, fetch a cover, stream a track.

What stays on the phone, in the tool's private storage:

- Your server type, address, user name and password. The password is stored as you typed it,
  because the Subsonic sign-in needs it to make each token and the Jellyfin sign-in needs it to
  get a new one.
- Audio the server has already transcoded for the tracks you played or were about to play, up to a
  size limit you can change in Settings.
- The album covers and library lists you have seen.

Settings can clear the stored audio, and the stored lists and covers. Uninstalling the tool
removes everything.

The tool asks for two permissions: `android.permission.INTERNET`, and
`android.permission.ACCESS_NETWORK_STATE`, which it uses only to say whether the phone has a data
connection when a request fails. It declares the SDK's `detached-audio` capability so music keeps
playing in the background.

## Build and install

You need Android Studio or a JDK, and this repository.

```sh
./gradlew :tool:testDebugUnitTest   # unit tests
./gradlew :tool:assembleDebug       # debug build
```

To install a debug build on your own phone through the Tool Manager, follow
[docs/sideloading](docs/sideloading), then run:

```sh
./gradlew :tool:uploadTool -Pdevice.ip=<phone-ip> -Pdevice.token=<hex key>
```

Then open LightStream on the phone, go to Settings, and choose your server type and enter your
server address, user name and password.

With USB debugging on, `scripts/lsctl` installs and drives the tool over `adb`; run
`scripts/lsctl --help`. [scripts/verify/SKILL.md](scripts/verify/SKILL.md) explains how to use it.

## How it is put together

- [`CONTEXT.md`](CONTEXT.md) defines the terms the code uses: Source, Queue, Play Next, Rolling
  cache and the rest.
- [`docs/adr/`](docs/adr) records the decisions: the Subsonic backend, the playback seam, detached
  audio, the build and signing pipeline, and dithered album art.
- [`TOOL_GUIDELINES.md`](TOOL_GUIDELINES.md) is Light's guidance for tools in the Tool Library.

For the SDK itself, see the [Light SDK repository](https://github.com/lightphone/light-sdk) and the
SDK documentation kept in [`docs/`](docs).

## License

MIT. See [`LICENSE`](LICENSE).
