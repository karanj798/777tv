# Lower minSdk 24 → 22 (Fire OS 5 / Android 5.1)

Status: feasibility audit complete (2026-12-23); gate cleared; implementing
on `feature/minsdk-22-fireos5`.

## Problem

Karan's Fire TV runs Fire OS 5.2.9.5 (Android 5.1, API 22). The shipped
APK declares `minSdk 24`, so install fails with "There was a problem
parsing the package." His device requirement supersedes the API-24
platform floor in `asdf/rules/always-on.md`; that rule is updated by
this change (floor becomes API 22, still a product decision).

## Audit findings (evidence)

Dependency floors (AAR manifests in the local mirror): every direct and
transitive library in the shipped APK declares minSdk ≤ 21
(activity/lifecycle/recyclerview/media3 1.8.0/coil = 21, core 1.13.1 =
19, savedstate 1.3.1 = 21, okhttp 4.12 = API 21+ by design). Nothing
binds above 22. Warnings: core ≥1.18 / savedstate ≥1.4 / emoji2 1.7
declare 23–24 and must not be pulled in by a future resolution bump.
No core-library desugaring is present, so `java.time`/streams/etc.
would be absent on API 22 — app code uses none of them.

Code audit (38 Kotlin files cross-referenced against
`api-versions.xml`): exactly six unguarded API-23 fix groups, nothing
24+ unguarded:

1. `Store.key()` uses `KeyGenParameterSpec`/`KeyProperties` (API 23).
   Pre-23: RSA keypair in AndroidKeyStore (`KeyPairGeneratorSpec`,
   API 18) wrapping a random AES-256 key; blob format unchanged.
2. `StbEmuBackupFinder` `Context.checkSelfPermission` (API 23) —
   pre-23 the permission is install-time granted.
3. `TextView.compoundDrawableTintList` ×4 (API 23) — tint the
   `IconDrawable` itself (`Drawable.setTintList`, API 21).
4. `PosterCard` `ImageView.foreground` (API 23) — foreground ring
   moves to a `FrameLayout` wrapper (`FrameLayout.setForeground`,
   API 1), preserving the poster focus ring.
5. `PlayerControls` `LayerDrawable.setLayerHeight/Gravity` (API 23)
   — guard; pre-23 the seek line renders full-height (cosmetic).
6. `LiveChannelRow` `StaticLayout.Builder` (API 23) — deprecated
   constructor (API 1) with equivalent parameters.

Already guarded: autofill (26), defaultFocusHighlightEnabled (26),
stateDescription (30), insetsController (30). PBKDF2 is hand-rolled on
`Mac` (no `SecretKeyFactory`), already 22-safe.

Packaging: shipped dexes are format 037 (API 24+); API 22 ART accepts
only 035. A manifest patch alone is insufficient — **all** code (app +
libraries) must be re-dexed at `--min-api 22`. No native libraries in
the APK, so the Fire TV's 32-bit ARM is a non-issue. v1 (JAR) signing
must stay enabled (v2 is API 24+).

Manifest: newer attributes (`dataExtractionRules`,
`usesCleartextTraffic`, `fullBackupContent`, `appComponentFactory`)
are ignored by the API 22 parser and degrade safely; cleartext is
allowed by default pre-28. `READ_EXTERNAL_STORAGE` (maxSdk 32) is
install-time granted on API 22, so the StbEmu scan works prompt-free.
`android.software.leanback required=true` → `false`: Fire TV is not
Android TV and may not declare the leanback feature; the
`LEANBACK_LAUNCHER` category + banner stay for launcher visibility.
Nothing in the app uses Leanback APIs.

Runtime risks accepted: TLS 1.2 works (default since API 20) but the
API 22 trust store is frozen ~2015 — Let's Encrypt endpoints will
fail validation. No code guard fixes that; ship the bounded change,
test the actual portal/addons on device, build bundled-roots trust
only if LE endpoints actually break. Media3 1.8 minSdk is 21 (Google
testing floor 23); H.264/AAC TS/HLS should hardware-decode.

## Change

- `app/build.gradle.kts`: `minSdk = 22`.
- `asdf/rules/always-on.md`: platform floor API 24 → API 22.
- `AndroidManifest.xml`: leanback `required=false`.
- Six code fix groups above; ≥23 paths byte-identical in behavior.
- Tests for guard branches where pure logic is extractable
  (permission-applies predicate, wrapped-key blob round-trip helpers).
- Manual rebuild: compile app as today, re-d8 **everything**
  (app + all library jars) at `--min-api 22`, defined-class parity vs
  previous APK (added desugar synthetics expected, no removals),
  binary-patch base manifest (minSdk 24→22, leanback required
  true→false), rezip arsc Stored-first, zipalign, sign persistent
  keystore with v1 enabled, `verify-apk.sh` gate **plus**
  `aapt2 dump badging` sdkVersion=22 and dex-magic 035 checks.
- Replace v0.14.1-dev3 release asset, size-verified, notes appended.

## TV check (Karan)

Install via Downloader short link → app opens → add/import a profile
(exercises pre-23 keystore wrap) → restart app, profile still there →
channel list + playback → StbEmu import scan finds backup without a
permission prompt.
