# Plan: Player overlay restyle — Nuvio reference (VOD + minimal Live)

Status: DRAFT — awaiting Karan's approval. No implementation starts
before the plan is approved (planner gate).

Karan's words: "This is what I want the player in our app to look
like" / "Refer to nuvio app" / "Use asdf and impl this" — with a
reference photo of the Nuvio app player (Power, S4 E8).

## Goal and user-visible behavior

Restyle the in-app player overlay to match the Nuvio reference
photo: full-screen video with controls overlaid on a dark gradient
scrim rising from the bottom edge; the title and episode line move
from the top header to the bottom-left, above a single thin
full-width seek bar; a large circular play/pause button anchors a
control row under the bar; elapsed/total sits at the bottom-right;
and a clock block (current time + "Ends at …") sits at the
top-right. This is a visuals-and-information restyle of the
existing overlay only — every control shown already exists today,
playback behavior is unchanged, and Live TV gains a minimal
overlay in the same visual language (it has none today). No
next-episode button and no in-player episodes list: the player has
no next-episode capability today (see Non-goals), and this plan
does not fabricate one.

## Reference layout (from Karan's photo)

- Full-screen video; controls overlaid on a dark gradient scrim
  rising from the bottom edge.
- TOP-RIGHT: current time ("11:48 PM", bold) with
  "Ends at 12:37 AM" under it, right-aligned.
- BOTTOM-LEFT above the seek bar: title in large bold text
  ("Power", ~30sp), beneath it the episode line
  ("S4 E8 • It's Done", ~14sp).
- SEEK BAR: one thin full-width bar directly under the title
  block — played portion bright white, remainder dim.
- CONTROL ROW (bottom-left, under the seek bar): a LARGE circular
  filled play/pause button (~60dp, white fill, dark glyph), then
  flat white icon buttons.
- Elapsed/total ("9:14 / 58:17") at BOTTOM-RIGHT, vertically
  aligned with the control row.

The photo also shows icons this app has no capability behind
(next-episode, a cast/cloud-style action, a people/group action, a
chevron for more actions). Those are NOT copied — see Non-goals.
Only the layout, hierarchy, and the controls listed under Design
are adopted.

## Always-on rules touched (named per planner gate)

- **App identity** (`asdf/rules/always-on.md`): untouched. No
  change to the app name, the application ID
  (`xyz.billybishop4.fleet.tv.dev`), or the code namespace.
- **Playback**: ExoPlayer (Media3) remains the only player; native
  Android views only, no JS UI, no Compose. This plan changes
  overlay views only, not the engine.
- **User data**: preserved. No migration, no wipe, no change to
  what is recorded (see the progress-recording invariant in
  Non-goals). No default IPTV profiles are shipped or restored.
- **Secrets**: none involved. No portal URLs, MACs, or credentials
  in code, tests, fixtures, or this plan.
- **Platform floor**: API 24 compatible; Kotlin only for new code;
  no new dependencies, no new permissions; no version name/code
  change inside this feature (file-scoped rule for
  `build.gradle.kts`).
- **File-scoped rules touched** (`asdf/rules/file-scoped.md`,
  `app/` + Stalker/IPTV): TV-first UX — D-pad navigable, focus
  always visible, OK selects, Back behaves predictably, focus
  order checked for the rewired graph; "Live playback has no seek
  bar" is preserved (the Live overlay below has no seek bar and
  no seek keys). One feature on one branch
  (`feature/player-overlay-nuvio`); no drive-by refactors.

No always-on rule needs breaking. If implementation finds one
does, stop and escalate to Karan instead of planning around it.

## Current state (verified in code at main 655f790)

