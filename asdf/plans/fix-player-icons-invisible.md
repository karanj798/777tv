# Fix: player icons invisible on device (all runtime-inflated vector icons render blank)

Status: diagnosis PROVEN from code + AOSP behavior. Urgent bug fix
(Karan's TV, reskin build at main 4ecfd59, APK a4cee2dc…).

## Symptoms

- Every icon in the player renders blank; the buttons still work
  (backgrounds, focus rings, click behavior all normal).
- The same mechanism feeds every `appIcon` call site, so all 21 icons
  are blank app-wide (favorite stars, chevrons, search, …); the player
  is just where it is most visible.

## The mechanism (proven)

1. `AppIcons.drawable()` (Icons.kt) builds a platform
   `android.graphics.drawable.VectorDrawable` and calls
   `inflate(resources, parser, Xml.asAttributeSet(parser), theme)`
   where the parser is a **text** `XmlPullParser` over a `StringReader`.
2. Platform drawable inflation resolves every attribute through
   `Resources.obtainAttributes`, which matches attributes against the
   styleable **by resource ID** (`AttributeSet.getAttributeNameResource`).
   For a generic pull parser, `Xml.asAttributeSet` returns an
   `XmlPullAttributes` whose `getAttributeNameResource()` is 0 for
   every attribute — it cannot map names to IDs. AOSP's
   `ResourcesImpl.obtainAttributes` carries the comment: "XXX note
   that for now we only work with compiled XML files."
3. Result: **no attribute resolves** — viewportWidth/Height stay 0,
   every path's `pathData` is null (no geometry is built), fill/stroke
   colors never set. Inflation throws nothing, so the try/catch
   fallback (transparent ColorDrawable) never fires. The app ships a
   structurally empty drawable that draws nothing at any bounds.
4. Differential evidence: everything in the player that is drawn
   programmatically (GradientDrawable button backgrounds, the
   canvas-drawn LiveSlotView, the seek bar) renders fine on the TV;
   the only blank elements are the ones that pass through text-XML
   inflation. The pure-JVM IconsTest only parses the XML strings (it
   cannot inflate), and IconsRenderTest — the one test that exercises
   real inflation — is an androidTest that has never run on hardware
   (no emulator/device on the build VM).

## The fix

Stop inflating. Icons become data + a programmatic drawable:

- `AppIcons.paths(name, seekSeconds)` is the single source of truth:
  each icon is a list of path specs (pathData + fill/stroke kind +
  stroke width + evenOdd + mirror flags). The vector XML (`xml()`)
  is now *derived* from the specs, so the aapt2-ready definitions
  and the existing XML tests stay valid for a future Gradle build.
- New `IconDrawable` (a plain `Drawable`): parses each spec's
  pathData once with `androidx.core.graphics.PathParser` (already a
  transitive dependency — activity/lifecycle/recyclerview — and
  already present in the shipped APK's classes.dex; no new
  dependency), caches the parsed `Path`s per icon, and paints them
  in `draw()` under a canvas translate/scale from the 24×24 viewport
  to the drawable's bounds. Tint (setTint/setTintList, incl.
  stateful lists), alpha, and color filter are honored with
  VectorDrawable SRC_IN semantics, so every call site behaves as
  before — ImageView imageTintList, compound drawables, and
  LiveChannelRow's direct canvas draws included.
- This mechanism has no attribute resolution step at all: geometry
  comes from PathParser over the same strings the tests pin, colors
  are compile-time constants. There is no silent-empty success mode;
  malformed path data throws at parse time and is caught by the same
  last-resort guard as before.

## Tests

- IconsTest gains: non-degenerate geometry for every icon (and skip
  icons at 5/10/15/30), visible-paint assertions (every spec is an
  opaque fill or an opaque stroke with width > 0), and a source-level
  guard that Icons.kt never returns to runtime XML inflation (no
  `VectorDrawable`, `asAttributeSet`, or `.inflate(`).
- IconsRenderTest updated to the new drawable type; it still
  rasterizes every icon on device and counts non-transparent pixels
  (now also with a black tint and with no tint).

## Scope

Icons only. No other reskin behavior changes; the unapproved
"exaggeration pass" is explicitly NOT bundled.
