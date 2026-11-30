# Plan: TiviMate real reskin (shape tokens) + one consistent player + SVG icons

Status: APPROVED (Karan, 2026-11-29). Themes v1 (main 7075f5a)
shipped a TiviMate skin that only swapped colors; Karan rejected
it ("All you did was change colors lol") and approved the visual
target board (Space `777tv-tivimate-target-skin`) plus every open
decision: pill focus everywhere, poster-focus treatment for
On-Demand, the Live seek-slot treatment, the 21-icon SVG set,
and ONE consistent player UI as a hard requirement.

## 1. Shape tokens (extend `Theme.kt`, never replace the plumbing)

`AppTheme` gains geometry/type tokens. Default values are today's
exact geometry/sizes at the consuming sites — Default stays
pixel-equivalent and ThemeTest pins the new tokens the way v1
pinned colors.

| Token | Default | TiviMate | Consumed by |
|---|---|---|---|
| focusRadiusDp | 16 | 999 (capsule) | focused/pressed radius in `focusBackground()`, `listFocusBackground()`, LiveChannelRow bg, `Button.quiet()` |
| rowRadiusDp | 16 | 14 | resting/selected radius in the two focus helpers, field inputs |
| cardRadiusDp | 16 | 16 | PosterCard image + ring, VOD thumb, detail poster |
| panelRadiusDp | 16 | 18 | dialog windows (`styleDialog`, licenses), error row, ProfileCard |
| controlRadiusDp | 12 | 999 | player icon-button focused/pressed fill |
| rowGapDp | 3 | 8 | LiveChannelRow, VOD category buttons, Live group buttons (bottomMargin) |
| listGapDp | 6 | 8 | VodListRow bottomMargin, PosterCard margins |
| screenTitleSp | 25f | 28f | `heading()` |
| rowTitleSp | 14f | 19f | LiveChannelRow name paint, SettingRow name |
| vodRowTitleSp | 17f | 19f | VodListRow name |
| posterRingDp | 2 | 4 | PosterCard focused ring stroke width |
| posterFocusScale | 1f | 1.06f | PosterCard focused image scale (static state, no animation) |
| posterFocusEmphasis | false | true | PosterCard focused label → bold white (resting → muted under TiviMate only) |

`Context.round()` gains a `strokeDp: Int = 2` parameter (today's
hardcoded stroke) so the poster ring can be thicker under
TiviMate; every existing caller keeps dp(2).

No focus animations or scale anywhere else (approved v1 scope);
the poster scale is a focused-state value, set instantly.

## 2. Pill focus everywhere (TiviMate)

Automatic via §1 at every site already routed through the shared
helpers in v1: shell tabs, Settings rail + SettingRows, Live
group buttons + guide items, VOD category buttons + list rows,
StreamCards, episode buttons, action buttons. LiveChannelRow's
custom background takes `focusRadiusDp` too. The v1 exception
stands: framework AlertDialog buttons (`Button.quiet()`) keep
the dark focus fill (framework text would be unreadable on
white) — but they do take the pill radius.

## 3. One consistent player UI

`VodControls` + `LiveControls` merge into a single
`PlayerControls` (new file; both old files deleted,
`ControlIcon` deleted with them — §5 replaces it). One layout
for Live and VOD:

- Clock block top-right (clock; "Ends at" line only when a
  duration exists — VOD only in practice).
- Bottom scrim panel: title block (title; second line =
  episode line for VOD, current programme name for Live when
  the guide provides one), the seek slot, then the control row
  (big play/pause, rewind, forward, subtitles, audio, picture
  options) with elapsed/total at the row's end.
- Seek slot: VOD keeps the existing SeekBar with every current
  behavior (touch, hold-to-accelerate keys, queued seeks).
  Live shows a non-focusable slot view in the same 44dp slot:
  the current programme's progress as a filled bar when guide
  times exist, otherwise a LIVE indicator. State comes from
  the pure `liveSlot(nowMs, program)` / `currentProgram()`
  functions in PlayerOverlay.kt. NativePlayback fetches
  `Repository.guide(provider, channel)` (already cached) on
  live attach and refreshes it from the progress loop when the
  current programme ends or data is missing.
