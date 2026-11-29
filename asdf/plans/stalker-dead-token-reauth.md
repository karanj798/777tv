# Diagnosis + fix: every portal data call fails while handshake, profile, probe and StbEmu all work

Status: diagnosis PROVEN from code + the portal's own client JS. Fix approved
by the diagnosis itself (mechanism proven in code, per the standing rule that
a proven mechanism may be fixed without a speculative change).

## Symptoms (Karan's TV, build at main 3e9179d)

- Loading Live TV channels fails; ALL VOD queries fail.
- Settings → Test connection (auth-only probe: handshake + get_profile) succeeds.
- StbEmu on the same server/account works.

## The mechanism (proven)

1. **What the portal sends for a dead token.** The portal's own client,
   `xpcom.common.js` (on disk: `~/workspace/xpcom-compare/all/zkat/xpcom.common.js`,
   the `load()` response handler, ~lines 1186–1215), handles data-call
   responses inside its `req.status == 200` branch: it tries
   `JSON.parse(req.responseText)`, and in the parse-failure catch it compares
   the RAW body: `req.responseText == 'Authorization failed.'` (or
   `'Access denied.'`). On `Authorization failed.` the official client
   re-opens authentication (re-handshake). So a Ministra portal answers a
   data call carrying a dead/invalidated token with **HTTP 200 and the bare
   plain-text body `Authorization failed.`** — not JSON, not 401.

2. **What our parser does with that body.** `Session.call()` in Stalker.kt:
   `http.text()` returns the body (200 → no HttpFailure). Then
   `JSONObject("Authorization failed.")` throws JSONException, and the catch
   maps every non-handshake action to
   `UserMessage("The portal returned an invalid response. Check the portal address.")`.
   The existing `result == "Authorization failed."` check only fires for a
   JSON envelope `{"js":"Authorization failed."}` — a shape this portal never
   sends for load() calls, so that guard is dead code for the real response.

3. **Why it never heals.** UserMessage is not `ExpiredPortal`, so
   `StalkerClient.session()` never evicts the session and never re-auths.
   The dead token stays in the in-memory session cache and EVERY later data
   call (itv get_genres / get_all_channels, every type=vod call — all go
   through the same `call()`) fails identically for the life of the process.
   That is the all-of-Live-and-VOD failure shape, from one trap.

4. **Why the token dies.** Ministra keeps one access token per account: a
   handshake from another client with the same MAC (StbEmu, which Karan runs
   side-by-side for parity checks) invalidates ours. Portal-side expiry lands
   in the same trap. The trigger varies; the trap is constant.

5. **Why "Test connection" succeeds anyway.** `probe()` is
   `session(provider) { }`. With a session already cached it performs ZERO
   network calls (empty block, session already `authenticated`) and reports
   success against the poisoned session. With no cached session it exercises
   only handshake + get_profile, which always succeed because a fresh
   handshake mints a valid token. Probe success is therefore fully
   consistent with a dead cached session and proves nothing about data calls.

6. **Why Live fails too (same theory, no exception).** `Repository.channels()`
   serves the 3-day disk catalog cache while fresh (zero network — Live
   cannot fail then). Karan's cache is past TTL, so Live takes the network
   path into the same `call()` trap. VOD has no disk cache and hits it
   directly.

## Regression archaeology (what did NOT cause it)

- `git diff 15b141a..HEAD` on Stalker.kt: `session()`, `Session.call()`,
  `authenticate()`, token storage/keying, the Authorization header and the
  ExpiredPortal classification are **byte-identical** to the converged build
  (15b141a) that worked on TV. The three intervening Stalker.kt commits
  (drill accumulator 79de44f, bundle 37c73ba, search 30aaec3) touch none of
  them. Http.kt is untouched in the whole window.
- The misclassification is therefore LATENT — present since session reuse
  shipped (329b425) — and was exposed, not introduced: the disk cache masked
  Live while fresh, and StbEmu side-by-side use supplies the invalidation
  trigger. No session-key collision exists: probe and data flows share the
  same `StalkerClient`, the same `session()` and the same validated-Provider
  LruMap key (Repository.kt).

## Fix (minimal, evidence-bound)

In `Session.call()`'s JSON-parse-failure branch (non-handshake actions),
classify the bare-text bodies exactly as the portal's own client does:

- Body (BOM-stripped, trimmed) == `Authorization failed.` → throw
  `ExpiredPortal()` — the existing session machinery then evicts the
  session, waits the 2 s re-auth delay and re-authenticates exactly once;
  a persistent rejection still ends in the existing
  "Portal authorization failed" UserMessage after two handshakes.
- Body == `Access denied.` → UserMessage (account/device denied). The
  official client treats this as a cut-off, not an expiry: re-auth cannot
  fix a denial, so it must NOT route through ExpiredPortal.
- Anything else keeps today's "invalid response" UserMessage.

Handshake handling is unchanged (WrongEndpoint discovery semantics kept).
No other files change. No new endpoints, headers, logging or dependencies.

## Tests (StalkerSessionTest, in-memory FakePortal — no sockets)

FakePortal gains the portal's real dead-token shape: a raw
`Authorization failed.` body (the fake's return string IS the HTTP-200 body).

1. `a token killed mid session heals on the next data call` — first op
   succeeds; the portal's token is then invalidated (StbEmu-steal
   simulation); the next data call gets the bare text, re-auths
   (handshakes 1 → 2, re-auth delay observed) and succeeds; a third op
   reuses the healed session (handshakes stays 2).
2. `persistent authorization failed text stops after two handshakes` —
   every post-handshake response is the bare text; the op ends in
   UserMessage with exactly 2 handshakes (single re-auth, no loop).
3. `access denied text is a denial not an expiry` — data call returns
   `Access denied.`; UserMessage surfaces and handshakes stays 1
   (no re-auth attempt).

All existing suites must stay green (pure-JVM baseline 90/90).

## Verification

- Pure-JVM test cluster (kotlinc-embeddable 2.2.21 + JUnit, android.jar off
  the run classpath, per the established route).
- @code-reviewer and @security-reviewer on the branch diff; a security fail
  blocks merge.
- APK via the manual pipeline (only classes3.dex replaced), then
  `~/workspace/verify-apk.sh` must print APK GATE: PASS.
- TV check remains Karan's: with the app open, launch StbEmu on the same
  server, return to 777tv — Live and VOD should recover on the next load
  (one re-auth) instead of failing until the app is restarted.

## Outcome

SHIPPED 2026-11-28. Branch feature/stalker-dead-token-reauth: db78132
(plan + diagnosis), 7a72ccd (fix), f01b7a4 (BOM/padded-body test added in
review follow-up); merged to main as a4f10bf and pushed.

- Fix exactly as planned: `Session.call()`'s JSON-parse-failure branch
  classifies the BOM-stripped, trimmed bare-text bodies —
  `Authorization failed.` → `ExpiredPortal()` (existing single throttled
  re-auth), `Access denied.` → denial UserMessage with no re-auth. Nothing
  else changed; JSON-envelope handling byte-identical.
- Tests: pure-JVM suites 94/94 (90 baseline + 4 new in StalkerSessionTest:
  mid-session kill heals with handshakes 1→2 and the healed session is
  reused; BOM-prefixed/newline-padded body heals; persistent bare-text
  rejection stops after exactly 2 handshakes in UserMessage; Access denied
  surfaces the denial with handshakes staying 1). MockWebServer suites:
  65 run / 46 failures, identical to the pristine-main A/B baseline
  (environmental, JVM TCP denied).
- Reviews: @code-reviewer APPROVE (two non-blocking nits; the BOM/whitespace
  coverage nit was addressed by f01b7a4 before merge). @security-reviewer
  PASS (no secrets, no new surface, re-auth volume strictly bounded by the
  pre-existing machinery).
- APK: manual pipeline, only classes3.dex replaced (defined-class set
  identical to the previous build, 856 app classes; 11,919 total in gate).
  ~/workspace/777tv-0.14.1-dev.apk, 6,424,232 bytes, SHA-256 69c9f47d…,
  verify-apk.sh: APK GATE: PASS, same persistent cert — installs over the
  top. Previous build was 6,440,640 bytes / 36ba9dfc….
- Change label: bug fix: dead-token session never healed (bare-text
  "Authorization failed." misclassified).
- TV check is Karan's: with 777tv open and working, launch StbEmu on the
  same server, return to 777tv — Live and VOD should recover on the next
  load via one re-auth instead of failing until the app is restarted.