- VOD overlay is `VodControls.kt`: title + episode are at the TOP
  in a header (17sp / 11sp) with a close button top-right; the
  bottom panel is one row — [rewind 44dp, play 44dp, forward 44dp]
  + a SeekBar strip (elapsed bottom-left and "−remaining"
  bottom-right INSIDE the strip) + a combined "Audio & subtitles"
  button + a picture-controls button (tag `"vod-options"`).
  Auto-hide 5s, 250ms ticker, show-on-key via `dispatchKey`,
  subtitle inset published from the panel height
  (`controlsInset`). Key semantics: D-pad focus graph wired by
  hand, Left/Right on the bar seeks with hold acceleration, OK
  toggles play, Back dismisses the overlay then exits
  (`MainActivity.handleOnBackPressed` →
  `playback.dismissControls()`).
- The combined "Audio & subtitles" button opens a 2-item dialog,
  then `chooseTrack(type)`.
- Live TV has NO overlay: `NativePlayback` (`Playback.kt`) creates
  `VodControls` only when `!watch.live`; for live, `dispatchKey`
  swallows transport keys and MENU opens picture controls.
  `LivePlayer` (a `ForwardingPlayer`) exposes play/pause only.
- Watch model (`Models.kt`): `Watch(title: Title, stream,
  episode: Episode?, headers, live, provider, channel)`.
  `Episode.label` is `"S$season · E$number  $name"` — NOT the
  photo's format, so the episode line needs a display formatter
  (see Pure helpers), not `Episode.label` verbatim.
- There is NO next-episode capability in the player:
  `NativePlayback` has no next-episode wiring and `Watch` carries
  no next-episode stream.

## Design

### 1. VOD overlay — new layout (`VodControls.kt` restructure)

Visuals and information only; the view is restructured, the
playback wiring behind it is not.

- **Bottom scrim.** The whole bottom block sits on a dark
  gradient scrim rising from the bottom edge (transparent at the
  top of the block, dark at the screen edge), in place of the
  current flat panel background. The scrim is part of the bottom
  block, so it shows and hides with the overlay.
- **Title block (bottom-left, above the seek bar).** Title in
  28sp bold; beneath it the episode line in 14sp, produced by
  `episodeLine(episode)` (see Pure helpers) from the `Watch`
  metadata. A movie (`episode == null`) shows the title only —
  no empty second line. Long titles/episode names ellipsize on
  one line rather than wrapping into the video.
- **Seek bar.** One thin full-width bar directly under the title
  block. This is the EXISTING `SeekBar` with its existing custom
  drawable (played portion bright white, remainder dim) and its
  existing key handling (Left/Right seek with hold acceleration)
  — restyled in placement/size only, not reimplemented.
- **Control row (under the seek bar, bottom-left).** In order:
  1. **Play/pause — the anchor.** 60dp circular button, white
     filled circle, dark play/pause glyph, with an unmissable
     focus ring. It remains the initial focus target.
  2. **Rewind** — existing ±`seekSeconds` behavior, unchanged.
  3. **Forward** — existing ±`seekSeconds` behavior, unchanged.
  4. **Subtitles (CC icon)** — NEW button, split out of the
     combined button: calls the existing
     `chooseTrack(C.TRACK_TYPE_TEXT)` directly.
  5. **Audio-track icon** — NEW button, split out of the combined
     button: calls the existing
     `chooseTrack(C.TRACK_TYPE_AUDIO)` directly.
  6. **Picture controls** — the existing button, keeping the tag
     `"vod-options"` verbatim: `Playback.kt` looks that tag up
     for focus restore, so the tag is a contract, not a detail.
  The combined "Audio & subtitles" button and its 2-item dialog
  are removed. Splitting it is the same capability with one less
  dialog level — a deliberate win for the 50s–60s user base
  (plain, direct buttons over a two-step chooser). Secondary
  buttons are flat white icons at ≥48dp touch/focus targets.
- **Elapsed/total (bottom-right).** ONE text, `"9:14 / 58:17"`,
  from `formatElapsedTotal(positionMs, durationMs)`, 14sp,
  vertically aligned with the control row. It REPLACES the
  current pair (elapsed inside the strip + "−remaining"); the
  "−remaining" readout is dropped, matching the reference.
