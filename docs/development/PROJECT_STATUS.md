# Project Status

Status: v3.0.0 personal-use stable release complete (2026-11-28). v3.0.1 is prepared but not
yet signed, tagged, or released; see [`CHANGELOG.md`](../../CHANGELOG.md).

Active development baseline: the latest `main`. Create every new branch from `origin/main`.
Phase and candidate branches named in the history sections below are not baselines.

| Release record | Value |
| --- | --- |
| Integration | PR #37, merge commit `6272f8357c4709587e3b793faa5aaad7a7b859fb` |
| Release documents | PR #38, merge commit `78aafbde852de1c66a1122136176b1c8f7ecb41a` |
| Tag | `v3.0.0`, pointing to the PR #38 merge commit |
| Product APK source | `4592291a08a62dd923509d369df3b224c4b5afb3` |

See the [release decision record](../release/release-readiness-v3.0.0.md), the
[release notes](../release/v3.0.0-release-notes-ja.md), and the
[Owner device evaluation](../release/owner-device-evaluation.md).

This document is the current public entry point for product scope, delivery state, and
verification limits. It supersedes design-only assumptions in older, locally preserved
planning records. Those records remain archived outside Git and are not a source of
authority for new work.

## Current product baseline

| Item | Value |
| --- | --- |
| Application ID | `com.flactify` (debug suffix `.spatialdev`, isolated closure suffix `.foundationclosure`) |
| Version | `3.0.1` (`versionCode` 19), unreleased. Latest release: `3.0.0` (`versionCode` 18) |
| SDK levels | `compileSdk 36`, `targetSdk 36`, `minSdk 26` |
| Playback engine | Android Media3 `1.11.1` (single engine) |
| UI | Existing FLACtify full-player UI plus the mini-player with artwork-based dark colors |
| Audio | Optional experimental Spatial Audio Studio backed by Steam Audio 4.8.1. ReplayGain can be applied to playback and is off by default (PR #43) |
| Distribution | Personal-use Release completed; no public APK/AAB; public binary-license gate remains closed |

## Open items

| Item | State |
| --- | --- |
| Gate 3 reconnect paused retention | OPEN RISK. The Owner accepted it as a residual risk for v3.0.0; Gate 3 is not complete and its device test is not authorized to restart. |
| ReplayGain verification | Merged through PR #43. Owner-reported track-change check passed; per-format and high-sample-rate device checks are not recorded. |
| EQ playback | Research only, in Draft PR #33. |
| Instrumentation (`androidTest`) | Runs on an API 34 emulator in GitHub Actions (PR #42). All 71 tests passed on `main` at `5a2a6e50e`; no full run on a physical device is recorded. `NowPlayingControllerReconnectDeviceTest` failed in 6 of 264 repeated runs on freshly started emulators and has not been investigated. |
| Quantitative device performance | NOT MEASURED (PSS, jank, frame time). |
| M3U relative paths, external LRC | Known SAF-provider limits; see the Phase 8 table below. |
| Public APK/AAB distribution | BLOCKED by the binary-license gate. |

Work after v3.0.0 is tracked in its own pull requests. This document records it only after it
is merged.

## Phase 6A result (merged)

Phase 6A was merged through PR #19, `Phase 6A playback foundation (shuffle rounds,
duration retention, isolated device build)`.

Delivered and covered by the merged test changes:

- service-authoritative shuffle rounds that start at the current queue item;
- rejection of stale shuffle requests after a queue or current-item change;
- shuffle-round restoration after process restart;
- resolved duration retained only while its media item remains current;
- deterministic duration and position behavior for unknown duration, pause, idle, and
  item transitions;
- synthetic-audio auto-advance and shuffle-order device tests;
- an isolated `foundationClosure` build/test selector for device validation.

The full player remains the existing implementation. Phase 6A did not introduce a
mini player, a second playback engine, a DSP redesign, or a persistence-format migration.

## Phase 6B-1: shared now-playing state

The `NowPlayingUiState` shared snapshot and Media3 reconnect synchronization were merged
through PR #21. The Owner accepted the manual device suite, while one reconnect paused-state
retention assertion remains unresolved. Gate 3 is **not** reported as a complete PASS. Keep
that risk visible in follow-up work; do not restart its device cycle without a new Owner
decision.

## Opus/Ogg support and Release 2.5.2

Content-based audio identification, OpusTags metadata/lyrics/artwork parsing, and cached
track retention on transient provider reads were merged through PR #22. The Owner's Opus
device check passed 6/6. The signed 2.5.2 APK is for personal use only; the public binary
distribution gate remains closed.

## Phase 6B-2: mini-player MVP (merged)

PR #24 was merged on 2026-11-28 at `429b9ed14d5d4dfd10cbec72f035aa648196f50d`.
Its tested PR head, `7e23d7899480292418cc657ff1b7594ac70d39b7`, matched the Owner's
FoundationClosure device-validation target. The Owner reported 12/12 manual checks passed.
This aggregate Owner result is device evidence, not a Cloud test result. The Owner's
qualitative experience of responsiveness is likewise distinct from quantitative frame-time,
jank, or memory measurements; no such measurements are recorded here.

The mini-player uses the shared `NowPlayingUiState`, remains behind its internal feature
switch, and is hidden when no track is current or the full player is open. The Gate 3
reconnect paused-retention assertion remains an unresolved risk; its device cycle was not
restarted as part of Phase 6B-2.

## Verification status

The v3.0.1 and v3.0.0 rows are current. The rows for earlier phases are historical evidence.

| Area | State | Evidence / limit |
| --- | --- | --- |
| v3.0.1 changes, required CI | PASS | Android validation, CodeQL, fresh-extraction compliance, and LGPL relink passed at the merged heads of PR #39, #40, #41, and #43. After PR #42 and #46–#63 were merged, Android validation, CodeQL, and fresh-extraction compliance passed on `main` at `5a2a6e50e`. |
| v3.0.1 changes, Owner device validation | PASS (Owner-reported) | 6/6 requested Pixel 7a checks on a debug build of PR #39, #40, #41, and #43. Later changes are not covered; see the next two rows. The production update from 3.0.0 has not been performed. |
| v3.0.1 sleep timer (PR #63), Owner device validation | PARTIAL (Owner-reported) | The Owner reported on 2026-12-29 that the timer stopped playback on time. The tested build was not recorded. The timer after Android has discarded the screen remains UNVERIFIED. |
| v3.0.1 later changes, device validation | UNVERIFIED | The library refresh change (PR #45) and PR #47–#60 and #62. |
| v3.0.0 required CI | PASS | Android validation, CodeQL, fresh-extraction compliance, and LGPL relink passed at the approved PR #37 head `6d94f9f`. |
| v3.0.0 Owner device validation | PASS (Owner-reported) | 56/56 in aggregate: Phase 9A 8/8, 9B 8/8, 9C 21/21, 10A-R2 9/9, 10C 10/10. |
| v3.0.0 production update from 2.5.2 | PASS (Owner-reported) | Phase 10C: in-place update with existing data and permissions retained. |
| v3.0.0 signed APK identity | NOT RECORDED | No signed-APK SHA-256 or certificate fingerprint was available; the unsigned hash is in the release decision record. |
| PR #22 required CI | PASS | Android validation, CodeQL, LGPL relink, and fresh-extraction compliance all succeeded at head `8e0e597a`; 389 unit tests passed. |
| PR #24 required CI | PASS | All six check-runs succeeded at tested head `7e23d7899480292418cc657ff1b7594ac70d39b7`. |
| Phase 6B-2 Cloud unit tests | PASS | 393 unit tests passed in the PR validation run. |
| Phase 6B-2 Owner device validation | PASS (Owner-reported) | Owner reported 12/12 manual checks passed on the matching FoundationClosure target. |
| Phase 6B-2 quantitative performance | NOT MEASURED | No frame-time, jank, or memory measurements are represented by the Owner's aggregate manual result. |
| Release 2.5.2 identity | PASS | `com.flactify`, versionCode 17 / versionName 2.5.2. Signed APK SHA-256 is recorded in `CHANGELOG.md`. |
| Signed APK and source match | PASS | Owner-provided APK hash verified; 218 non-signature ZIP entries match the Cloud-built unsigned APK from `26b26fe`; three v1 `META-INF` signing entries were added and APK Signing Scheme v2/v3 verify. |
| Pixel 7a update and Owner validation | PASS (Owner-reported) | Existing-key update succeeded; no extra device test was run for this closure. |
| 16 KiB alignment / runtime notices | PASS | Cloud unsigned artifact passed ZIP and ELF alignment checks; packaged LGPL-2.1, Steam Audio, and CIPIC notices are present. Signing did not change payload entries. |
| Gate 3 reconnect paused retention | OPEN RISK | A device assertion remains unresolved. Gate 3 is not called fully successful. |
| Public APK/AAB distribution | BLOCKED | The personal release was delivered privately. No general-public binary release was made. |

## Phase 6B gates

1. **Gate 3 — NowPlaying contract:** implementation is merged. Preserve the reconnect
   paused-retention finding as an open risk; do not claim full Gate 3 closure.
2. **Phase 6B-2 — Mini-player MVP:** merged through PR #24 and accepted after Owner-reported
   12/12 manual device checks. See [`MINIPLAYER_SPEC.md`](MINIPLAYER_SPEC.md). Keep the Gate 3
   risk open; the manual acceptance does not close that separate finding.
3. **Gate 5 — UX polish and stability:** the Phase 8 and Phase 9 improvements were merged
   through PR #37. Device validation of any later change remains a separate Owner gate.


## Non-negotiable constraints

- Change product behavior only within the scope the Owner has authorized.
- Merge to `main` only through a reviewed PR and normal branch protections.
- Do not publish APK/AAB artifacts or releases to the general public without a separate
  Owner decision and cleared binary-license gate.
- Keep personal-use signed binaries in owner-only storage; never commit them or upload signing
  material to Codex Cloud.
- Do not add signing keys, keystores, real Last.fm credentials, device serials, or personal
  paths to the repository.
- Do not import private archive history or add the archive as a remote.
- Device-only results must never be reported as cloud PASS.

## Phase 7G and Phase 8 (history, merged through PR #37)

The heads of PR #29–#32 and #34–#36 are ancestors of PR #37 and reached `main` with it. This
section keeps the record as written before that merge; its branch, PR, and "unmerged" states
are no longer current.

On 2026-11-28 the Owner accepted the Phase 7G product candidate and authorized Phase 8
autonomous development from the exact Phase 7G HEAD above. The cumulative Phase 7G candidate
is recorded in Draft PR #31; it has not been merged. At its recorded HEAD, 474 JVM tests,
Android validation, CodeQL (Java/Kotlin and C/C++), LGPL relink, and fresh-extraction
Compliance passed. FoundationClosure was built for Owner validation; no Phase 7G device run
was performed.

Phase 8 may investigate and implement safe ReplayGain/DSP, Spatial/gapless, large-library and
SAF, data-protection/interoperability, UI/UX, OSS, and performance improvements under the
dated decision in `OWNER_DECISIONS.md`. Keep high-risk DSP and storage work isolated until
numeric safety, reversibility, licensing, and regression evidence are established. A
Cloud-only result never establishes listening quality, device performance, or the unresolved
Gate 3 paused-retention behavior.

### Phase 8 implementation checkpoint (2026-11-28)

The dedicated branch `phase8/autonomous-development` was created from the authorized
Phase 7G base. At this checkpoint the cumulative candidate has product and internal changes
on top of `b69d1e6`; it is not merged. PRs #29, #30, and #31 and the stable 2.5.2 release
remain untouched.

| Work | State | Evidence / remaining limit |
| --- | --- | --- |
| Large audio scan fallback | IMPLEMENTED | Seekable SAF descriptor metadata path avoids whole-file copies above the retained 1 GiB staging limit; synthetic scanner metadata tests pass. Embedded artwork is omitted on the oversized fallback. |
| Tag edit staging safety | IMPLEMENTED | Bounded 64 KiB copy loops, 1 GiB source/output ceiling, free-space preflight, cancellation checks, and existing recovery/readback preserved; `TagEditorTest` passes. |
| Opus multi-value preservation | CORE_ONLY | Multi-value tags and untouched lyrics/ReplayGain/artwork preservation are covered by synthetic tests; no personal media used. |
| Backup recovery | IMPLEMENTED | A durable pending-restore journal is exposed in Settings with retry/discard actions, bounded preview counts, exception feedback, single-flight controls, and immediate favorites/playlists/statistics refresh after successful recovery. |
| M3U relative SAF resolver | CORE_ONLY | Safe resolver handles Unicode, percent-encoding, separators, traversal and URI-scheme rejection, and ambiguous matches; production import remains exact-URI-only because provider document IDs are opaque and no already-enumerated relative-path index exists. A second full SAF traversal on import was deferred to avoid unbounded UI/provider I/O; relative paths remain unresolved until paths can be carried from the normal scan. |
| Player and lyrics layout | IMPLEMENTED | Navigation-bar inset and weighted lyrics list changes; related UI tests pass. |
| ReplayGain playback correction | POC / BLOCKED | Numeric PCM prototype passed 13 tests; safe Media3 item-transition synchronization and direct/offload/spatial bypass are unresolved, so no correction is applied to playback. |
| Parametric EQ | POC | Default-disconnected RBJ biquad engine passed stability/headroom tests. No listening-quality claim. |
| Performance | POC / UNVERIFIED on device | One cold synthetic JVM pass: 1k grouping/search/cache write-read 12.280/15.885/25.892 ms; 10k 11.498/9.423/33.018 ms; 50k 63.717/30.012/149.010 ms; 50k JSON cache 6,361,850 bytes. No heap/PSS, device jank, SAF-provider latency, or frame-time measurement. |
| UI screenshot validation | POC | Existing isolated Compose smoke render passed, but it does not draw product screens; product screenshot verification remains unavailable without dependency changes. |

At candidate revision `fe4c003254d82010987182854b6fa8c6cd1523b2`, Cloud verification passed:
483 JVM tests, full `test` lifecycle, lint, Debug APK, ReleaseValidation/R8, FoundationClosure
APK, FoundationClosure instrumentation compilation, 16 KiB APK ZIP/native ELF checks, and
LGPL relink proof. The debug APK is 52.66 MiB and unsigned ReleaseValidation APK is 35 MiB.
A controlled same-variant debug build comparison measured 54,793,946 bytes at Phase 7G
baseline `b69d1e6` and 55,213,658 bytes at the Phase 8 candidate (+419,712 bytes / 409.9
KiB). This is debug APK size only, not a production APK delta. GitHub CodeQL Java/Kotlin and
C/C++, Fresh-extraction compliance, and LGPL relink passed on earlier candidate revisions.
The backup recovery Settings UI and single-flight controls were subsequently completed. One
later JVM run exposed an existing test-order failure: `PlayerViewModelDirectorySwitchTest`
created its `UnconfinedTestDispatcher` before `Dispatchers.Main` was configured. The test now
uses an explicit scheduler; final verification is running on the exact candidate source.
Owner device checks remain unperformed.

The candidate is intended for a Draft PR against `main`; no merge, production signing,
production release, public distribution, or device operation is authorized.

## Documentation map

| Document | Purpose |
| --- | --- |
| [`OWNER_DECISIONS.md`](OWNER_DECISIONS.md) | Active and superseded Owner decisions |
| [`NOWPLAYING_CONTRACT.md`](NOWPLAYING_CONTRACT.md) | Normative shared playback-state contract |
| [`MINIPLAYER_SPEC.md`](MINIPLAYER_SPEC.md) | Mini-player scope, preconditions, and test gates |
| [`CLOUD_DEVELOPMENT.md`](CLOUD_DEVELOPMENT.md) | Codex Cloud setup, network, caches, and test split |

For repository identity and mutation safety, follow [`../../AGENTS.md`](../../AGENTS.md).
