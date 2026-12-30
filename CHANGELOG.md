# Changelog

All notable changes to NepTune (formerly OpenTune) are recorded here, in the style of
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The project follows
[Semantic Versioning](https://semver.org/): a `feat`/`fix`/`!`-tagged commit on `main` decides
the next `vX.Y.Z` on its own (`scripts/next-version.sh`), and the Android release workflow fills
this file's `[Unreleased]` section from the commits since the last release when no one already
wrote one (`scripts/gen-changelog-notes.sh`), then moves it into that version's own dated section
(`scripts/semver-tag.sh`).

## [Unreleased]

## [1.9.0] - 2026-12-30

- Back up the app to one file, and restore it here or on another phone: Settings, Backup and
  restore. Now with followed artists, podcasts, radio stations and your place in long episodes.
- Restoring checks the file first and asks before it replaces anything.

## [1.8.0] - 2026-12-30

- Listen together sounds better: every phone plays its own stream, untouched.
- Hosts can let one person control playback, make someone else host, manage the queue and stop
  guests adding songs.
- Room calls: see who's in, mute people, keep talking with the screen off. The music dims only
  while someone speaks.
- A phone call no longer skips the song that was playing.
- Smart shuffle adds songs at random places, not after every fourth.

## [1.7.0] - 2026-12-29

- Add songs test: scroll to the row, now below the new sections
- Add songs: leave out songs already in the list, more recommendations, Discover section
- Add songs: suggestions, previews and recommended songs
- fix: pause for phone calls, so songs don't play on unheard through them

## [1.6.0] - 2026-12-24

- Add channels to Listen together
- Add host handover to Listen together rooms
- Add songs from inside a Listen together room

## [1.5.0] - 2026-12-24

- Add songs on playlists from the account's YouTube Music

## [1.4.0] - 2026-12-24

- Add songs: suggestions, previews and recommended songs

## [1.3.0] - 2026-12-18
- Songs tapped from a search of a playlist, Liked Music, local music or a download list now
  play the whole list from that song, in its order, instead of only the search matches.

## [1.2.1] - 2026-12-16
- Songs picked from search now play on and keep your playlist queued behind them.
- Shuffle now also mixes in earlier songs you haven't heard yet, so the last song never leaves
  an empty queue.

## Earlier releases
Prose release notes for earlier versions are kept in [docs/releases](docs/releases).
