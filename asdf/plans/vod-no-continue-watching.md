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

(pending)
