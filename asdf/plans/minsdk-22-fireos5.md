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

## No-regression gate (Karan, 2026-12-23)

"Perform deep investigation, and ensure there is no regression."
Defined as: behavior on API 24+ is the same code paths as before;
no dependency downgrades (none needed — floor is 21; a floor above
22 would have been a stop-and-report blocker, not a downgrade);
full pure-JVM suite failure SET identical to baseline; defined-class
parity 0 removed; APK GATE PASS; badging sdkVersion 22.

Inertness argument per change (API 24+ behavior):
1. Store.key(): `SDK_INT < 23` branch is unreachable on 24+; the
   >=23 body is the previous implementation verbatim. deleteKey()
   additionally deletes a non-existent "-rsa" alias and a
   non-existent pref — no-ops on 24+. appContext field is additive.
2. checkSelfPermission: `SDK_INT < 23 ||` short-circuits false on
   24+, so the original call runs exactly as before.
3. Icon tint: compoundDrawableTintList (23+) replaced by
   IconDrawable.setTintList (21+) with the identical ColorStateList.
   TextView propagated its state to compound drawables; the icon is
   stateful and receives the same states. Visual result identical;
   this is the one change that alters the mechanism on 24+ too —
   flagged for code review to audit specifically.
4. PosterCard: focus ring moves from ImageView.foreground (23+) to
   a FrameLayout wrapper's foreground (API 1) with the identical
   StateListDrawable and duplicate-parent-state. Mechanism changes
   on 24+ too; bounds identical (wrapper fills the same slot), with
   one sub-stroke-width difference: the ring is no longer shaved by
   the ImageView's clipToOutline at corner diagonals (code review).
5. PlayerControls layer height/gravity: `SDK_INT >= 23` guard, body
   unchanged — inert on 24+.
6. StaticLayout: Builder kept behind `SDK_INT >= 23` (byte-identical
   on 24+; maxLines=1 is load-bearing for long RTL/emoji names and
   ellipsize alone does not cap lines — code-review blocker, fixed).
   Below 23 the deprecated constructor (API 1) is the fallback; it
   shares the FIRSTSTRONG_LTR heuristic but cannot cap lines, so
   wrappable non-boring text may wrap on API 22 only (cosmetic,
   new-device-only).
7. minSdk 24→22, leanback required true→false: manifest-only; no
   runtime behavior change on any device. Leanback false can only
   widen install eligibility.
8. Re-dex at --min-api 22: D8 desugars lambdas/default interface
   methods for 035; on 24+ ART runs the desugared forms identically.
   Defined-class parity must show 0 removed.

TLS/crypto: no TLS verification or cipher policy is weakened for
API 22. The trust-store age risk (Let's Encrypt roots absent) is
reported, not patched around. The pre-23 key wrap uses
RSA/ECB/PKCS1Padding with the private key in AndroidKeyStore —
security review to audit.

Test evidence: combined+main compile clean; 377 tests run, 46
failures, failure set byte-identical to the previous build's
baseline (diff empty); +2 LegacyKeyWrapTest passing.


## Review round

@code-reviewer: CHANGES REQUESTED (1 blocker — StaticLayout
maxLines, fixed as above; minors: poster ring corner clip,
legacyKeys thread-safety, main-thread RSA cost, persona checklist).
@security-reviewer: PASS (0 blockers; minors: explicit RSA key
size, unwrapped-length validation, synchronized cache). All minors
folded in except main-thread RSA cost (accepted, one-time) and the
permission-predicate test (predicate is a one-line SDK_INT check;
the guard branch is covered by review, wrap logic by unit test).

## Outcome

SHIPPED 2026-12-23. Merge `64c1718` on main, pushed. Reviews:
@code-reviewer CHANGES REQUESTED (StaticLayout blocker) → fix
`45c55be` → delta APPROVE; @security-reviewer PASS (minors folded
into the same fix commit). Tests: 377 run / 46 failures, failure
set byte-identical to baseline. Packaging: full re-dex of app +
libraries at exact shipped versions (Gradle dependencies report)
with D8 8.10.9 (build-tools 36, fetched via curl; build-tools 34's
D8 NPEs on current library class files) at `--min-api 22` → dex
035; defined-class parity 12,043 → 12,176 (removed 9 renamed
desugar synthetics, added 141 desugar synthetics + StoreKt, zero
real removals); binary manifest patch (minSdk 24→22, leanback
required true→false) verified via aapt2 xmltree; v1+v2+v3 signing,
persistent cert. APK GATE: PASS; badging `minSdkVersion:'22'`;
7,423,540 bytes, SHA-256 `c5f9a14f…`; dev3 asset replaced and
size-verified, notes appended. FrameLayout.setForeground owner and
StaticLayout.Builder.obtain presence verified in the shipped dex.
TV check owed on Karan's Fire OS 5 device (install, profile
save/restart persistence, playback, StbEmu scan, LE-https endpoints).