- **Top header removed.** The top header (title/episode at
  17sp/11sp) and its close button are deleted. Back-key exit
  semantics are unchanged: Back dismisses the overlay, then exits
  playback, via the existing
  `MainActivity.handleOnBackPressed` → `dismissControls()` path.
  No on-screen close affordance is needed because Back is the
  established exit on every screen.
- **Clock block (top-right).** Two right-aligned lines: current
  time in bold ~16sp (`clockText(nowMs)`), and beneath it
  "Ends at h:mm a" in ~13sp (`endsAtText(nowMs, positionMs,
  durationMs)`). Updated on the EXISTING 250ms ticker — no new
  timer. Ends-at = now + (duration − position); it is shown only
  when the duration is known (> 0) and hidden otherwise (helper
  returns null → line GONE). The clock line itself is always
  shown while the overlay is visible. The clock block is
  informational only: not focusable, never in the focus graph.
- **Subtitle inset.** Subtitle inset publishing stays driven by
  the bottom panel's height (`controlsInset`) — but "the panel"
  is now the whole bottom block: title block + seek bar + control
  row (plus its padding/scrim extent). Implementation must
  measure and publish the new block's height exactly as today, so
  subtitles ride above the controls by the same mechanism; only
  the measured height value changes.

### 2. Pure helpers (new file `PlayerOverlay.kt`)

Extracted as pure, JVM-testable functions (suggested file
`PlayerOverlay.kt`, same package) so the formatting is pinned by
tests instead of living inside the view:

- `clockText(nowMs: Long): String` — wall-clock time of `nowMs`,
  format `h:mm a`, `Locale.US` (e.g. "11:48 PM").
- `endsAtText(nowMs: Long, positionMs: Long, durationMs: Long):
  String?` — `"Ends at " + clockText(nowMs + (durationMs -
  positionMs))`; returns null when the duration is unknown
  (`durationMs <= 0`). No clamping invention: if position exceeds
  duration the arithmetic is still now + the (negative) remainder,
  matching "ends at" semantics; tests pin the normal cases below.
- `formatElapsedTotal(positionMs: Long, durationMs: Long):
  String` — `"9:14 / 58:17"`: each side formatted as `m:ss` under
  an hour and `h:mm:ss` at/over an hour (the existing elapsed
  formatting convention, applied to both sides).
- `episodeLine(episode: Episode?): String?` —
  `"S{season} E{number} • {name}"` (e.g. "S4 E8 • It's Done");
  when the episode name is absent/blank, just `"S{season}
  E{number}"` with no trailing separator; null when `episode` is
  null (movie → no line). This is a display formatter only —
  `Episode.label` itself is NOT changed (other surfaces use it).

`VodControls` calls these helpers on its existing ticker; it
keeps no formatting logic of its own.

### 3. Live TV adaptation (explicit, minimal)

Live gets an overlay in the same visual language, built only from
capabilities `LivePlayer` actually has:

- **Same bottom scrim**, with the channel name
  (`watch.title.name`) in the title slot (28sp bold). No episode
  line (live has no episode).
- **Clock top-right, clock line only — NO "Ends at".** Programme
  end metadata is not part of `Watch`. `GuideProgram` exists in
  `LiveScreen` but is NOT plumbed into playback, and this plan
  does NOT invent EPG plumbing to get it. If Karan later wants
  "Ends at" on live, that is a separate feature with its own
  plan.
- **One transport control: the big play/pause button** (same 60dp
  white-filled circle, same focus ring), because `LivePlayer`
  supports play/pause only. NO seek bar (file-scoped rule: live
  playback has no seek bar), NO rewind/forward, and live seek keys
  remain inert exactly as today. Subtitle/audio/picture-controls
  buttons are NOT added to live in this plan — live's existing
  route to picture controls is MENU (below), and widening live's
  track controls is out of scope.
