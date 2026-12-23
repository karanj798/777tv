# Post-import consistency check for StbEmu backup import

Status: plan. Karan approved 2026-12-22 ("Build the in-app consistency
check"), answering his question after the import shipped (merge
`3a29f6d`, plan `asdf/plans/stbemu-settings-import.md`): *"Once import
is successful in 777tv how do we validate consistency?"*

This is a **new plan doc** rather than an extension of the shipped
import plan, so the shipped plan's Outcome stays a closed record; this
plan builds on its flow (Find → Preview → Import → Report) and changes
none of its parsing, duplicate, or grouping behavior.

## Why

"Import successful" today means "the file parsed and the providers
write did not throw." It does not prove the three things the user
actually cares about:

1. **Stored = backup.** The profile read back from encrypted storage
   carries the identity StbEmu had (serialization/encryption
   round-trip, mapping bugs in preview classification).
2. **Presented = backup.** The identity parameters 777tv will send in
   `get_profile` equal StbEmu's — the whole point of mirroring is one
   device record in the backend.
3. **Accepted.** The portal itself accepts the mirrored identity when
   777tv signs in with it (the functional proof; only the portal can
   give it).

Layers 1–2 are automatic and offline; layer 3 is an opt-in per-profile
action because signing in as the device takes over its session.

## Design

### Layer 1+2: automatic check, in the Import Report

After `importStbEmu()` writes providers, it re-reads them from
`Store.providers()` (fresh decrypt round-trip, not the in-memory list)
and checks every applied New/Update profile with a pure function in a
new file `StbEmuConsistency.kt` (the import parser file is untouched):

```kotlin
fun checkStbEmuConsistency(
    stored: Provider,          // read back from Store
    expected: Provider,        // the preview row's validated outcome
    draft: StbEmuProfileDraft, // the parsed backup values
): StbEmuConsistency           // readBackMismatches, wireMismatches, wireExtras (field names only)
```

- **Read-back fields**: portal address, MAC address, serial number,
  device ID, device ID 2, signature, STB model — compared against the
  backup draft under the same normalization import applies (draft MAC
  already canonical, model already `mag-250`→`MAG250`, values trimmed
  on both sides). Two import rules are encoded in the expectation, not
  flagged as mismatches: an update keeps the stored portal-address
  spelling (same host by construction — checked as host equality
  against the draft plus exact equality against `expected`), and an
  absent backup model keeps the stored/default model (checked against
  `expected` only).
- **Wire identity**: `wireIdentity(stored)` — the exact
  `get_profile` identity map — against the backup's identity values
  (`sn`, `device_id`, `device_id2`, `signature`, non-blank filtered
  both sides). `Session.identity()` is refactored to delegate to a
  top-level pure `wireIdentity(provider)` so the check can never drift
  from what is actually sent. A wire mismatch with a read-back match
  means a filtering/blanking bug and is worded distinctly.
  Pre-existing `hw_version_2`/`pin` on an updated profile (not in the
  backup, not overwritten by import) are reported as a note ("also
  sending … saved earlier"), not a mismatch: the backup identity
  still matches.
- **Verdict wording** (plain language, field names only, never values;
  MAC last-octet ceiling respected by never printing values at all):
  "Identity matches StbEmu backup." / "Saved profile differs from the
  backup: serial number, device ID." / "Saved profile matches, but
  what 777tv sends differs: device ID."
- If the read-back itself fails (storage decrypt error) or a profile
  is missing after saving, the entry says so plainly; import success
  is never silently upgraded to "verified."

To compare against the backup (not just our own intermediate),
`StbEmuImportRow.New`/`Update` gain the source `draft`. This is data
carriage only — classification, duplicate behavior and apply logic are
unchanged, and no test constructs rows directly (verified).

### Layer 3: opt-in "Verify now" per profile

A **Verify now** button per report entry runs a **fresh** handshake +
`get_profile` with the mirrored identity and reports the portal's
verdict in plain language (connected / rejected / authorization
failed / unreachable / rate-limited).

- New `StalkerClient.verifyIdentity(provider)`: a brand-new `Session`
  under the operations mutex, **never inserted into the session
  cache** (the live session for the active account is untouched),
  **single attempt** — no `session()` retry loop, no re-auth ladder;
  `ExpiredPortal` maps to `PortalAuthFailedException` so the outcome
  is a public auth-class type, reported, never acted on.
  (`probe()` is unusable here: with a cached session it makes zero
  network calls and proves nothing.)
- `Repository.verifyIdentity` delegates directly, deliberately **not**
  through `stalkerOp`: no usage counting, no failure stamps/cooldown,
  no active-account or current-profile changes. Diagnostic only.
- **Warning before running**: tapping Verify opens the shared
  `confirm()` dialog (Cancel focused by default): *"Checking signs in
  as this device and takes over its session. If StbEmu is using this
  account, it may need to reconnect."* Mirrored identity = one device
  record; any sign-in steals the token. Our own cached session
  self-heals via the existing ladder on next use; StbEmu is the one
  that may need a reconnect, and the user is told before it happens.
- One verify at a time (taps ignored while one runs); result lands in
  the entry even if the user has moved on, and is dropped if a new
  preview replaced the report meanwhile. A since-deleted profile
  reports "This profile no longer exists."
- Outcome text is a pure mapping (`verifyOutcomeText`) so every
  verdict is unit-pinned.

### Report state and rendering

- `FleetModel.stbEmuReport: StbEmuImportReport?` (id + entries;
  entry = profileId, name, verdict text, verify state
  NotRun/Running/Done(message)). Built in `importStbEmu()` after the
  write; cleared when a new preview starts; like the status report it
  survives leaving the screen until the next preview.
- `StbEmuImportSection` renders the report below the status line:
  per entry the verdict line, a Verify now button, and the verify
  result line. Rebuild only when the report id changes; verify-state
  updates mutate the entry's views in place so D-pad focus on the
  button is never stolen by a re-render.

### What does not change

Import parsing, acquisition, preview classification, duplicate
behavior, hostname grouping, the failover ladder, session caching,
usage/cooldown accounting. No standalone per-profile "Verify
identity" action outside the import report (out of scope; the
`verifyIdentity` plumbing would make it cheap later if wanted).

