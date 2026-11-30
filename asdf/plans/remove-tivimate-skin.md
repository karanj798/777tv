# Remove the TiviMate skin completely; keep the unified player; fix the player icons

Status: approved by Karan 2026-11-29 ("Remove tivimate skin completely",
"keep working on unified player"). The icon diagnosis is recorded in
[fix-player-icons-invisible.md](fix-player-icons-invisible.md) and is
adopted here in full.

Outcome (2026-11-29): SHIPPED. Merge 932b072 (feature commits
1d9c6bf icons, 74566e3 removal, 54fb4eb plan wording, 8da800d review
fixes). Reviews: @security-reviewer PASS, @code-reviewer APPROVE
(four non-blocking findings; the dead poster hook, the IconDrawable
sharing-invariant comment, and the strengthened legacy-decode test
were addressed in 8da800d; the JVM icon tests' inability to exercise
draw() itself is a known limit — IconsRenderTest covers it on device
and Karan's TV check remains the behavioral gate). Tests: 195 run,
46 failures byte-identical to the environmental baseline. APK
6,448,808 bytes, SHA-256 6cbcf504…, APK GATE: PASS; dev3 release
asset replaced and notes appended. Known limit: androidTest still
cannot compile on this VM (androidx.test artifacts absent from the
local mirror — pre-existing), so IconsRenderTest awaits a device run.

## Why

The TiviMate skin is rejected on the owner's TV three times over:
themes v1 was a colors-only swap; the reskin's geometry deltas were
invisible at rest; the palette read badly on the real panel; and the
reskin's runtime-inflated vector icons render blank on device (see the
icon plan for the proven mechanism). The skin goes. Two reskin-era
pieces are explicitly retained by the owner: the unified player
(PlayerControls, one overlay for Live + VOD) and the 21-icon SVG set —
with the icon rendering bug fixed.

## Part 1 — skin removal

- `Theme.kt`: delete the `TiviMate` instance and `appThemeFor()`.
  `ThemeState` collapses to a constant holding the single shipped
  look (`AppTheme.Default`, values unchanged and still pinned by
  ThemeTest). The TiviMate-only poster treatment tokens
  (`posterFocusScale`, `posterFocusEmphasis`) are deleted, and
  `NativeAdapters.PosterCard.applyFocusState()` collapses to the
  Default behavior it reduces to (no scale, no label emphasis).
- `Preferences`: the `theme` property, its JSON write, and its decode
  whitelist are removed. Stored JSON from existing installs may still
  carry an orphaned `"theme"` key; decode reads only named keys, so
  the orphan is ignored — no crash, no migration, no resurrection.
  ThemeTest gains a legacy-JSON decode test proving this.
- `SettingsScreen`: the Appearance → "Theme" choice row is deleted.
- `FleetModel`: the two `ThemeState.current = appThemeFor(...)`
  applications (init, updatePreferences) are deleted.
- `MainActivity`: the `lastTheme` field and the render() theme-flip
  rebuild block are deleted; screen-change detection returns to
  route/poster-size only.
- Comments naming the skin are scrubbed. Proof at the end:
  `grep -ri tivimate app/src` returns nothing.
- ThemeTest: TiviMate pins, `appThemeFor` tests, and the flip test are
  deleted; Default color/geometry pins and the NativeUi-getters test
  survive against the constant theme.

Default parity argument: every value the app renders with after this
change is `AppTheme.Default`'s, which ThemeTest pins to the pre-theme
shipped look; no call site changes its inputs.

## Part 2 — unified player kept, icons fixed

PlayerControls, PlayerOverlay, and Playback are untouched except
where they consume icons. The icon fix is the cancelled
fix/player-icons-invisible work, adopted from its branch:

- Root cause (proven, see icon plan): platform `VectorDrawable`
  inflation from a text `XmlPullParser` resolves attributes by
  resource ID; `Xml.asAttributeSet` over a generic parser reports ID 0
  for every attribute, so viewport/pathData/colors all silently failed
  to resolve — a structurally empty drawable that "inflated"
  successfully, so the fallback never fired.
- Fix: `AppIcons.paths()` is the single source of truth (path specs);
  `xml()` is derived from the specs for the aapt2-ready contract;
  a new `IconDrawable` parses specs once with
  `androidx.core.graphics.PathParser` (already a transitive
  dependency, present in the shipped APK; no new dependency) and
  paints them directly with VectorDrawable SRC_IN tint semantics.
  No attribute resolution exists in this path, so the silent-empty
  failure mode cannot recur.
- IconsTest gains: per-icon non-degenerate geometry (coordinate
  bounds parsed from every spec's pathData), visible-paint assertions
  (opaque fill color; strokes opaque with width > 0), skip icons at
  5/10/15/30, and a source guard that Icons.kt contains no
  `VectorDrawable`, `asAttributeSet`, or `.inflate(`.
- IconsRenderTest now asserts the drawable is an `IconDrawable` and
  rasterizes every icon with and without tint (device test; still
  cannot run on this VM — noted, not hidden).

## Delivery

Pure-JVM suites vs the 46-failure environmental baseline; manual APK
pipeline (classes3.dex swap, persistent keystore), `verify-apk.sh`
must print APK GATE: PASS; the v0.14.1-dev3 release asset is replaced
and its notes appended. Scrub invariant: a case-insensitive grep for
the private stream add-on's former name over tracked files = 0.
