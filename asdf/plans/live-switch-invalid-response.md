# Fix: live channel-switch "invalid response" — substring-tolerant auth detection + self-diagnosing error

Status: third occurrence of the dead-token trap, now precisely located.
Karan approved the direction in chat (evidence-first: stop classifying
blind; make the error quote the reply).

## Incident (Karan's TV, build at main 3445186)

During LIVE, **switching to a new channel** lands on:

> "The portal returned an invalid response. Check the portal address."

The build already contains both prior fixes (dead-token re-auth a4f10bf,
tolerant whole-body classification fb5ec11). The failing call is the
`create_link` at channel switch (`StalkerClient.watch()` →
`Session.call("itv", "create_link")`), in a session whose token has
plausibly just died (second account being configured; StbEmu testing —
Ministra's one-token rule). The portal's create_link failure reply is a
shape the tolerant classifier still does not match, and the app discards
the body, so the exact bytes are unknown.

## Where the reply falls through (read from Session.call(), Stalker.kt)

`classifyBareBody()` only matches the phrases **anchored to the whole
body** (bare or single-quote-wrapped). For a create_link reply, the
fall-throughs to the exact message Karan sees are:

1. **Non-JSON body, OTHER verdict** — any near-variant with extra bytes:
   a PHP-warning-style prefix before `Authorization failed.`, trailing
   junk after the phrase, the phrase embedded in a longer sentence.
   → `JSONObject(body)` throws → "…invalid response. Check the portal
   address." (the JSON-parse-failure branch).
2. **JSON object without a `js` key** → "…invalid response." (no-suffix
   variant of the same generic message).
3. (Different symptom, same gap) **Envelope form**: `{"js":"…"}` whose
   string *contains* but does not equal a phrase falls through and is
   returned as the result; `watch()` then reports no playable link.

Every miss so far in this bug class (three incidents) was a near-variant
of the same two portal texts. The anchored match keeps losing by a few
bytes; the substring form is the grounded generalization.

## Fix (Session.call() + its classifiers only)

1. **Substring-tolerant auth detection, bare-body path.** In
   `classifyBareBody()`, after the existing checks (whole-body phrase
   match, empty, HTML `<` prefix — order unchanged, so an HTML page
   that merely contains the words still classifies HTML), add:
   normalized body *contains* `authorization failed` (case-insensitive)
   → AUTH_FAILED; else *contains* `access denied` → ACCESS_DENIED.
   The whole-body checks stay first (identical behavior for every shape
   classified today); the substring checks only claim bodies that are
   OTHER today. Residual risk accepted and bounded: a non-HTML junk
   body containing the phrase would trigger one re-auth — the session
   layer already caps re-auth at exactly one per operation, so no loop.
2. **Same widening in the js-envelope path.** The `result is String`
   check uses the same contains-comparison after the existing anchored
   `isPortalPhrase` checks.
3. **Self-diagnosing errors.** Both invalid-response fall-throughs
   (non-JSON body, JSON object without `js`) append a sanitized snippet
   of the actual reply: ` Reply begins: "<snippet>"` — first 120 chars,
   control/non-printable chars replaced with `·`, whitespace runs
   collapsed. The snippet is portal response text (not user data or
   credentials); the 120-char cap bounds exposure even if a malformed
   reply echoed request data, and error bodies from this portal are the
   bare-text/HTML shapes above, not token material (tokens arrive only
   inside successful handshake envelopes, which never reach this
   branch). Every future occurrence now self-reports its shape.
4. Nothing else changes: handshake semantics, the 429/network
   no-reauth rule, the single-re-auth bound, all messages' existing
   prefixes byte-identical (the snippet is appended, never substituted).

## Tests (StalkerSessionTest, FakePortal fixtures)

- (a) create_link-style failure body with a PHP-warning prefix before
  `Authorization failed.`, clearing on re-auth → `watch()` succeeds,
  exactly 2 handshakes (heals via the one re-auth).
- (b) Body with trailing junk after `Access denied.` → denial message,
  no re-auth (1 handshake).
- (c) Envelope `{"js":"… Authorization failed. …"}` (contains, not
  equals) → ExpiredPortal → heals.
- (d) Unrecognized junk body → UserMessage containing the sanitized
  snippet of that body (and control chars sanitized).
- (e) HTML body containing the words "authorization failed" → still the
  web-page message (ordering proof).
- (f) All pre-existing StalkerSessionTest cases unchanged and passing;
  full suite vs the 46-failure environmental baseline.

## Sequencing

A CC-icon-centering fix is in flight on its own branch. This work lands
on `feature/auth-substring-diagnostics`; the delivered APK is built from
main containing BOTH merges, gate-checked with verify-apk.sh, and the
v0.14.1-dev3 release asset is replaced.

## Outcome

Shipped: merge 319d7ad (feature commits 2cce3f4 plan, e2ccf0c
implementation, 886aea1 review fixes), built on main containing the CC
icon centering fix (merge e88ee08), so the delivered APK carries both.
classifyBareBody now accepts the two portal phrases as case-insensitive
substrings after its whole-body and HTML checks; the js-envelope
string check is widened the same way (proven by fixtures that hide the
phrases behind JSON escapes, so only the decoded-envelope check can
classify them); both invalid-response fall-throughs append a sanitized
120-char snippet of the reply (" Reply begins: "…"", control/C1 chars
as '·', whitespace collapsed, no split surrogate at the cap).
@code-reviewer CHANGES REQUESTED on the first round (the envelope
fixture was shadowed by the bare-body check) → fixed → APPROVE;
@security-reviewer PASS (handshake replies structurally cannot reach
the snippet branches; widening is fail-closed under the existing
single-re-auth bound). Tests: StalkerSessionTest 31/31 (8 new cases:
warning-prefix create_link heal, trailing-junk denial, escaped
envelope auth + denial, junk-body snippet, no-js snippet, 120-char
cap, HTML-with-auth-words ordering); full pure-JVM suite 259 pass /
46 failures, failure set diff-verified identical to the environmental
baseline. APK GATE: PASS; v0.14.1-dev3 asset replaced.
