# Partial downloads and playlists

Status: direction set by the owner on 2026-12-06. Built by TASK-67, in the change that added this
record. TASK-68 stays open for the questions at the end. "A downloaded playlist follows the
server" was decided by the owner later the same day and built by TASK-70.

This record explains how downloads behave when a person holds only part of an album, an artist,
or a playlist. It changes three decisions of ADR-0007, listed under "What changes from ADR-0007".
The words *pinned download*, *downloaded*, *some*, and *all* mean what CONTEXT.md says they mean.

## Why this needs its own record

A library that is partly on the phone is where music apps go wrong most often. The person
downloads in one place and removes in another, and the app has to guess what they still want. A
wrong guess either deletes music the person meant to keep or leaves music they meant to remove.
The first is worse: a missing song is found on a flight, with no way to get it back.

The trigger was a phone check on 2026-12-06. A playlist kept its check mark after one of its
songs was removed. That is a small bug, but fixing it needs an answer to a bigger question: what
is a downloaded playlist?

## Two kinds of belonging

**Artist, album, and song are how the library is stored.** Every song has one album and one
artist, the person browses through them, and the tool never breaks that chain. A downloaded song
always appears under its album and its artist in the "Downloaded" lists.

**A playlist is a membership.** It stores no songs. It names songs that live in albums. One song
can be in many playlists, or in none.

The rest of this record follows from that difference. An album owns its songs, so removing the
album's download removes them. A playlist only points at songs, so removing a playlist's download
must not take away a song that the person holds for another reason.

## What makes a playlist downloaded

A playlist is downloaded when the person downloaded something *from the playlist*: the playlist
row itself, or one song row on the playlist's screen. From then on the phone keeps a record of
the playlist: its name and its song list, in playlist order.

A downloaded playlist lists every song of its record that is on the phone, whatever put the song
there. The playlist's "Downloaded" screen is a view of the downloaded songs, filtered by
membership.

A song downloaded anywhere else never creates the record. Songs, an album screen, an artist row,
and Search all download the song and leave every playlist alone.

## What each action does

| The person does this | The result |
|---|---|
| Downloads a playlist from its row. | The playlist is under "Downloaded" with all of its songs. |
| Downloads one song on a playlist's screen. | The playlist is under "Downloaded" with that song, and with every other song of the playlist that was already on the phone. |
| Downloads a song from Songs, an album, or Search, and the song is in a playlist that is not downloaded. | The playlist does not appear. |
| Downloads every song of a playlist one at a time, none of them from the playlist's screen. | The playlist does not appear. |
| Downloads a song from Songs, and the song is in a playlist that is already downloaded. | The song appears in that playlist. |
| Removes one song from a downloaded playlist, album, or artist. | The playlist, album, or artist stays under "Downloaded" while one song of it is on the phone. |

A playlist row then has the same states as an album row. It is *all* when every song of its
record is on the phone, and it shows the check mark. It is *some* when a part is on the phone,
and it shows no mark. The swipe on a *some* row offers the download arrow, which fetches what is
missing, and the close icon. The check mark that started this record goes away when a song is
removed, because the row becomes *some*.

## What removing a playlist's download deletes

The person who removes a playlist expects its songs to go. The same person is angry when that
takes a song they had downloaded for itself, or an album they had downloaded in full. Both
reactions are right, so the tool has to know why each song is on the phone.

**Each downloaded song records how it was asked for.** There are two values, and one wins.

- **Own download.** The person asked for the song outside a playlist (from Songs, an album
  screen, or Search), or asked for its album or its artist.
- **Playlist download.** The person asked for the song from a playlist: by the playlist row, or
  by the song's row on the playlist's screen.

**Own download wins and is never taken back.** A song that arrived with a playlist becomes an own
download when the person later downloads its album or its artist. Nothing turns an own download
into a playlist download.

**The reason lasts only as long as the copy.** Removing a song from the phone removes its reason
with it. A song that is downloaded again starts from nothing, as if it had never been on the
phone: downloaded with a playlist, it is a playlist download, even if it was an own download
before it was removed.

**Removing a playlist's download deletes its playlist-download songs and nothing else.** An own
download leaves the phone only through its own row, its album row, or its artist row.

