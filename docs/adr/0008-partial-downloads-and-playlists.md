# Partial downloads and playlists

Status: direction set by the owner on 2026-12-06. Built by TASK-67, in the change that added this
record. TASK-68 stays open for the questions at the end.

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

These parts of ADR-0007 stay: the record is a copy from the day of the download, a song picked
outside a playlist never makes the playlist appear, and an album or an artist is listed with at
least one downloaded song.

## Open questions

- **A playlist whose last song is removed by hand.** The owner is unsure whether it should
  disappear. Until that is decided, the plan is that the record is deleted with the last song. A
  kept record with no songs would make the playlist reappear when one of its songs is later
  downloaded from Songs, and the person would not know why.
- **A playlist that changed on the server.** The record is a copy. A song added to the playlist
  later is neither downloaded nor listed, and a second swipe does not fetch it. A refresh rule is
  needed: when the playlist's screen opens online, or on the next swipe.
- **"Keep" on a downloaded song.** See "The case left unsolved".
- **An album that is partly downloaded.** It is listed under "Downloaded" with no mark. Whether
  the row should say how much is on the phone is not decided.
- **Removing an album that a downloaded playlist still lists.** The album's songs are deleted and
  leave the playlist. That follows from "the album owns its songs", but nobody has tried it on
  the phone and judged how it feels.
