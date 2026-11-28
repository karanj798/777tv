# Plan: top section bar for Live TV / VOD switching

Status: approved by Karan 2026-11-28 ("Yea add one for VOD in the top",
approving the section-bar proposal; then "add one for VOD in the top")
Requested by: Karan — "Current problem, navigating between Live TV and
VOD is so hard."

## Problem (verified in code, 2026-11-28)

- The only path from Live TV to VOD is one standalone "VOD" button in the
  Live screen's header row (`LiveScreen.kt`), and the only way back is the
  Back stack. There is no persistent section switcher on either screen.
- VOD drill-down (season/episode pickers) is modal dialogs over
  `VodScreen`; leaving a deep browse to check Live means backing out and
  re-entering through the one button.

## Fix (minimal, no restyle, no new screens)

1. Shared tab control in `NativeUi.kt`:
   `Context.sectionTab(label, selected, click)` — an `action()` button
   styled like the app chrome tabs in `MainActivity.topBar()` (focused =
   raised with white stroke, selected = raised, otherwise transparent),
   tagged `button:Section <label>` so the existing focus-restore machinery
   (`MainActivity.restorePendingFocus` → `findTag`) can refocus it.
2. `LiveScreen.kt` header row: replace the standalone "VOD" button with
   two section tabs — "Live TV" (selected; OK moves focus into the
   screen's content via `focusTarget()`) and "VOD" (opens
   `Route.Vod(provider)`, the exact call the old button made). Provider
   title and Options stay untouched.
3. `VodScreen.kt` header row: add the same two tabs — "Live TV" (opens
   `Route.Channels(provider)`) and "VOD" (selected; OK moves focus into
   the content). Title and status text stay untouched.
4. Reachability: the bar is the first row of each screen's own layout, so
   it is pinned at the top at every browse level. DPAD Up chains through
   the existing geometric focus search (lists → search/genres row →
   header) exactly as it already did for the old VOD/Options buttons;
   Left/Right moves between the two tabs; Down from a tab re-enters the
   content below. Live's one-way list wrap is unchanged (Up at item 0
   still falls through to normal focus movement — which is what carries
   focus up to the bar).
5. Place preservation is the existing machinery, unchanged: switching
   goes through `FleetModel.open()`, `MainActivity` retires the screen
   saving its `saveState()` + focus token under its route key and
   restores both on return. `VodScreen` already saves/restores category,
   genre, loaded pages, selection and grid scroll; the Live screen keeps
   its category/channel/scroll the same way (channel group/query live in
   the model).

## Out of scope

- The full TiviMate-referenced UX redesign (mockup board approved,
  build on hold at Karan's word) — this is only the section bar.
- Restyling either screen, the app chrome tabs, or the drill-down
  dialogs; any change to playback, fetching, or the Stalker layer.
- Version bump (build stays 0.14.1 / versionCode 18, per fork practice).

## Tests

- Full app compile (25 sources) must pass on the kotlinc cluster.
- Pure-JVM tests that run on this VM: StalkerVodTest, StalkerSessionTest,
  StalkerFetchTest, AudioLanguageTest (MockWebServer suites fail
  environmentally here — JVM direct TCP denied — and are not a gate).
- Reviews: @code-reviewer, @security-reviewer.
- Manual-pipeline APK per the verification skill: defined-class parity
  vs the previous verified build (only the app dex changes; R classes
  for every AAR package present), same persistent keystore (f693872b…)
  so `adb install -r` works over the installed .dev build.
- Deliverable: updated ~/workspace/777tv-0.14.1-dev.apk
  (package xyz.billybishop4.fleet.tv.dev).
- TV check is Karan's: from Live TV, Up to the top → VOD tab → VOD opens;
  from VOD (incl. after opening a season/episode picker and backing out)
  Up to the top → Live TV tab → Live returns with category/channel place
  kept; VOD browse place is likewise kept on return.

## Outcome

(pending)
