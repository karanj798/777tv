# Player icon rasterization — draw at display bounds

## Problem (Karan, on his TV, 2026-11-29)

"The stuff in the player is still pixelated af to my eyes." The unified
player's icons render (IconDrawable fix) and the CC centering is fixed,
but the glyphs still look low-resolution next to Nuvio's player.

## Research: how NuvioTV renders player icons

Source: github.com/NuvioMedia/NuvioTV (cloned, HEAD 21c0e24), Kotlin +
Jetpack Compose for TV + Material3.

- `ui/screens/player/PlayerScreen.kt` — `ControlButton` (~line 3369):
  a Material3 `IconButton` at `Modifier.size(NuvioTheme.spacing.xxxl)`
  (48.dp, `ui/theme/SpacingTokens.kt:68`). Inside it, icons render as
  `Icon(imageVector = …, modifier = Modifier.size(28.dp))`
  (PlayerScreen.kt ~line 3438).
- Icon set: Material `ImageVector`s — `Icons.Default.PlayArrow`,
  `Icons.Default.Pause`, `Icons.Default.SkipNext`,
  `Icons.Default.ClosedCaption`, `Icons.AutoMirrored.Filled.VolumeUp`,
  `Icons.Default.Speed`, `Icons.Default.AspectRatio`, … (PlayerScreen.kt
  lines 3051–3208). These are filled-silhouette glyphs on a 24-unit grid.
- Play/pause alternatively use custom SVGs:
  `rememberRawSvgPainter(R.raw.ic_player_play)` (PlayerScreen.kt:2862),
  implemented in `ui/util/RawSvgPainter.kt`: a Coil3 `ImageRequest` with
  `.size(sizePx)` where `sizePx = targetSize.roundToPx()` at the current
  density — the SVG is rasterized at exactly the display pixel size.

**Transferable principle:** vector geometry is rasterized at the final
display pixel size with anti-aliasing — Compose's `Icon` draws the
vector's paths in the DrawScope at the laid-out size on every draw, and
even Nuvio's bitmap route (Coil SVG) rasterizes at `targetSize` in
physical pixels. Never a fixed small raster upscaled.

Side note — `docs/essential-mode.md` (dev branch): a product spec for a
simplified mode; nothing about icon rendering mechanics. Its player
section (§10 "Filter Player Controls") says the Essential player keeps
play/pause, next episode, subtitles, audio, sources, episodes and hides
engine switch, speed, aspect ratio, external player, stream info —
roughly the subset our unified player already shows. Design reference
only; no change follows from it here.

## Audit: ours

`Icons.kt` / `IconDrawable`:

- Paints DO carry `Paint.ANTI_ALIAS_FLAG` (fill and stroke) — the
  missing-AA suspect is ruled out.
- No bitmap anywhere: no `createBitmap`/`toBitmap`/`BitmapFactory` in
  the main sources. `IconDrawable.draw()` paints the parsed paths on
  every draw, scaled from the 24-unit viewport to the drawable's
  current bounds (`canvas.scale(b.width() / 24f, …)`).

`PlayerControls.kt` — the geometry and the contract:

- **Concrete contributor — small glyphs, hairline strokes.** The
  glyphs display small: 26.dp for the row buttons (48.dp button −
  2×11.dp padding), 28.dp for play. Several icons are hairline strokes
  on the 24-grid (skip digits 1.05 units, subtitles 1.5–1.6, search
  2.0), so at 26.dp a stroke is ~1.1–1.7.dp wide and its anti-aliased
  fringe dominates the stroke — the classic "pixelated" read at TV
  distance. Nuvio's glyph is 28.dp in the same 48.dp button, and its
  Material glyphs are filled silhouettes, which survive small sizes
  far better than hairlines.
