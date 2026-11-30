# Plan: Selectable themes (Default + TiviMate) in Settings → Appearance

Status: PROPOSED (Karan's request, 2026-11-29, verbatim: "New
feature: as a user I want to be able to select a theme under
Appearance tab in the app. I like the default theme we have,
label this skin as default and introduce a similar skin like
Tivimate the one we went over from the space. Remember the
design language must be minimal and look nice.")

## Background

The earlier UX study (Space `777tv-minimal-ui`, direction
approved by Karan) modeled TiviMate 5.x with these tokens:
background #0B0F14–#10141B, panels #1D232D–#252C38, cells
#2A303C, focus = solid white pill with black text (its
signature), accent #2F80ED, secondary text #98A2B3, logo tiles
#262D38. This plan is ONLY the skin — no layout, navigation,
or behavior changes (the study's minimal scope stands).

## Design

### Theme tokens (new file `Theme.kt`)

One `AppTheme` data class of role-based color tokens (all
`Int`), two instances, resolved by name via
`appThemeFor(name)` (unknown → Default). A process-wide
`ThemeState.current` holds the active theme.

| Token | Role today | Default | TiviMate |
|---|---|---|---|
| background | INK (root, playback bg) | 0xFF080808 | 0xFF0B0F14 |
| panel | PANEL (cards, dialogs, fields) | 0xFF171717 | 0xFF1D232D |
| raised | RAISED (hover/selected fills) | 0xFF29292C | 0xFF252C38 |
| selectedFill | selected list-row fill where RAISED is used today | 0xFF29292C | 0xFF2A303C (study "cells") |
| muted | MUTED (secondary text) | 0xFFAAAAAF | 0xFF98A2B3 |
| text | primary text | 0xFFFFFFFF | 0xFFFFFFFF |
| focusFill | `focusBackground()` focused fill (buttons, setting rows) | 0xFF3A3A3D | 0xFFFFFFFF (white pill) |
| focusFillRow | focused fill at list-row/tab sites (RAISED today) | 0xFF29292C | 0xFFFFFFFF |
| channelFocusFill | LiveChannelRow focused fill | 0xFF39393C | 0xFFFFFFFF |
| pressedFill | `focusBackground()` pressed fill | 0xFF48484A | 0xFFD9E0E8 |
| focusStroke | stroke on focused fills | 0xFFFFFFFF | 0xFFFFFFFF |
| focusText | text on a focused fill | 0xFFFFFFFF | 0xFF0B0F14 (black on the pill) |
| focusMuted | secondary text on a focused fill | 0xFFAAAAAF | 0xFF4A5560 |
| prominentFill | unfocused prominent action button | 0xFFF3F3F6 | 0xFF2F80ED (accent) |
| prominentText | text on prominentFill | 0xFF080808 | 0xFFFFFFFF |
| seekProgress | player seek progress line/tint | 0xFFFFFFFF | 0xFF2F80ED |
| focusRing | player round-button focus ring | 0xFFFFD600 | 0xFF2F80ED |

Semantic colors stay literal in both skins (error 0xFFFFC4C4,
LIVE badge red, black scrims/shadows over video, white play
circle + black glyph — the last already matches both skins).

### Plumbing

- `NativeUi.kt`: `INK`, `PANEL`, `RAISED`, `MUTED` stop being
  `const val` and become getters over `ThemeState.current`
  (background/panel/raised/muted). Every existing call site
  (all in-package, none in const contexts — verified by grep)
  picks up the active theme at view-construction time with
  zero call-site changes. `WHITE` stays `Color.WHITE`.
- `focusBackground()` and `Context.action()`'s text
  ColorStateList resolve from the theme (focused/pressed text
  = focusText; prominent resting text = prominentText). Under
  Default every resolved value equals today's literal, so
  Default is pixel-identical by construction.
- New shared helper `Context.listFocusBackground(selectedFill,
  restingFill)` replaces the repeated inline
  `StateListDrawable` idiom (focused round(RAISED, WHITE) /
  selected / resting) at the list surfaces: shell tabs
  (MainActivity.makeTab), Settings page tabs, Live group
  buttons, VOD nav buttons, VodListRow, episode buttons,
  ProfileCard.primary, Live guide items. Under Default it
  reproduces each site's exact current drawable.
- Container rows whose children are plain TextViews
  (VodListRow name/meta, ProfileCard name/subtitle, guide
  item texts, SettingRow name/value/chevron) get
  focus-aware text via a `TextView.focusAwareText(muted)`
  helper: `duplicateParentState = true` + a ColorStateList
  (focused/pressed → focusText/focusMuted, resting →
  text/muted). Under Default the focused colors equal the
  resting colors, so nothing changes. SettingRow.bind()
  sets the value's ColorStateList (not a raw color) so the
  checked/unchecked distinction survives focus in both skins.
- `LiveChannelRow` (custom-drawn): focused background uses
  channelFocusFill/focusStroke tokens; `onDraw` picks paint
  colors from focus state (focused → focusText/focusMuted),
  with `onFocusChanged` → invalidate. Paint metrics are
  color-independent, so text shaping is untouched.
- Player overlay (VodControls/LiveControls): seek progress
  line + progressTint use seekProgress; the round-button
  focus ring uses focusRing; MUTED text follows the muted
  token. Scrim, shadows, play circle unchanged.
- `Button.quiet()` deliberately keeps the dark focus fill
  (round(RAISED, WHITE)) in BOTH skins: it styles AlertDialog
  buttons, whose text color is framework-controlled
  (colorAccent #F5F5F7) and would be unreadable on a white
  pill. Dialog window backgrounds still follow the panel
  token via styleDialog.

### Preference + live switch

- `Preferences` gains `theme: String = "Default"`, persisted
  as `"theme"` in the existing JSON; decode whitelists
  {"Default", "TiviMate"}, anything else → "Default".
  Pre-upgrade JSON without the key decodes to Default.
- Settings → Appearance, "Navigation" heading, after
  "Poster size": `choice("Theme", listOf("Default",
  "TiviMate"), { m.preferences.theme }) { ... }` — the page's
  existing choice idiom.
- `FleetModel.updatePreferences` applies the theme
  (`ThemeState.current = appThemeFor(preferences.theme)`)
  whenever preferences are stored; FleetModel init applies
  the stored theme before any screen is built.
- `MainActivity.render()` tracks the last-applied theme
  (like `lastLarge` for poster size): on change it forces a
  screen rebuild and refreshes the chrome — root background,
  error-row background, and the top bar (tabs rebuilt via
  syncTabs with builtSections reset; Settings button
  recreated). No restart. (A theme flip can only originate
  from Settings UI, never while the Player route is up, so
  the Player early-return in render() can't strand a stale
  skin on the overlay; the next playback picks the theme up
  at construction.)

### Known limits (accepted, documented)

- `styles.xml` windowBackground (#080808) is a static
  pre-first-frame color and stays; it is visible only before
  the first render.
- AlertDialog list internals (single/multi-choice rows) are
  framework-drawn; the dialog window and its buttons follow
  the theme as described above.
- Poster/backdrop images are content, not theme — untouched.

## Tests

New pure-JVM suite `ThemeTest`:

- Preferences: default theme is "Default"; "TiviMate"
  round-trips through json()/decode; a JSON without the key
  and a JSON with an unknown value both decode to "Default".
- Default theme tokens pin today's values (background
  0xFF080808, panel 0xFF171717, raised 0xFF29292C, muted
  0xFFAAAAAF, focusFill 0xFF3A3A3D, pressedFill 0xFF48484A,
  channelFocusFill 0xFF39393C, prominentFill 0xFFF3F3F6,
  focusText/seekProgress 0xFFFFFFFF, focusRing 0xFFFFD600) —
  Default cannot drift accidentally.
- TiviMate tokens pin the study values (background
  0xFF0B0F14, panel 0xFF1D232D, raised 0xFF252C38,
  selectedFill 0xFF2A303C, muted 0xFF98A2B3, focus fills
  0xFFFFFFFF, focusText 0xFF0B0F14, accent-bearing tokens
  prominentFill/seekProgress/focusRing = 0xFF2F80ED).
- `appThemeFor` falls back to Default for unknown names;
  flipping `ThemeState.current` is reflected by the
  INK/PANEL/RAISED/MUTED getters.

All existing suites stay green vs the known environmental
baseline (173 run / 46 MockWebServer failures, JVM TCP
denied — must match pristine-main counts).

## Out of scope

- Layout, navigation, behavior, protocol changes; new
  dependencies; a third skin; per-screen theme overrides.

## Outcome

SHIPPED 2026-11-29 on feature/themes (implementation 076c56f,
fix round 695267a), merged to main and pushed. As designed:

- `Theme.kt`: `AppTheme` with the 17 role tokens from the
  table; `appThemeFor` falls back to Default; `ThemeState`
  holds the active theme. `INK/PANEL/RAISED/MUTED` are now
  getters over it; `focusBackground()`, `action()` text
  colors, a shared `listFocusBackground()` at the 8 list
  sites, and `focusAwareText()` on container-row texts carry
  the white-pill treatment (Default resolves to today's exact
  literals everywhere — pinned by ThemeTest).
- Two deviations from the plan text, both approved in code
  review: (a) the shell tab's selected fill uses the
  `selectedFill` token, not panel — the parent code is
  `round(RAISED)` there, and panel would have drifted
  Default; (b) VodListRow's inner column also enables
  duplicate parent state, without which the focus state
  never reaches the name/meta grandchildren.
- Reviews: @security-reviewer PASS. @code-reviewer CHANGES
  REQUESTED on 076c56f (Default parity airtight; blockers
  were TiviMate-only: chrome built before the model applied
  a stored TiviMate theme on cold start; StreamCard, add-on
  rows, and the ProviderForm "Display VOD" checkbox kept
  white text on the white pill; Retry button not refreshed
  on a live flip) → fix round 695267a (model force-created
  at the top of onCreate; focus-aware text + duplicate-state
  chains on those surfaces; state-list label/tint on the
  checkbox; makeRetry() factory swapped in on a flip) →
  delta re-review APPROVE, Default exact in every state.
- Tests: ThemeTest 8/8 (preference default/round-trip/
  missing-key/unknown-value, full token pins for both skins,
  appThemeFor fallback, ThemeState flip → getters). Full
  pure-JVM suite 181 run / 46 failures — identical to the
  pristine-main environmental baseline (MockWebServer,
  JVM TCP denied); no previously-passing test failed.
- TV check is Karan's: Settings → Appearance → Theme →
  TiviMate re-skins the app live (white-pill focus, blue
  accent, navy backgrounds); Theme → Default restores
  today's exact look; a cold start with TiviMate stored
  comes up fully TiviMate, chrome included.
