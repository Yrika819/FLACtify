# Changelog

This changelog records project releases and notable changes. FLACtify 2.5.2 is a
personal-use release; it was not published for general public distribution.

## 3.0.1 — unreleased (prepared 2026-12-25, updated 2026-12-29)

- Release identity: `com.flactify`, versionName `3.0.1`, versionCode `19`.

Fixed:

- Songs added to the folder show up when returning to the app. Until now the folder was checked
  only once per process start, so nothing happened while the app stayed in memory.
- An interrupted import keeps the songs it already read and continues from there. Songs appear
  while a long scan is still running.
- Playing an album right after launch no longer has its queue replaced by the whole library
  when startup validation finishes (#40).
- Shuffle and repeat are kept after the app process ends (#40).
- Library scans list each folder with one storage-provider query, instead of querying on every
  name comparison and for every property of every file (first step in #39).
- A folder that cannot be listed no longer looks like an empty one: its known songs are kept.
- One unreadable file no longer discards the whole scan. Readable tracks are kept and the failed
  files are listed (#39).
- Playback requests audio focus, so it yields to other apps and calls, and it pauses when wired,
  USB, or Bluetooth output is removed. The Bluetooth setting still controls Bluetooth only (#41).
- Automatic advances and repeats count as plays, including while no screen is open. Taps are
  still counted once (#40).
- Starting playback right after launch is no longer cut off when the folder check finishes, in
  libraries that contain formats other than FLAC. If the queue has to change, the current song
  keeps playing and only the songs around it are replaced (#49).
- After the last song ends, or after a stop command, the first tap on play starts playback.
  It used to take two taps (#60).
- The sleep timer belongs to the playback service, so it no longer disappears when Android
  discards the screen during playback. It also saves the position when it pauses (#63).
- Turning shuffle off enables queue reordering and "play next" at once, instead of only after the
  next song starts (#53).
- Pressing "previous" to return to the start of the current song no longer counts as a skip (#50).
- Lyrics embedded in MP3, WAV (ID3 `USLT`), and M4A files are shown. FLAC lyrics stored as
  `UNSYNCEDLYRICS` or `UNSYNCHRONISEDLYRICS` are read (#47, #57).
- The `[offset]` tag in lyrics works in the usual direction: a positive value shows lyrics
  earlier. It used to be reversed. Manual adjustment is unchanged (#62).
- An external `.lrc` from the previous song is no longer shown briefly after a song change (#47).
- Cover art no longer disappears when returning to a song played several songs earlier (#47).
- Tag editing: WAV files that only have an INFO chunk can be saved, as can track numbers such as
  "3/12" in MP3, M4A, and WAV and "03" in M4A. The Opus cover, the format and ReplayGain details,
  and the song order are kept after an edit, and every queue entry of the song is updated (#48).
- Saving a tag edit during a library scan no longer leaves the scan stopped. It starts again after
  the edit (#58).
- The measured output format and spatial audio state are kept across song changes. They used to be
  reset and stayed unknown until the output changed (#54).
- A failed refresh of the recommendations keeps the previous ones and says that it failed. "Last
  updated" shows when they were fetched, not when the screen was opened (#59).
- A cancelled horizontal swipe on the player no longer adds to the next one (#56).

Added:

- The library has a button that checks for new songs, shows progress while it runs, and reports
  how many songs were added or removed.
- ReplayGain can be applied to playback, with peak-based clipping prevention. It is off by
  default. It uses the existing ReplayGain switch, so anyone who had already enabled that switch
  for diagnostics will hear a volume change after updating. WAV files are not corrected (#43).
- Songs can be removed from a playlist, and added from inside one to another playlist (#55).

Changed:

- Deleting a playlist asks for confirmation. The "add to playlist" list no longer offers smart
  playlists, which choose their songs by conditions (#55).
- The seek bar moves playback once, when it is released, and shows the target time while it is
  dragged (#56).
- Reading a new FLAC or Opus file copies only its tags and cover instead of the whole file.
  Working copies left by a killed process are deleted at the next check (#51).
- The library keeps small covers in memory (up to 8 MiB), and recalculates search, sorting, and
  playlists only when their data changes (#52).
- Play statistics are written in the background (#50). While the app is not visible, the playback
  position is updated every 2.5 seconds instead of four times a second (#53). Notification covers
  are loaded once per song, scaled down, off the main thread (#54).
- The app name on the player screen reads "FLACtify", and the start screen also lists Ogg and
  Opus as supported (#56).

Verification and limits:

- `main` at `5a2a6e50e`, which contains every change listed here, passes 634 JVM tests, Android
  validation, CodeQL, and fresh-extraction compliance. All 71 instrumentation tests passed on an
  API 34 emulator, including 10 minutes of continuous playback. Emulator results do not replace
  device checks. PR #42 added the emulator workflow, and PR #61 fixed a test in it that sometimes
  timed out.
- PR #39, #40, #41, and #43 each passed Android validation, CodeQL, fresh-extraction compliance,
  and LGPL relink before they were merged.
- The Owner reported that all six requested Pixel 7a checks passed on a debug build of PR #39,
  #40, #41, and #43: startup queue, shuffle retention, yielding to another app, output removal,
  switching spatial audio during playback, and ReplayGain track changes.
- The Owner reported on 2026-12-29 that the sleep timer (#63) stopped playback on time. The
  tested build, and whether Android had discarded the screen, were not recorded, so the case that
  #63 fixes remains UNVERIFIED on a device.
- UNVERIFIED on a device: the library refresh change (#45) and PR #47–#60 and #62.
- Existing JVM tests failed intermittently in 2 of 14 full runs of the earlier combined code. PR
  #46 fixed two causes, both in the tests: work left over from a previous test, and checks made
  before a scan had finished. The full suite then passed five times in a row in that PR.
- `NowPlayingControllerReconnectDeviceTest` failed in 6 of 264 repeated runs on freshly started
  emulators and has not been investigated. Gate 3 reconnect paused-retention remains an
  unresolved conditional risk.
- Library scan time, battery use, and other performance metrics were not measured on a device.
- Known limits: lyrics embedded in Ogg Vorbis files are not shown. After editing a WAV file, its
  INFO chunk keeps the old values, so apps that read only INFO show the old title.
- Not yet signed, tagged, or installed as a production update. Distribution stays limited to
  Owner-authorized personal use.

## 3.0.0 — 2026-11-28 (personal-use stable release)

- Release identity: `com.flactify`, versionName `3.0.0`, versionCode `18`.
- Integrated through PR #37 using normal merge commit `6272f8357c4709587e3b793faa5aaad7a7b859fb`.
  The merge tree `2ab3d24b55986aba17c8abef2c35cf712437dc89` exactly matches the approved PR tree.
  Product APK source HEAD/tree: `4592291a08a62dd923509d369df3b224c4b5afb3` /
  `a9c9ed0df88f8831f24dd7b79650accd25c64232`.
- Fixed the P0 play-statistics restore mismatch by separating internal `pc/sc/lp` persistence
  from backup `playCount/skipCount/lastPlayed` exchange data. Existing v2.5.2 and backup
  formats remain supported; malformed/missing/conflicting rows are preserved without guessing.
- Owner-reported device evaluations: Phase 9A 8/8, 9B 8/8, 9C 21/21, 10A-R2 9/9, and
  10C 10/10 PASS (56/56 aggregate). Phase 10C confirms the production update from 2.5.2,
  retention of existing data and permissions, and the listed core playback flows. See
  [`docs/release/owner-device-evaluation.md`](docs/release/owner-device-evaluation.md).
- Required PR CI and post-merge Android validation, CodeQL, and fresh-extraction checks passed.
  LGPL relink passed in the final PR CI.
- Gate 3 reconnect paused-retention remains an unresolved conditional risk. SharedPreferences
  instrumentation was compiled but not executed; Android quantitative performance metrics
  remain unmeasured.
- Distribution is limited to Owner-authorized personal use. No GitHub Release or general APK/AAB
  publication was made. The Owner-only Drive contains the signed production APK, but no Mac-side
  measurement report with its SHA-256/certificate fingerprint was available in the repository or
  searched Drive records; those values are intentionally omitted here.

## 2.5.2 — 2026-11-28

- Added content-based Opus/Ogg detection, OpusTags metadata, lyrics and artwork parsing,
  and retention of cached tracks when a provider read fails temporarily.
- Merged the shared NowPlaying state contract and the Opus/Ogg support through PRs #21 and
  #22.
- Release identity: `com.flactify`, versionName `2.5.2`, versionCode `17`.
- Cloud Release source build commit: `26b26fec6776237346b513d36ad32fc1e3ce58a6` on
  `release/2.5.2-candidate`. The final `v2.5.2` tag points to the post-PR main tree; the
  app source and packaged payload match this build commit.
- Owner-provided signed APK SHA-256:
  `aca14135a9d40a9ac780f24e9792e4e4ac00e7b3a13e6a08e4beb2b7b8d9f3eb`.
- The signed APK was verified as `com.flactify` 2.5.2 / code 17. Its 218 non-signature
  payload entries match the unsigned APK built from the source commit above; APK Signing
  Scheme v2 and v3 signatures verify. The Owner reports successful Pixel 7a in-place update
  and functional validation.
- The Owner's Opus test passed 6/6. The PR's 389 unit tests and all required CI workflows
  passed.
- The reconnect paused-retention assertion from Gate 3 remains unresolved. This release does
  not declare full Gate 3 completion.
- Distribution was limited to Owner-authorized personal use. No public APK/AAB was released.

## 2.5.1

See the existing release and compliance records in
[`docs/APK_DISTRIBUTION_COMPLIANCE.md`](docs/APK_DISTRIBUTION_COMPLIANCE.md).