- **Show/hide like VOD:** shown on key press via the same
  show-on-key path, auto-hides after 5s, and Back dismisses the
  overlay then exits via the existing `dismissControls()` path —
  which means `NativePlayback.dismissControls()` must cover the
  live overlay too (today there is nothing to dismiss for live;
  the implementation step extends it, and the manual check proves
  Back still exits live playback in two presses / one press when
  the overlay is already hidden, exactly as the current contract).
- **MENU → picture controls behavior is unchanged.**
- Implementation shape for the implementer to confirm against the
  code: either a small live mode inside the restructured controls
  view or a sibling minimal view constructed by `NativePlayback`
  for `watch.live` — either is acceptable provided the invariants
  hold (no seek surface, play/pause only, `dismissControls`
  coverage). The plan does not mandate reusing `VodControls`
  wholesale if that would drag VOD-only controls into live.

### 4. Sizing (50s–60s user base — standing constraint)

| Element | Size |
|---|---|
| Title | 28sp bold |
| Episode line | 14sp |
| Elapsed/total | 14sp |
| Clock | 16sp bold |
| Ends-at | 13sp |
| Play/pause button | 60dp circle, white fill, dark glyph, unmissable focus ring |
| Secondary buttons (rewind, forward, CC, audio, picture) | ≥48dp touch/focus targets, flat white icons |

Plain-language content descriptions on every button ("Play"/
"Pause", "Rewind", "Forward", "Subtitles", "Audio track",
"Picture controls") — no hidden or long-press-only actions are
introduced; every action is a visible, focusable button.

## Non-goals / invariants (explicit)

Behaviorally byte-for-byte unchanged:

- Playback engine (Media3 ExoPlayer), connect/retry logic, and
  stream selection.
- Seek behavior, including Left/Right hold acceleration on the
  seek bar and the ±`seekSeconds` rewind/forward steps.
- Auto-hide timing (5s) and the 250ms ticker cadence.
- Audio-language preference (`preferredAudioLanguage`) resolution.
- Progress recording rules: `Watch.recordsProgress` is untouched —
  in particular VOD plays still record NO progress (no Continue
  Watching entries, no per-episode resume from the VOD tab), and
  Live / On-Demand history and resume are unchanged.
- Back-key contract: overlay dismiss first, then exit.

Explicit non-goals:

- **No next-episode button and no in-player episodes list.** The
  capability does not exist (`Watch` carries no next-episode
  stream; `NativePlayback` has no such wiring). The reference
  photo's next-track icon is not copied. Adding next-episode
  playback is a separate feature requiring its own plan.
- No other photo-only actions (cast/cloud, people/group,
  overflow chevron) — no capability backs them.
- No EPG/guide plumbing into playback for live "Ends at".
- No changes to `Episode.label`, browse/detail screens, the
  shell, Settings, or any non-player surface.
- No new dependencies, no new permissions, no API-level raise,
  no version bump in this branch.

## Steps (each independently testable)

1. **Pure helpers + tests.** Add `PlayerOverlay.kt` with
   `clockText`, `endsAtText`, `formatElapsedTotal`, `episodeLine`
   and the new pure-JVM suite (see Test strategy). Testable:
   the new suite passes standalone; nothing else changes.
2. **VOD overlay restructure.** Rebuild `VodControls.kt` per
   Design §1: scrim + bottom block (title block, existing SeekBar,
   control row with the split CC/audio buttons and the 60dp play
   button, elapsed/total bottom-right), clock block top-right,
   top header + close button removed, `"vod-options"` tag kept,
   focus graph rewired by hand (initial focus = play button),
   subtitle inset published from the new bottom block's height.
   Testable: pure-JVM suites stay green; manual TV check list
   (VOD items) passes.
