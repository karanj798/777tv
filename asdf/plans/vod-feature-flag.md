# Plan: VOD feature flag (Settings toggle, default off)

Status: APPROVED by Karan 2026-11-28, verbatim: "I want feature
flag in the settings to trigger VOD on or off and leave it off by
default."

## Karan's rulings (all part of the spec)

- "Off means no tab for it" / "Do not render it." — when the flag
  is off the VOD section is never instantiated or rendered. Not a
  hidden/disabled/greyed tab, no GONE-visibility tricks. The
  shell's section list is built WITHOUT VOD at the model level.
- "Do not query data." — when the flag is off, the app makes ZERO
  VOD portal calls: no categories fetch, no list calls, no
  prefetch, nothing at startup or in the background.
- Placement (Karan: "figure out the best place for it", decided
  from the actual SettingsScreen.kt layout): the toggle goes on
  the Appearance page — the "what appears on the home screen"
  family, which holds the Startup screen choice and the Show
  continue watching / Show recently watched / Show My list
  toggles — DIRECTLY ABOVE the "Startup screen" choice row. The
  Startup screen options include "VOD", so the master switch
  sitting immediately before it makes the dependency obvious.
  Not on the IPTV profiles page (this is an app-section switch,
  not a provider setting) and not in the reset/data page.

## Two surfaces (refinement, Karan 2026-11-28)

Karan: "during iptv setup provide a checkbox to display vod or
not". The ONE stored flag (`Preferences.vodEnabled`, global — not
per-provider) gets TWO editors:

1. **IPTV setup form** (`ProviderForm`, add and edit flows): a
   checkbox labeled exactly "Display VOD" on the form's main body.
   VOD usually exists on the source, so setup is where the choice
   is first offered; the flag is off by default, so a new profile
   presents it unchecked. It reflects the current flag state and
   writes through `FleetModel.updatePreferences`, like every other
   editor.
2. **Settings toggle** (Appearance page, above "Startup screen"):
   as designed below.

Both surfaces read and write the same flag through
`updatePreferences`, so the off-transition guard (leaving a VOD
route, scrubbing VOD history) applies no matter which surface
flips it.

## Design

### Preference

`Preferences` gains `vodEnabled: Boolean = false`, persisted in
the existing preferences JSON via the existing Store machinery
(`json()` puts `"vodEnabled"`, `decode` reads
`j.optBoolean("vodEnabled")` — absent key decodes false, so
existing installs updating to this build get VOD off, and no
stored data is migrated or wiped).

### Model (FleetModel)

Pure, JVM-testable resolution functions (top-level internal,
same file as `Section`):

- `visibleSections(vodEnabled)` → flag on:
  `[LIVE, VOD, SEARCH]`; flag off: `[LIVE, SEARCH]`. This list is
  the contract: the shell renders exactly these sections.
- `startSectionFor(startSection, vodEnabled)` → "Live TV" →
  LIVE; "VOD" → VOD when on, **LIVE when off** (Karan's spec:
  start falls back to Live TV); anything else → SEARCH (today's
  behavior).

`FleetModel.initialSection` uses `startSectionFor`; the stored
start-section preference is never rewritten, so turning the flag
back on restores a "VOD" startup choice.

Guards — VOD unreachable by any route while off:

- `top(Section.VOD)` returns immediately when off.
- `open(...)` refuses a `Route.Vod` target (and a
  `Route.Browse(Section.VOD)` target) when off.
- `enterVod()` no-ops when off (defense in depth; its callers are
  already guarded).
- `back()` skips history locations pointing at VOD while off.
- Toggling off: `updatePreferences` applies the pure
  route-based transition (`vodOffCurrent` / `scrubVodLocation`
  in FleetModel.kt). Standing ON a VOD route lands the user on
  Live TV; standing on any other screen (Settings, a provider
  form — which keep `section == VOD` as ambient state when opened
  from the VOD section) stays on that screen, with only the
  ambient section corrected to Live TV. History locations are
  scrubbed in place (VOD routes rewritten to the Live TV root,
  VOD ambient sections corrected), never wholesale-cleared. No
  restart involved; toggling on likewise takes effect at once
  because the shell re-renders from `preferences` state.
- Note: "Reset playback and appearance" restores Preferences
  defaults and therefore also turns VOD off — consistent with
  every other field's reset semantics.

### Zero VOD queries while off — audit

Every VOD repository call in the app originates in VodScreen.kt
(`vodCategories`, `vodMovies`, `vodSeriesDetailPage`,
`vodWatch`). FleetModel and startup never call a VOD endpoint:
provider load is local, the connection probe is handshake +
get_profile only, Live is `type=itv`, home/search are Stremio
add-on catalogs. VodScreen is only constructed for `Route.Vod`,
which the guards above make unreachable while off — so flag off
structurally means zero `type=vod` requests, at startup and
afterwards. No VodScreen/Repository/Stalker changes are needed;
the gate is the route.

### Shell (MainActivity)

The top bar builds its tabs from `model.sections`
(`visibleSections(preferences.vodEnabled)`), rebuilt when the
list changes (checked in `render()`, which already observes
preference changes). When off, the VOD tab view is never created.
Tab labels/widths unchanged (Live TV 112dp, VOD 84dp, On-Demand
132dp); the `vod` field becomes nullable and its one render-time
use is null-safe.