- **Contract wart — intrinsic bounds + matrix indirection.** Both
  icon hosts are `ImageButton`s with
  `scaleType = ImageView.ScaleType.FIT_CENTER` (bigPlayButton ~line
  242, iconButton ~line 258), and `AppIcons.drawable()` fixes the
  drawable's intrinsic size at 24.dp (Icons.kt ~line 158). With
  FIT_CENTER, ImageView hands the drawable its intrinsic-size bounds
  and concatenates its own scale matrix before `drawable.draw()`.
  Honest arithmetic: for a path-drawing drawable the net transform is
  IDENTICAL to drawing at display bounds ((24dp-px/24) ×
  (content/24dp-px) = content-px/24), and Skia rasterizes the paths
  under the combined transform — so this indirection is NOT a proven
  rasterization loss today, and no claim below rests on it being one.
  It is still the opposite of the reference model (draw at laid-out
  size, no intermediate transform), and it is fragile: the moment any
  drawable in this path rasterizes (bitmap cache, layer), FIT_CENTER
  silently turns into small-raster-upscaled. Removing it is contract
  hygiene, cheap and safe (content rects are square — see Tests).

## Fix

PlayerControls only; AppIcons path data and IconDrawable's public API
unchanged:

1. `bigPlayButton()` and `iconButton()`: `FIT_CENTER` → `FIT_XY`.
   ImageView then sets the drawable's bounds to the padded content
   rect with no scale matrix, so IconDrawable paints its paths
   straight into its display bounds — the reference player's
   draw-at-laid-out-size contract, with no intermediate transform
   that could degrade if the drawable ever rasterizes. (For today's
   path drawing the net transform is unchanged; this half is a
   contract fix, not the expected sharpness win.) The content rects
   are square (60−2×16 = 28.dp; 48−2×9 = 30.dp), so no distortion.
2. `iconButton()` padding 11.dp → 9.dp: glyph footprint 26.dp → 30.dp,
   at or above Nuvio's 28.dp glyph in the same 48.dp button. This is
   the change expected to be visible: hairline strokes get ~15% more
   physical pixels, so the stroke core outweighs its AA fringe.

## Tests

New `IconRasterizationTest` (pure JVM, source-scan style of IconsTest):

- PlayerControls.kt contains no `ScaleType.FIT_CENTER`, and assigns
  `ScaleType.FIT_XY` exactly twice — once per icon host, so deleting
  one host's assignment (which would silently restore ImageView's
  FIT_CENTER default) fails the suite.
- The square-geometry literals FIT_XY's safety rests on are pinned:
  the 60.dp/48.dp layout sizes and the uniform 16.dp/9.dp insets.
- Icons.kt's paints carry `ANTI_ALIAS_FLAG` (≥2 occurrences: fill and
  stroke paints), Icons.kt contains no bitmap raster
  (`createBitmap`/`BitmapFactory`), and IconDrawable still scales its
  paths to the current bounds in `draw()`.

Not JVM-testable: actual on-device raster sharpness — that stays
Karan's TV check, as with every icon change on this pipeline.

## Delivery

Manual pipeline (kotlinc → d8 → swap classes3.dex → zipalign →
apksigner), `~/workspace/verify-apk.sh` must print APK GATE: PASS,
dev3 release asset replaced, notes line appended.

## Outcome

Shipped 2026-11-29. Merge 1aaf47f (feature commits 4ec50a6 + review
fixes 37d220b), pushed. Reviews: @code-reviewer APPROVE (square
geometry verified from layout code; two minors — test KDoc wording
and the uniform-padding pin — fixed in 37d220b; a third minor, the
source-scan tests' vacuous pass when sources aren't found, matches
the existing IconsTest style and was left), @security-reviewer PASS.
Tests: full pure-JVM suite 266 run / 46 failures, failure set
byte-identical to the environmental baseline; IconRasterizationTest
5/5, IconsTest and IconsCenteringTest all pass. APK GATE: PASS;
dev3 asset replaced. Change label: "fix: player icons rasterize at
display resolution with anti-aliasing". On-device sharpness remains
Karan's TV check, as the plan states.