3. **Split-button wiring check.** Confirm CC calls
   `chooseTrack(C.TRACK_TYPE_TEXT)` and the audio button calls
   `chooseTrack(C.TRACK_TYPE_AUDIO)` directly, and the old
   combined button + 2-item dialog are gone (no dead code left).
   Testable: code inspection + TV check (each button opens the
   correct track chooser in one press).
4. **Live minimal overlay.** Construct the live overlay per
   Design §3 in `Playback.kt` (`NativePlayback`), extend
   `dismissControls()` to cover it, keep MENU → picture controls
   and inert live seek keys. Testable: pure-JVM suites stay
   green; manual TV check list (Live items) passes.
5. **Reviews + APK.** @code-reviewer and @security-reviewer on
   the branch diff (a security fail blocks merge); build via the
   manual pipeline; `~/workspace/verify-apk.sh` must print
   APK GATE: PASS; deliver the APK for Karan's TV check. No merge
   or push without Karan's go-ahead.

## Affected files

- `app/src/main/java/xyz/billybishop4/fleet/tv/VodControls.kt` —
  restructured (layout, scrim, clock block, split buttons, focus
  graph, inset source height).
- `app/src/main/java/xyz/billybishop4/fleet/tv/PlayerOverlay.kt` —
  NEW: the pure formatting helpers.
- `app/src/main/java/xyz/billybishop4/fleet/tv/Playback.kt` —
  live overlay construction in `NativePlayback`;
  `dismissControls()` extended to live. (`"vod-options"` focus
  restore lookup is unchanged.)
- New pure-JVM test suite for the helpers (alongside the existing
  suites, e.g. `PlayerOverlayTest`).
- This plan: `asdf/plans/player-overlay-nuvio.md`.

No changes expected to `Models.kt` (`Watch`/`Episode` are read,
not modified), `MainActivity.kt` (the Back contract is already
the existing path), or any Stalker/Stremio code.

## Risks

- **Focus graph rewiring (highest risk).** The D-pad graph is
  wired by hand; moving the title, deleting the header/close
  button, splitting one button into two, and enlarging the play
  button all change the graph. A missed edge strands focus or
  makes a button unreachable. Mitigation: initial focus stays on
  play; the TV check walks every button in both directions,
  including seek-bar ↔ control-row transitions and focus restore
  after the picture-controls dialog (`"vod-options"`).
- **Subtitle inset change.** The inset is published from the
  panel height; the new bottom block is taller (title + bar +
  row), so subtitles will sit higher while the overlay is up.
  That is intended (they must clear the whole block), but a
  mis-measured height would overlap subtitles with controls or
  float them too high. Mitigation: measure the whole block as
  one unit; TV check with subtitles on, overlay shown and hidden.
- **Live overlay key routing.** Live currently swallows transport
  keys and has no overlay to dismiss; adding one touches
  `dispatchKey` and `dismissControls()`. A routing mistake could
  break Back-to-exit on live or let seek keys act on a player
  that cannot seek. Mitigation: live seek keys stay inert by
  construction (no seek surface is built); TV check covers Back
  with overlay shown/hidden and MENU → picture controls.
- **Clock/ends-at correctness.** Ends-at depends on duration
  being known and on position/duration units (ms) matching the
  ticker's existing values. Mitigation: the pure helpers are
  unit-tested (midnight crossover, unknown duration); ends-at is
  hidden, never guessed, when duration is unknown.
- **App-data impact:** none — no stored data is read differently
  or written at all.
- **Playback impact:** none by design — no engine, connect, or
  seek-logic changes; the risk surface is view/focus code only.
- **API-24 compatibility:** gradient drawables, circular button
  backgrounds, and `SimpleDateFormat("h:mm a", Locale.US)` are
  all API 24-safe; no new dependencies. The manual APK pipeline
  and gate remain the verification route on this VM (Gradle
  cannot run here).

## Test strategy

