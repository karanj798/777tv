# Plan: VOD plays excluded from Continue Watching + VOD Play button removed

Status: APPROVED by Karan 2026-11-28, two verbatim rules:

1. "Do not add content in continue watching if that content came from
   VOD tab."
2. "Also let's remove the play button there's no need for it."

The default reading of rule 1 was stated to Karan before approval:
portal-VOD plays record no progress/history entry at all. Resume and
Continue Watching are the same stored-progress machinery, so the
accepted consequence is no per-episode resume for portal VOD either.
Live TV and On-Demand (Stremio) behavior is unchanged.

## Rule 1 — exclude portal-VOD plays at the recording point

Facts from the code:

- The single recording point is `FleetModel.saveProgress(watch,
  positionMs, durationMs)` — the only writer of progress entries
  (`store.progress(Progress(...))`). Playback calls it on
  STATE_ENDED, periodically during playback, and on player detach.
  It currently records any watch with `!watch.live && positionMs > 0`.
- Continue Watching reads that same store: the On-Demand home builds
  the row from `FleetModel.progress` filtered `!finished &&
  positionMs > 0` (SearchScreen). Excluding at the recording point
  therefore removes portal-VOD items from Continue Watching going
  forward, with no change to the reading side.
- Origin is unambiguous on the `Watch`: portal VOD is the only
  non-live watch carrying a provider with no channel —
  `StalkerClient.vodWatch` builds `Watch(..., live = false,
  provider = provider, channel = null)` with a provider-scoped title
  id. Live watches carry `channel` and `live = true`; On-Demand
  watches (NativeBrowse) carry no provider at all.

Change:

- `Models.kt`, next to `Watch`: a pure predicate for the recording
  decision —
  `internal fun Watch.recordsProgress(): Boolean` returning
  `!live && !(provider != null && channel == null)`, with a comment
  naming the rule and its date. Pure and top-level so the pure-JVM
  cluster can test it without Android.
- `FleetModel.saveProgress` gates on `watch.recordsProgress()`
  (keeping its existing `positionMs > 0` condition). No other
  FleetModel, Playback, or Store code changes.
- Existing stored data is left alone: the rule governs new plays.
  Entries a user already has (from any source) keep their current
  handling — the always-on data-preservation rule forbids wiping
  app data to enforce a display rule, and Karan approved the
  going-forward reading.

Consequence, accepted: `FleetModel.resume()` reads the same store,
so portal-VOD titles stop accumulating resume positions (existing
positions already stored are untouched).

## Rule 2 — remove the Play button from the VOD album card

`VodScreen`'s album card carries a prominent "Play" action
(`a.action("Play", ...)`) wired to `startPlayback(selectedMovie)`.
Pressing OK on the focused list row already runs the identical
`startPlayback` / `playMovie` path, so the button is a duplicate
control. Remove it, nothing else:

- Delete the `play` view: its declaration, its `add(play, ...)` in
  the album-card column, and every reference — visibility toggles in
  `selectMovie`, `isEnabled` toggles in `selectCategory`,
  `pushLevel`, `popLevel`.
- Keep the row-click play path byte-for-byte identical.
- Fix the comments/KDoc that described the button (class doc's
  album-card contents; `startPlayback`'s "Defense in depth for the
  Play button" note — the `drillStack.isNotEmpty()` guard itself
  stays as a re-entry guard; `playMovie`'s "Play button, row clicks"
  doc becomes "row clicks").
- `playError` (the error label next to where the button sat) stays.
- No other screen changes: Live and On-Demand keep their buttons.

## Risks

- App data: none — no store format change, no deletion.
- Playback: the play path is untouched; only the duplicate entry
  point is removed. Focus loses one stop in the album card (the
  button was focusable); row focus and OK are unaffected.
- API 24: no new APIs.

## Tests

- New pure-JVM test (`ProgressRecordingTest`): the three real Watch
  shapes — a portal-VOD watch as `vodWatch` builds it (provider set,
  channel null, live = false) records no progress; an On-Demand
  watch (no provider) records; a live watch (provider + channel,
  live = true) records nothing (unchanged existing behavior).
- Rule 2 is view code with no unit surface: verified by full app
  compile, code review, and the TV check below.
- All existing pure-JVM suites stay green: StalkerVodTest,
  StalkerSessionTest, StalkerFetchTest, AudioLanguageTest,
  GuideTest, QueryOptimizationTest.

## Manual check (TV, after install)

- Play a portal movie and an episode partway, back out: neither
  appears in Continue Watching on the On-Demand home; an On-Demand
  title played the same way still does.
- In the VOD tab, the album card shows poster/title/description
  with no Play button; OK on a focused row still plays (movie
  directly, show into its drill-down).

## Outcome

Shipped 2026-11-28. Implementation commit `86d5bc6` on
`feature/vod-no-continue-watching`, merged to main as `6a3523b`
and pushed (main + feature branch).

- **Rule 1:** `Watch.recordsProgress()` added in Models.kt
  (`!live && !(provider != null && channel == null)`);
  `FleetModel.saveProgress` gates on it. @code-reviewer verified
  exhaustively that portal VOD is the only non-live
  provider-without-channel watch shape in the codebase, so Live and
  On-Demand recording behavior is provably unchanged. Existing
  stored entries untouched, as planned.
- **Rule 2:** the Play button is gone from VodScreen (declaration,
  album-card layout entry, all visibility/enabled references,
  stale comments corrected). `selectedMovie` remains in use for
  focus tracking and saved browse state; the row-click →
  `startPlayback` path is byte-identical.

Reviews: @code-reviewer APPROVE (two low/info notes: the episode
fixture originally set a Watch.episode the real vodWatch leaves
null — fixture corrected to mirror the real shape and re-run 4/4;
and a note that the shape-based predicate will auto-exclude any
future provider-without-channel source, to be re-checked if one is
ever built). @security-reviewer PASS (fixtures synthetic only; no
new network/logging/permission surface; user data preserved —
only new portal-VOD progress writes stop).

Tests: full app compiles clean on the kotlinc cluster. Pure-JVM:
ProgressRecordingTest 4/4 (new — VOD movie, VOD episode,
On-Demand, live shapes), StalkerVodTest 27/27, StalkerSessionTest
11/11, StalkerFetchTest 4/4, AudioLanguageTest 3/3, GuideTest 3/3,
QueryOptimizationTest 6/6, ProtocolTest 6/6, VideoPictureTest 5/5.
The MockWebServer suites (StalkerTest, StalkerCacheTest,
AddonClientTest, RobustnessTest) fail with counts identical to
pristine main classes on this VM (environmental — JVM direct TCP
denied), not a regression.

APK: ~/workspace/777tv-0.14.1-dev.apk rebuilt via the manual
pipeline (kotlinc → d8 → swap classes3.dex → zipalign →
apksigner), 6,411,944 bytes, SHA-256
988a0cd70881fc6176768d2dc847db7c1d77b17a2e538e7f2e3d85f468027be9.
`verify-apk.sh`: APK GATE: PASS (signer f693872b…, zipalign OK,
resources.arsc Stored, manifest xyz.billybishop4.fleet.tv.dev,
11,909 defined classes). App-dex parity 657 → 656 defined
classes: the single delta is the removed
`VodScreen$$ExternalSyntheticLambda19` (the Play button's click
lambda); everything else is in-place body changes.

TV check is Karan's: play a portal movie/episode partway — it
must not appear in Continue Watching, while an On-Demand title
still does; the VOD album card shows no Play button and OK on a
row still plays.
