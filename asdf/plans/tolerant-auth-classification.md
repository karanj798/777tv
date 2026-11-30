# Fix: "invalid response" recurrence — tolerant portal auth-failure classification

Status: incident diagnosed read-only (mechanism identified in code); fix
specified below, client-side classification only. No live portal calls
(standing boundary); the canonical strings remain the ones proven from
`xpcom.common.js` (see `stalker-dead-token-reauth.md`).

## Incident (Karan's TV, build at main ce7fa23)

Playing a LIVE channel lands on `Playback.fail()` with:

> "The portal returned an invalid response. Check the portal address."
> (Retry / Back to channels)

That message comes from exactly one place: `Session.call()` in Stalker.kt,
the JSON-parse-failure branch (~line 242), reached when a 2xx body is not a
JSON object and is not **byte-exactly** `Authorization failed.` or
`Access denied.` after the current normalization (single leading-BOM strip
+ `trim()`).

## Why the 2026-11-28 fix (a4f10bf) is not enough

The fix is present and unregressed (0 commits to Stalker.kt since). It is
simply too brittle: case-sensitive, period-required, whole-body equality
against one exact byte shape. A portal (or an intermediary) that returns
the same auth-failure signal in any near-variant shape falls through to
the generic invalid-response message, the session is never evicted, and
the dead token keeps failing every data call — the same trap as before,
one byte wider.

Ranked triggers for this incident:

1. A near-variant of the auth-failure text: no trailing period, different
   case, extra whitespace/lines, or the quoted JSON-string form
   `"Authorization failed."`.
2. An empty HTTP 200 body.
3. An HTML body returned with 200 (portal/captive intermediary page).
4. Truncated/corrupt JSON.

## Fix (Session.call() only — the single funnel)

Classification runs on the normalized body **before** `JSONObject`
parsing, for non-handshake actions. Handshake keeps its existing
WrongEndpoint/discovery behavior for every non-JSON body.

Normalization: strip BOM characters wherever they appear among leading
whitespace, and trim both ends. (Today's code strips only one leading
BOM, so `"  \uFEFFAuthorization failed."` misses.)

Rules, in order:

1. **Auth failure → `ExpiredPortal`** (existing machinery: evict session,
   2 s delay, exactly one re-auth, max 2 handshakes). Matches when the
   normalized body — compared case-insensitively — equals
   `authorization failed` with an optional single trailing period. The
   same match applies when the body is exactly that phrase wrapped as a
   JSON string (surrounding double quotes). The match stays anchored
   (whole body after normalization), never a substring search, so a page
   that merely contains the phrase cannot trigger re-auth loops.
2. **Access denied → denial `UserMessage`, NO re-auth.** Same tolerant
   comparison against `access denied` (optional period, case-insensitive,
   quoted form included).
3. **Empty body → `ExpiredPortal`** for non-handshake data calls: a 2xx
   reply with an empty/whitespace-only body is treated as a dead-token
   signal and healed by the same single bounded re-auth; if it persists,
   the existing honest "Portal authorization failed" error surfaces after
   exactly 2 handshakes.
4. **HTML body → distinct honest message, no re-auth:** trimmed body
   starting with `<` yields
   "The portal returned a web page instead of API data. Check the portal
   address." instead of the generic invalid-response text.
5. Anything else keeps today's generic invalid-response `UserMessage`.

Envelope symmetry: the existing `js`-string check
(`result == "Authorization failed."` → `ExpiredPortal`) uses the same
tolerant comparison; a `js` string matching the tolerant access-denied
phrase yields the denial message instead of falling through as a value.

## Tests (StalkerSessionTest, in-memory FakePortal — no sockets)

FakePortal gains a `forcedBody` hook (verbatim data-call body, optionally
cleared by the next handshake to simulate a healed token). New matrix:

- Auth-failure variants each heal (handshakes 1→2, call succeeds):
  no period, ALL-CAPS, mixed case, BOM after leading spaces, quoted
  JSON-string form. (Exact text already covered.)
- Access-denied variants: denial message, handshakes stays 1.
- Empty body heals after one re-auth; persistent empty body stops at
  exactly 2 handshakes with the error surfaced.
- HTML body: new distinct message, no re-auth.
- Envelope variants: `{"js":"Authorization failed"}` (no period) heals;
  `{"js":"ACCESS DENIED."}` denies with no re-auth.
- Control: unrelated non-JSON text still yields the generic message with
  no re-auth.

All other suites green vs the environmental baseline (195 run / 46 known
MockWebServer/JVM-TCP failures).

## Verification

- Pure-JVM test cluster (kotlinc-embeddable 2.2.21 + JUnit, android.jar
  off the run classpath).
- @code-reviewer and @security-reviewer on the branch diff; a security
  fail blocks merge.
- APK via the manual pipeline (only classes3.dex replaced), then
  `~/workspace/verify-apk.sh` must print APK GATE: PASS.
- dev3 release asset replaced; notes line appended.
- TV check remains Karan's: play a live channel — it should either play
  or, if the token was dead, heal via one re-auth instead of showing the
  invalid-response screen.

## Outcome

SHIPPED 2026-11-29. Branch feature/tolerant-auth-classification: c57fb06
(plan), 6841711 (implementation + tests), a56d9d0 (review follow-up:
persistent-empty test now also pins the surfaced message); merged to
main as fb5ec11 and pushed.

- Implementation exactly as specified: `Session.call()` classifies the
  normalized body before `JSONObject` parsing for non-handshake actions
  (helpers `normalizePortalBody` / `isPortalPhrase` / `classifyBareBody`
  in Stalker.kt). Auth-failure and access-denied phrases match
  case-insensitively with one optional trailing period, bare or
  JSON-string-quoted, anchored whole-body; empty body → `ExpiredPortal`;
  HTML → distinct "web page instead of API data" message; the
  `js`-envelope string check uses the same tolerant comparison.
  Handshake discovery semantics unchanged.
- Tests: StalkerSessionTest 23/23 (15 existing + 8 new covering the full
  variant matrix). Full pure-JVM suite: 203 run / 46 failures, failure
  set byte-identical to the pristine environmental baseline
  (MockWebServer/JVM-TCP).
- Reviews: @code-reviewer APPROVE (three non-blocking findings; the
  test-assertion one addressed in a56d9d0; the envelope check's
  handshake/do_auth reach is the plan-mandated symmetry, recorded).
  @security-reviewer PASS (re-auth bound verified in code: exactly one
  extra handshake per operation, 2 s delay, mutex-serialized; matching
  anchored; no new secrets/logging/endpoints/permissions).
- APK: manual pipeline, only classes3.dex replaced (defined classes
  689 → 695, all previous present; additions are BareBody, the `when`
  mappings class and d8 synthetics). ~/workspace/777tv-0.14.1-dev.apk,
  6,452,904 bytes, SHA-256 70e2ab44…, verify-apk.sh: APK GATE: PASS,
  same persistent cert — installs over the top. dev3 release asset
  replaced (size verified via gh) and notes appended.
- Change label: fix: tolerant portal auth-failure classification
  (invalid-response recurrence).
- TV check is Karan's: play a live channel — it should play, or heal
  via one re-auth if the token was dead, instead of showing the
  invalid-response screen.
