# Plan: Remove the private stream add-on references from the repo

Status: approved by Karan (2026-11-28); implemented — see Outcome.
Requested by: Karan — the default stream add-on's manifest endpoint
grants access to a private content catalog. The fork is public; the
endpoint must not be findable or indexable from the repo, while the app
must keep auto-configuring the add-on by default for Stremio/On-Demand
stream functionality. (This file intentionally never writes out the
endpoint, its host, or the add-on's former name or id.)

## Threat model (stated plainly)

- Goal: the endpoint and the add-on's former name must not appear in
  plaintext anywhere in the repo at HEAD — code search and web indexing
  should find nothing.
- This is obfuscation, not secrecy: the endpoint is recoverable by
  anyone who runs the app and watches its traffic, or decompiles the
  APK. The plan does not claim otherwise.
- Git history still contains the endpoint in past commits. This plan
  scrubs HEAD only. A history rewrite (filter-repo + force-push) is a
  separate, destructive step needing its own explicit go-ahead.
  (Karan approved HEAD scrub only, 2026-11-28.)

## Changes

1. **Addons.kt** — the default add-on seed:
   - The manifest address is assembled at runtime from encoded
     fragments (split, Base64-encoded chunks decoded and joined in
     code) so no plaintext address, host, or former name exists in
     source. A code comment explains WHY (private endpoint; do not
     write it out) without naming it.
   - The embedded seed manifest JSON carries a neutral display name
     ("Streams") and id ("fleet.streams") — stored values only; when
     the real manifest is fetched, the server's own manifest governs
     as today. Default-seeding behavior is unchanged: the add-on is
     installed and enabled by default alongside Cinemeta.
   - Migration care: add-on identity and dedupe key off the manifest
     address everywhere (AddonClient, FleetModel, Store), and defaults
     are only used when no saved add-on blob exists or on an explicit
     reset. Because the assembled address is byte-identical to the
     previous literal, existing installs keep their saved entry
     untouched — no duplication, no drop, and no reference to the
     former id is needed anywhere.
2. **FleetModel.kt** — fixture helper: the non-Cinemeta branch label
   becomes the neutral "streams" / "Fixture Streams".
3. **Tests** — AddonClientTest previously asserted the literal address
   and former id: rewritten to assert the neutral id, the address
   structure, and a SHA-256 digest of the assembled address (no literal
   anywhere). androidTest fixture names become "Fixture Streams"
   (BrowseNavigationTest, TvFlowTest, SettingsNavigationTest), and the
   fixture server (scripts/fixture_server.py) serves the same neutral
   kind/id/names.
4. **Docs** — README.md add-on table row and REVIEW.md mentions:
   replaced with a neutral description ("a private stream add-on,
   configured by default; endpoint intentionally not documented").
5. **Verification gate** — a case-insensitive grep for the former name
   over the repo (excluding .git and build outputs) returns NOTHING,
   and a grep for the worker host returns nothing in source/docs/tests.
   Full compile + unit tests pass. @security-reviewer specifically
   reviews that no encoded chunk accidentally contains a searchable
   fragment of the host/path, and that the assembled address is
   byte-identical to the previous literal.

## Deliverables

- Commit on the feature branch, reviews, merge, push. (Commit messages
  must not contain the endpoint or the former name either.)
- Rebuilt .dev APK (same pipeline/keystore verification as usual) —
  Karan's TV check: On-Demand streams still resolve exactly as before
  (the add-on is still there by default, just no longer named in code).
- A follow-up GitHub release is NOT automatic; the current release APK
  binary contains the endpoint in its strings (binaries aren't
  code-search indexed, but say so plainly in the delivery note).

## Out of scope

- Git history purge (separate decision).
- Renaming anything on the server/worker side.
- Cinemeta default: untouched.

## Outcome

(Filled in on completion — see the delivery report for the full record.)
- Scrub applied at HEAD across app source, unit tests, instrumented
  test fixtures, the fixture server, README, REVIEW, and this plan.
- Runtime assembly verified byte-identical to the previous literal
  address (checked locally during the build; the address itself is
  never printed in reports).
- Grep gate: zero matches for the former name (any case), the worker
  host, or the former id across the repo, excluding .git, build
  outputs, and the gitignored local .tools directory.
- Reviews: @code-reviewer approve (no required fixes);
  @security-reviewer passed all content checks (grep gates, fragment
  analysis, no new attack surface) and independently confirmed the
  assembled address is byte-identical — but returned a blocking
  metadata finding: this plan file's original filename and the
  feature branch's name both embedded the former name, which GitHub
  indexes. Remediation applied: this file was renamed to a neutral
  slug and the merged feature branch was deleted from the remote.
  (The merge commit message in history still mentions the old branch
  name; removing that would require the history rewrite that is out
  of scope below.)
- Compile clean (all app sources, 0 errors); unit tests at baseline:
  the defaults test (digest pin) passes, AudioLanguageTest 3/3,
  GuideTest 3/3, ProtocolTest 6/6, VideoPictureTest 5/5,
  StalkerVodTest 12/12, RobustnessTest 9/12 with the same 3 known
  environmental network failures as pristine main.
- Rebuilt .dev APK: 6,383,272 bytes, SHA-256
  b896ec21eee0a2274cb1ba0047e067902a9dda17fa9381ea0e77fe52fdf2b379;
  only the app dex differs from the previous build; class parity vs
  the Gradle ground truth shows no real class missing (single known
  D8 synthetic-lambda rename, same as the previous build); R classes
  151/151; signed with the persistent keystore (cert f693872b…), so
  it installs over the previous .dev build. TV check is Karan's.
- Git history was NOT rewritten, per Karan's approval scope.