- Tags become `player-controls`, `player-panel`,
  `player-progress`, `player-play-pause`, `player-rewind`,
  `player-forward`, `player-subtitles`, `player-audio`,
  `player-options`, `player-title`, `player-episode`,
  `player-clock-block`; the androidTest VodControlsTest is
  renamed PlayerControlsTest with tags updated.
- Invariants: engine, retry flow, VOD seek behavior, 5s
  auto-hide, key semantics (Back dismisses controls first —
  `dismissControls()` now delegates to the one component;
  Live MENU → picture controls stays in Playback.dispatchKey,
  ahead of the component), preferredAudioLanguage,
  Watch.recordsProgress — all untouched. Live seek media keys
  stay consumed-inert; the LivePlayer wrapper still strips
  seek commands, so `canSeek()` is false on Live and the
  skip buttons render disabled exactly as VOD's do when a
  stream is unseekable. Subtitle/audio choosers now work on
  Live too (same track callbacks; a consequence of one UI,
  not a behavior change to any existing path). The subtitle
  inset callback is wired for Live as well. After picture
  controls close, Live returns focus to the video surface
  (today's behavior); VOD re-shows the overlay (today's).
- No next-episode button: the player has no such capability.

## 4. On-Demand poster focus

PosterCard (NativeAdapters.kt): the focused ring takes
`posterRingDp` + `cardRadiusDp`; under TiviMate the focused
poster scales to `posterFocusScale` and its label goes bold
white (resting label muted), driven by a focus listener +
bind-time state read. Default: scale 1f, ring dp(2), label as
today — pixel-identical.

## 5. SVG icons (approved set of 21)

The manual APK pipeline cannot add compiled resources (no
SDK 36 / Gradle on this VM; the delivered APK's resources.arsc
comes from the reference Gradle build). Icons are therefore
**genuine `android.graphics.drawable.VectorDrawable`s inflated
at runtime** from vector XML definitions held in `Icons.kt` —
the same format aapt2 compiles, crisp at any size, tinted per
use. One consistent minimal style (24×24 viewport, geometric
paths in the Material tradition; see THIRD_PARTY_NOTICES).

Set: play, pause, rewind, forward, CC, audio, settings gear,
search, star outline, star filled, check, back arrow,
chevron-right, plus, pencil, refresh, live/TV, film/VOD, grid,
clock, close X. The skip icons compose their numeral (the
configured seek seconds: 5/10/15/30) from stroke digit paths,
so the icon never lies about the interval — replacing
ControlIcon's dynamic canvas label.

Wired now (every font-glyph/emoji-style icon in an interactive
control is replaced):
- Player: play/pause (big button), rewind/forward, CC, audio,
  gear (picture options).
- LiveChannelRow favorite star: canvas `drawText("★")` →
  the star-filled VectorDrawable drawn with the focus-aware
  tint.
- VodScreen album-card favorite button: star outline/filled
  compound drawable, state-matched tint list; row meta
  "★ Favorite" → "Favorite".
- LiveScreen: favorites group label "★ Favorites" →
  "Favorites" + star-filled compound drawable on the group
  button; favoriteDescription() drops the glyph.
- DetailScreen "My list" button: "+ My list" / "✓ In My list"
  → plus/check compound drawables.
- SettingRow chevron "›" → chevron-right ImageView
  (duplicate-parent-state + focus tint list).
- AddonSettingsScreen "Options  ›" → "Options" + chevron
  ImageView, same treatment.
- ProviderForm advanced toggle: "+"/"−" suffix → plus/close
  compound drawables.
- SearchScreen: compound search icon swaps from
  R.drawable.ic_search to the set's search vector (one style).
- Rating stars in metadata text lines ("★ 8.5") are removed;
  the number stands alone — no "★"/"✓"/"›" glyphs remain in
  UI strings anywhere (an IconsTest source scan asserts this
  for the whole main source set).
