# More than one kind of music server

LightStream talks to the user's server through one interface, `MusicServer`, with one client
per server API. The Subsonic client stays. A Jellyfin client is the second. Settings lets the
user pick the kind of server (TASK-42).

## Why

ADR-0001 chose the Subsonic API and said the server behind it could change without touching the
tool. That holds for servers that speak Subsonic. It does not hold for Jellyfin, which many
people run and which has its own API. The tool is headed for the Tool Library, where "works with
the server you already run" decides whether someone can use it at all.

The code was already shaped for this. The library, the rolling cache and the album art each ask
for a narrow interface (`LibraryServer`, `TrackServer`, `CoverServer`), and the domain types
carry no Subsonic names. `MusicServer` joins those three and adds the two things only the Session
needs: a sign-in check and a Stream URL.

## What each kind covers

- **Subsonic**: Navidrome, Gonic, Airsonic-Advanced, Ampache, Funkwhale, LMS, Nextcloud Music
  and any other server with the Subsonic or OpenSubsonic API. Navidrome is the development
  server. Gonic 0.23 and Airsonic-Advanced pass the same walk (`LiveServerTest`). The client
  names protocol version 1.13.0 because Airsonic-Advanced refuses 1.16.1. LMS 3.83.1 (Lightweight
  Music Server, `epoupon/lms`) passes the walk with no change to the client. It refuses the
  account password over the Subsonic API and wants an API key the user makes in its web page. The
  key works as the password in the salted token, so the sign-in stays the same and the key itself
  is never sent. The others are not yet checked.
- **Jellyfin**: checked against Jellyfin 12.4.

## Decisions

- **The Stream URL contract stays.** A Stream URL plays with no headers added (CONTEXT.md).
  Jellyfin allows it: the access token goes in the `ApiKey` query parameter.
- **Jellyfin signs in with the password itself.** Subsonic never sends the password, only a
  salted hash. Jellyfin has no such scheme: the tool posts the user name and password once, over
  HTTPS, and gets a token back. The token is kept in memory only. The README must say this when
  the selector ships.
- **Always transcode to MP3**, as with Subsonic, at the same bitrate setting. One format keeps
  the rolling cache and the player simple. Jellyfin serves a finished transcode again to the
  same device and play session whatever bitrate the request names, so the Stream URL names one
  play session per track and bitrate.
- **Ids are opaque and per server.** Changing the server kind is changing the server: the
  metadata cache and the rolling cache are keyed by ids the new server does not know.

## Considered and left out

- **Emby.** It shares ancestry with Jellyfin, but Jellyfin 12 refuses the token forms Emby uses
  (`X-Emby-Token`, `api_key`). It needs its own client and a server to check against. Not built.
- **Plex.** Ruled out in ADR-0001: sign-in goes through plex.tv, which breaks the one-host
  privacy statement, and the server is closed source.
- **A local-files mode.** A different product: no server at all.
- **Guessing the kind from the address.** A probe sends requests the user did not ask for and
  fails in ways that are hard to explain. The user picks.