### Security

Field **names** only in verdicts, logs and tests — never imported
values. Synthetic fixtures only. The verify sign-in goes only to the
imported profile's own portal, with that profile's own identity, on
explicit user confirmation. No new permissions.

## Tests

- `StbEmuConsistencyTest` (pure): exact match; each read-back field
  mismatch detected; normalization-aware equality (MAC spelling,
  model spelling, trims); update fallbacks (stored URL spelling,
  absent model) not flagged; blank-vs-absent identity handling; wire
  equality incl. blank filtering; wire-only mismatch distinct from
  read-back; `hw_version_2`/`pin` extras as note; verdict wording;
  verify outcome text for every exception class.
- `StalkerSessionTest` additions (FakePortal): verify performs a
  fresh handshake even with a cached session; verify does not insert
  into or evict the session cache (next operation reuses the cached
  session, handshake count proves it); single attempt on rejection
  (profile-rejected and dead-token shapes; handshake count stays 1);
  unreachable/429 propagate as their types.
- Failover-state side effects: verify path never enters `stalkerOp`
  by construction (Repository delegation); asserted by code structure
  and the session-cache test — no usage/stamp/active writes exist on
  the path to assert against.
- Full pure-JVM suite at the environmental baseline (46 failures,
  set-identical) apart from the new tests.

## Confidence

90/100. The comparison logic is pure and fully testable; the probe is
a thin fresh-session authenticate over proven code. Residual risk is
UI wiring on real hardware (focus behavior in the report) and portal
variance in rejection shapes — both covered by Karan's TV check, the
standing behavioral gate.

## TV check for Karan

1. Import from StbEmu (Find → Preview → Import). Report shows each
   profile with "Identity matches StbEmu backup."
2. Tap **Verify now** on the imported profile → warning dialog
   (Cancel focused) → confirm → "Connected — the portal accepted
   this device identity." (StbEmu on the same account may need to
   reconnect afterwards — expected, and warned.)
3. Re-run the theft test: while 777tv plays, log into StbEmu with
   the same account → "Switched to account" toast, hop to sibling,
   StbEmu keeps playing.

## Outcome

SHIPPED 2026-12-22. Plan @70d57e4; implementation 38388cb on
`feature/stbemu-import-consistency-check`; review fix round 3bd7d20;
snippet-marker sharing af9cc48; merged to main @84d98f6 and pushed.

As built, per plan: `StbEmuConsistency.kt` (pure check + verdict and
Verify-outcome wording + report types); preview rows carry their
source draft; `wireIdentity()` extracted as the single identity-map
construction site (trims exactly as `validatedPortal` does, so the
check compares literally what the session sends); report built in
`importStbEmu()` from a fresh `Store.providers()` read-back;
`StalkerClient.verifyIdentity` fresh-session single attempt (never
cached, `ExpiredPortal` → `PortalAuthFailedException`);
`Repository.verifyIdentity` bypasses `stalkerOp` entirely; Verify
behind the shared `confirm()` session-takeover warning, one at a
time, in-place entry updates so focus is never stolen.

Reviews: @code-reviewer changes-requested (minor) and
@security-reviewer FAIL (UserMessage reply-snippet passthrough could
surface raw portal text in the report) → fix round (snippet strip,
Authorization-header cache test, exact wire map) → delta re-reviews
Approve/PASS → shared `REPLY_SNIPPET_MARKER` constant closing both
reviewers' fragility note → final delta Approve/PASS. Accepted as
designed: read-back decrypt on the main thread (bounded, same path
as the existing encrypt write), Verify holding the operations mutex,
report surviving provider reset (Verify reports the profile no
longer exists).

Tests: 375 run / 46 failures, set-identical to the environmental
baseline (+15 consistency, +5 session verify tests). APK:
[777tv-0.14.1-dev.apk](sandbox://workspace/777tv-0.14.1-dev.apk)
6,530,728 bytes, SHA-256 63333290…; defined-class parity 0 removed /
13 added (feature classes only); **APK GATE: PASS**; dev3 release
asset replaced and size-verified, notes appended. Karan's TV check
(above) remains the behavioral gate.