- **Pure-JVM suites (automated):** baseline is 94/94 at main
  655f790 and must stay green, plus the NEW helper suite:
  - `clockText`: AM, PM, midnight (12:xx AM), noon (12:xx PM).
  - `endsAtText`: normal case (now 11:48 PM + 49 min remaining →
    "Ends at 12:37 AM" — the photo's values); **ends-at across
    midnight**; unknown duration (`durationMs <= 0`) → null;
    fully-watched (position == duration) → ends at now.
  - `formatElapsedTotal`: both sides under an hour
    ("9:14 / 58:17"); **hour-long durations** ("1:02:03 /
    1:58:17"); zero position ("0:00 / 58:17").
  - `episodeLine`: with a name ("S4 E8 • It's Done"); without a
    name (season/number only, no trailing "•"); null episode →
    null.
  Run via the established pure-JVM route (kotlinc-embeddable +
  JUnit, per prior plans).
- **MockWebServer suites:** environmentally blocked on this VM
  (JVM TCP denied). If run, failure counts must match the
  pristine-main A/B baseline exactly; a delta is a real
  regression, not environment. This change touches no networking
  code, so no delta is expected.
- **Manual TV check (Karan's, on the delivered APK):**
  - VOD episode: overlay matches the reference — title 28sp +
    "S{season} E{number} • {name}" bottom-left, thin seek bar
    under it, 60dp play button focused on open, elapsed/total
    "m:ss / m:ss" bottom-right, clock + "Ends at …" top-right.
  - VOD movie: title only (no episode line); ends-at present.
  - VOD with unknown duration (if a fixture/stream provides one):
    clock shown, "Ends at" hidden.
  - Focus: D-pad reaches every control (play, rewind, forward,
    CC, audio, picture) and the seek bar, in both directions,
    with no stranded focus; focus returns correctly after the
    picture-controls dialog closes.
  - CC button opens subtitle selection in one press; audio
    button opens audio-track selection in one press; a chosen
    track applies as before.
  - Seek: Left/Right on the bar seeks, hold accelerates, exactly
    as before; rewind/forward step by the usual amount.
  - Subtitles: with subtitles on, they clear the whole bottom
    block while the overlay is up and return to the normal
    position when it auto-hides (5s).
  - Back: first press dismisses the overlay, second exits
    playback; OK toggles play/pause.
  - Progress rule: play a VOD title partway — it must NOT appear
    in Continue Watching (unchanged rule, regression check).
  - Live: any key shows the minimal overlay (channel name, clock
    with NO "Ends at", big play/pause only); play/pause works;
    seek keys do nothing; MENU still opens picture controls;
    overlay auto-hides in 5s; Back dismisses then exits.
  - Install is over-the-top on the existing `.dev` build; watch
    history, profiles, and add-ons intact afterwards.

## Outcome

Shipped 2026-11-28. Branch feature/player-overlay-nuvio: ab6dcc5
plan, 0916e35 pure formatters, b44d32e VOD restyle + split track
buttons, d9f04a0 minimal LiveControls, b4a71a3 instrumented-test
update, fee40ff dead-code sweep; merged to main at 5851c05 and
pushed. @code-reviewer: implementation approved, merge blocked
only on the stale VodControlsTest (fixed in b4a71a3) plus the
dead-code sweep (fee40ff). @security-reviewer: PASS on all items
(no secrets, no new logging/network/permissions, recordsProgress
untouched). Tests: PlayerOverlayTest 14/14 new; full pure-JVM run
173 tests with 46 failures byte-identical to pristine main
655f790 (environmental MockWebServer/JVM-TCP set). APK:
~/workspace/777tv-0.14.1-dev.apk, 6,432,448 bytes, SHA-256
c4473ec0…, APK GATE: PASS (only classes3.dex changed vs the
69c9f47d build; 666 → 682 defined classes, none missing).
Karan's TV check pending: focus walk on the new control row,
subtitle clearance over the whole bottom block, Live overlay
Back/MENU behaviour, VOD title still absent from Continue
Watching.