Library-only for now (defined, tested, unused until a surface
needs them): back arrow, pencil, refresh, live/TV, film/VOD,
grid, clock, star outline outside the favorite button.

## 6. Out of scope / invariants

No navigation, behavior, or protocol changes beyond §3. No
new dependencies. All shipped features preserved: three-section
shell, VOD flag (default off), catalog cache, VOD
browse/search/local favorites, dead-token re-auth, Continue
Watching exclusion, themes v1 preference + live flip.

## Tests

- ThemeTest extended: Default geometry pins (every §1 token),
  TiviMate token pins.
- PlayerOverlayTest extended: `currentProgram` (inside,
  boundary start/end, none) and `liveSlot` (no programme →
  indicator; fraction math; clamping; degenerate programme →
  indicator).
- New IconsTest: the registry holds exactly the 21 approved
  names; every definition is well-formed vector XML with a
  path; skip-icon composition yields the requested seconds;
  source scan (when the tree is locatable) finds no banned
  glyphs and no ControlIcon references.
- Full pure-JVM suite green vs the environmental baseline
  (181 run / 46 MockWebServer failures on pristine main).

## Outcome

SHIPPED 2026-11-29 (merged to main @fce38c1, pushed to
karanj798/777tv). Commits: plan @9ac438a, implementation
@55b9b64, review fixes @98dcc9c, merge @fce38c1.

- §1 Shape tokens: AppTheme gained 13 geometry/type tokens;
  Default pins today's exact geometry/sizes (ThemeTest), TiviMate
  carries the board spec (capsule focus 999, rows 14dp/8dp gaps,
  cards 16, panels 18, type 28/19/19sp, poster ring 4 + scale
  1.06 + bold-white title emphasis). Routed through NativeUi
  helpers and every row/card/dialog surface; framework
  AlertDialog buttons keep the v1 dark-fill exception, now with
  the pill radius.
- §3 One player: VodControls + LiveControls deleted; the single
  PlayerControls overlay serves both modes. Live seek slot =
  current-programme progress (pure currentProgram/liveSlot in
  PlayerOverlay.kt) or a LIVE indicator; Playback refreshes guide
  data on Live attach and throttled thereafter. Subtitle/audio
  choosers and the subtitle inset now work on Live too.
- §5 Icons: the 21 approved icons as runtime-inflated
  VectorDrawables from embedded vector XML in Icons.kt (the
  manual pipeline cannot add compiled resources; the XML is
  aapt2-ready). Wired into the player, Live/VOD favorites, My
  List, settings chevrons, provider form, search; back/pencil/
  refresh/live-tv/film/grid/clock are library-only until a
  surface needs them.
- Reviews: security PASS (no secrets/scrub regression, XML
  parsing constant-only, guide data text-only, no new
  permissions/endpoints). Code review CHANGES REQUESTED, all six
  findings fixed in @98dcc9c (stale ★ Favorites androidTest
  labels; Live D-pad chain rebuilt from enabled buttons;
  #00000000 literal stroke fill + new on-device IconsRenderTest;
  PictureControls panelRadiusDp; Playback inert-consume fallback
  restored; digitsPathData refuses glyph-less digits), delta
  re-review APPROVE.
- Tests: pure-JVM suite 198 run / 46 failures, byte-identical to
  the environmental MockWebServer baseline; all new suites pass.
- APK: ~/workspace/777tv-0.14.1-dev.apk, 6,444,712 bytes,
  SHA-256 a4cee2dcfccb76e595a6b3f16f14919210bbde527d18223a99953d389c06726d,
  APK GATE: PASS (11,942 defined classes, persistent signature).
- Follow-ups: (1) IconsRenderTest has never run on a device (no
  emulator/adb/KVM on the build VM) — run it alongside Karan's TV
  check of this build; (2) Karan's TV check remains the
  behavioral gate for the reskin, the unified player, and the
  Live seek slot.