### Settings UI

Appearance page, "Navigation" heading, directly above the
"Startup screen" choice:

```kotlin
toggle("Video on Demand (VOD)", { m.preferences.vodEnabled }) {
    m.updatePreferences(m.preferences.copy(vodEnabled = !m.preferences.vodEnabled))
}
```

This reuses the page's existing `toggle(...)` idiom (same
SettingRow, On/Off value, Switch accessibility semantics as
"Show continue watching" etc.). Plain label, focusable, no new
visual language.

## Tests

New pure-JVM suite `VodFeatureFlagTest`:

- `visibleSections(false) == [LIVE, SEARCH]`,
  `visibleSections(true) == [LIVE, VOD, SEARCH]` (order pinned).
- `startSectionFor`: ("VOD", off) → LIVE; ("VOD", on) → VOD;
  ("Live TV", either) → LIVE; ("On-Demand", either) → SEARCH.
- Preferences round-trip: `vodEnabled` survives json()/decode;
  a preferences JSON without the key (pre-upgrade install)
  decodes to false.

All existing suites stay green (79/79 baseline). MockWebServer
suites remain environmental on this VM (JVM TCP denied) and must
match pristine-main counts if run.

## Out of scope

- Any change to VOD internals (browse, search, favorites,
  drill-down), Live, or On-Demand.
- Removing the "VOD" option from the Startup screen choice —
  it stays listed and simply falls back to Live TV while the
  flag is off (stored value untouched).
- Per-provider flags — one global app-section switch.

## Outcome

SHIPPED 2026-11-28 on feature/vod-feature-flag (not merged, not
pushed — reviews follow). Implementation exactly as designed,
plus the two-surfaces refinement above:

- `Preferences.vodEnabled` (default false, `optBoolean` decode —
  pre-upgrade JSON without the key decodes off; nothing migrated
  or wiped).
- FleetModel: `visibleSections` / `startSectionFor` /
  `isVodRoute` / `vodRouteBlocked` pure functions; guards in
  `top`, `open`, `enterVod`, `back`, and the `updatePreferences`
  off-transition (route-based landing per the transition above,
  history scrubbed in place, no restart). Fix round (code review):
  the off-transition no longer ejects the user from non-VOD
  screens (Settings / provider forms) — pinned by the
  `vodOffCurrent` / `scrubVodLocation` matrix in
  VodFeatureFlagTest; `MainActivity.syncTabs` now inserts/removes
  only the VOD tab on a flag flip (Live/On-Demand tab ids and
  focus survive); ProviderForm's `vodSyncing` reset is
  try-finally. Minor 6 (render() Player early-return) reviewed
  and accepted as-is: the early return is unreachable for a VOD
  flag flip while playing, so no change was made.
- MainActivity: tabs rebuilt from `model.sections` via
  `syncTabs()` (called from `topBar()` and `render()`); the VOD
  tab view is never created while off; `vod` field nullable.
- Editors: Settings → Appearance toggle above "Startup screen",
  and the ProviderForm "Display VOD" checkbox (add + edit).
- Tests: new `VodFeatureFlagTest` (7 tests) — defaults (fresh +
  upgrade), section lists, startup fallback with the stored value
  preserved, guard matrix over route shapes, Preferences
  round-trip both ways, and a request-counting fake-portal test
  driving probe + Live channels asserting ZERO type=vod requests.
  Pure-JVM suites 86/86 (79 baseline + 7 new); MockWebServer
  suites remain environmental (HttpFailure -1, JVM TCP denied).
- APK: manual pipeline, only classes3.dex replaced (defined
  classes 662 → 667, +5 explained: MainActivity$WhenMappings,
  FleetModel/ProviderForm/SettingsScreen synthetic lambdas; zero
  removals; all other entries byte-identical). verify-apk.sh:
  APK GATE: PASS. 6,436,520 bytes, SHA-256 6c6be77c…
- Fix-round APK (fa60a2d): only classes3.dex replaced again
  (defined classes 667 → 666: `FleetModel$Location` renamed to
  top-level `Location`, and one FleetModel synthetic lambda
  dropped — the old removeAll lambda is now the
  `::scrubVodLocation` method reference; all other APK entries
  byte-identical apart from signature files). Pure-JVM suites
  90/90 (86 + 4 new transition tests); MockWebServer suite
  failure counts identical to the pre-fix build (environmental).
  verify-apk.sh: APK GATE: PASS. 6,440,640 bytes,
  SHA-256 36ba9dfc…
- Reviews: @security-reviewer PASS (full branch + delta
  re-check). @code-reviewer CHANGES REQUESTED on the first
  implementation (off-transition ejected users from
  Settings/ProviderForm on the ambient section check; tests
  pinned helpers only) → fix round fa60a2d (route-based
  transition as pure test-pinned functions, minimal tab diff)
  → delta re-review APPROVE.
- Merged to main as 513ad18 and pushed. Final APK is the
  fix-round build above (36ba9dfc…); gate re-run on the
  delivered file after merge.
- TV check is Karan's: fresh state shows only Live TV |
  On-Demand; Settings → Appearance → "Video on Demand (VOD)"
  On restores the tab without restart; the IPTV setup form's
  "Display VOD" checkbox reflects and writes the same flag.