**A song picked on a playlist's screen is a playlist download.** The owner decided this on
2026-12-06, and called it a close call. A person with a long playlist may want a third of it on
the phone, and expects those songs to go when the playlist goes. Playlists are also where a
library full of artists with one song each comes from. If those songs survived the playlist, the
person would have to remove them one at a time. The other choice, treating a hand-picked song as
an own download, deletes less but leaves that clutter behind.

One case that the owner did not rule on is decided here, as the choice that deletes less.

- **A playlist-download song stays while another downloaded playlist lists it.** Removing
  "Driving" must not empty a song out of "Road trip".

Songs downloaded before this is built have no recorded reason. They count as own downloads, so
no update can delete them through a playlist.

## A downloaded playlist follows the server

The server is the source of truth for what a playlist is. The phone's record is a copy that is
brought up to date each time the server answers.

**When the record is brought up to date.** Each time the tool asks the server for the song list
of a downloaded playlist and the server answers: when the playlist's screen opens under "All",
and when the person downloads the playlist or a song on its screen. The record takes the
server's song list and its order. Each time the Playlists screen gets the list of playlists from
the server, each record takes the playlist's name.

The tool also asks when it starts, and when the server is saved in Settings: once for the list
of playlists, and once for each downloaded playlist. The owner asked for this on 2026-12-06. A
person who adds songs to a road trip playlist at home should find them on the phone after
opening the tool, without opening the playlist. The tool asks at no other time and runs no
timed job, to spare the battery and the network.

**A playlist downloaded as a whole downloads the songs added on the server.** A playlist is
*whole* when the person downloaded it from the playlist row. The record stores that. A song that
is new to the record is downloaded as a playlist download. A song that was in the record and
that the person removed from the phone is not new, so it does not come back. If the download of
a new song fails, the playlist row reads *some*, and the download arrow on the row fetches it.

**A playlist with hand-picked songs only updates its membership.** A playlist is *hand-picked*
when the person only downloaded songs on its screen. A song added on the server joins the
record and is not downloaded. It is listed in the downloaded playlist when it is on the phone for
another reason. Downloading the playlist from its row makes it whole.

**A song removed on the server leaves the downloaded playlist.** Its copy is deleted only under
the removal rule above: it is a playlist download, and no other downloaded playlist lists it. An
own download is never deleted this way.

**A shorter song list is checked before it is followed.** A server that lost a part of its
library, through a missing music folder or a scan that has not finished, answers with a shorter
playlist and reports no fault. Five servers were measured on 2026-12-06 (Navidrome 0.63.2,
Gonic 0.23.0, Airsonic-Advanced, LMS 3.83.1, Jellyfin 12.4.0). Two checks together kept every
copy in every lost-library step and still allowed a real removal on all five. Neither does so
alone.

- *The counts agree.* The tool asks the server for the list of playlists again. The song count
  that the list gives the playlist must equal the number of songs in the song list. Navidrome,
  Gonic and Airsonic-Advanced keep the old count while they return fewer songs. When the counts
  differ, or the server gives no count, the song list is not followed: the record, its order and
  every copy stay as they are, and no added song is downloaded. A count kept in the Metadata
  cache is never used.
- *The server still has the song.* Before a copy is deleted, the tool asks the server for that
  one song. LMS, Gonic and Jellyfin answer that a lost song does not exist. When the server does
  not have the song, or cannot be asked, the song leaves the downloaded playlist and its copy
  stays on the phone. Navidrome and Airsonic-Advanced still answer for a song whose file is gone,
  which is why this check alone is not enough.

The two checks treat doubt differently on purpose. Counts that differ put the whole answer in
doubt, so nothing changes. A song that the server no longer has is a clear answer about the
playlist, which really is shorter, so the membership follows, and only the deletion is held
back.

The tool asks for the count only when the song list lacks a recorded song, and for a song only
when its copy is about to be deleted. A song list that removes nothing costs no extra request.

What this costs, and is accepted:

- A copy that is kept this way is no longer listed by a playlist, so sync never deletes it
  later. The person removes it from its song row or its album row. Gonic and LMS give a file
  that returns a new id, so the old copy there is never deleted by sync. Where the
  playlist lists the returned file, a playlist downloaded as a whole downloads it again under
  the new id.
- A playlist whose count never agrees with its song list stops following removals. Jellyfin
  counts every item of a playlist and the tool lists only its songs, so a Jellyfin playlist that
  holds a video is expected to be such a playlist. This was read from the client code and not
  measured.
- A playlist deleted on the server is still removed without these checks. No measured server
  dropped a playlist from the list of playlists when it lost its library.

**A playlist deleted on the server has its download removed**, under the same removal rule, as
if the person had removed it from the row. This happens only when the server answers with a list
of playlists that lacks it.

**When in doubt, nothing changes.** Four cases change nothing on the phone:

- The server fails or cannot be reached. A list read from the Metadata cache is never followed.
- The server answers with no playlists at all. That is more often a fault than a person who
  deleted every playlist.
- The server answers with no songs for a playlist. This case was not ruled on by the owner and is
  decided here as the choice that deletes less.
- The server answers with a song list that lacks a recorded song, and its list of playlists does
  not give the playlist the same number of songs. See "A shorter song list is checked before it
  is followed".

**Playlists recorded before this was built count as hand-picked.** The record did not say how
the playlist was downloaded. Hand-picked is the choice that downloads nothing the person did not
ask for. Such a playlist becomes whole when the person downloads it from its row again, which a
fully downloaded row offers only after its download is removed.

**A change of server deletes nothing.** The list of playlists from a new server lacks every
playlist of the old one. Following it would remove every downloaded playlist. Each record
therefore names the server it was last read from, and a list of playlists removes only the
records of its own server. A record made before this was built names no server. It is never
removed this way until its song list is read from a server again.

**Only its own server changes a record.** Some servers number their playlists, so playlist 1 of
the new server is not playlist 1 of the old one. A song list or a name from the new server
changes nothing in a record of the old one, and the tool does not ask the new server for it when
it starts. A record that names no server takes the first song list it is given and names that
server from then on. A list of playlists can rename such a record and never makes it name a
server.

The phone keeps one record for one playlist id. When the person downloads from a playlist whose
id a record of another server already has, the new playlist takes the record. The copies of the
old one stay on the phone as songs and are no longer listed as a playlist.

## The case left unsolved

The person downloads a playlist, or songs from its screen. Later they want one of those songs
for itself. The song row
already shows the check mark, so the swipe offers no download arrow and the song stays a playlist
download. Removing the playlist then deletes a song the person meant to keep.

The owner accepts this for now. It assumes a rare sequence, and a fix needs a new action on a
downloaded row, such as "keep". Downloading the song's album is the way around it today.

## What changes from ADR-0007

- ADR-0007 says a playlist is downloaded only when the playlist itself was downloaded and every
  song arrived. A playlist is now downloaded from the first song downloaded on its screen, and it
  can be *some*.
- ADR-0007 says a playlist with a failed song is not recorded. The record is now written when the
  request starts, and the row reads *some* until the missing songs arrive.
- ADR-0007 says removing a playlist's download removes no song, because nothing records why a
  song is pinned. The reason is now recorded, and playlist-download songs are deleted.
- ADR-0007 says the record is a copy from the day of the download. The record now follows the
  playlist on the server. See "A downloaded playlist follows the server".

These parts of ADR-0007 stay: a song picked outside a playlist never makes the playlist appear,
and an album or an artist is listed with at least one downloaded song.

## Open questions

- **A playlist whose last song is removed by hand.** The owner is unsure whether it should
  disappear. Until that is decided, the plan is that the record is deleted with the last song. A
  kept record with no songs would make the playlist reappear when one of its songs is later
  downloaded from Songs, and the person would not know why.
- **"Keep" on a downloaded song.** See "The case left unsolved".
- **An album that is partly downloaded.** It is listed under "Downloaded" with no mark. Whether
  the row should say how much is on the phone is not decided.
- **Removing an album that a downloaded playlist still lists.** The album's songs are deleted and
  leave the playlist. That follows from "the album owns its songs", but nobody has tried it on
  the phone and judged how it feels.
