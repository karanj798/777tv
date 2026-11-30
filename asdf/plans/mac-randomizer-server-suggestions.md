# Plan: MAC randomizer + known-server suggestions in the Stalker form

Status: proposed (ASDF plan stage). Requested by Karan, 2026-11-30.
Implemented on `feature/mac-randomizer-server-suggestions`, based on
main after the domain-grouped-accounts merge (b17cbc2), which reworked
ProviderForm (bulk import) and re-keyed account groups by hostname.

This plan intentionally never writes out the four known servers' names
or hosts; they are referred to as Server 1–4 in the order Karan listed
them. The same rule binds the implementation, the tests, the commit
messages, and the branch name for this feature (see
"No-plaintext constraint").

## Karan's feature, paraphrased from his request

- On the Stalker portal input activity: a randomizer button next to
  the MAC address input field — generate a MAC, using `00:1A:79` as
  the prefix.
- Under the portal URL: suggestions of the four known servers as
  input buttons, so the user can auto-select one and have the URL
  filled in.

## Research (on-disk evidence only; no live portal calls)

- The four servers are the ones whose portal client JS was compared
  in the Nov 2026 on-disk research (`~/workspace/xpcom-compare/`:
  FINDINGS.md, per-portal profile responses, and the 2026-11-21
  session record of the exact bootstrap URLs Karan supplied). That
  evidence shows all four serve the standard Ministra portal layout
  (the well-known `/stalker_portal/` prefix, confirmed by each
  portal's own profile response) and that each portal's client
  bootstrap was retrieved over HTTPS.
- URL form to prefill: the bare HTTPS origin for each server. The
  app's endpoint discovery (shipped in the first fork fix) resolves
  the portal API from a bare origin — it follows the root redirect,
  probes ancestor prefixes, and tries the well-known prefix — and the
  operator's own working profile on Server 4 is a bare origin. A bare
  origin is also the least-committal prefill: the user can extend it
  in the field afterwards.
- Form structure (merged ProviderForm): the Connection section is
  Portal URL field → MAC address field → Profile name → VOD checkbox
  → Test connection → bulk-import section (Add flow only) → Advanced.
  The suggestion row goes directly under the Portal URL field; the
  Generate button goes beside the MAC field. Neither touches the
  bulk-import paste field.

## Design

### 1. MAC randomizer (`MacAddress.kt`)

- A "Generate" button beside the MAC address input in the Stalker
  provider form (add and edit — the same screen class). It fills the
  single MAC field only; it is not added to the bulk-import UI.
- Generation is a pure function, `MacAddresses.randomMacAddress`:
  prefix `00:1A:79` (the MAG/Infomir OUI — a public OUI, fine in
  plaintext) plus three uniformly random octets from an injected byte
  source; production wires `java.security.SecureRandom`. Output is
  uppercase, colon-separated: `00:1A:79:XX:XX:XX`.
- Collision handling: the caller passes the MACs to avoid — the other
  profiles in the same hostname group (`portalGroupKey`) as the
  form's current portal URL, excluding the profile being edited;
  when the URL does not parse to a host, all other profiles' MACs.
  Matching is via the existing `normalizedMac`, so spelling variants
  count. The generator re-rolls on collision, bounded at 100
  attempts; the save path's existing duplicate guard remains the
  backstop for the pathological last case.
- Clicking Generate replaces the MAC field's content via `setText`,
  so the field's text watcher updates the draft exactly as typing
  does.

### 2. Known-server suggestion chips (ProviderForm + `ServerSuggestions.kt`)

- A row of four focusable buttons directly under the Portal URL
  field, one per known server, in Karan's listed order (Server 1–4).
  Standard form button styling (`action()` + the shared focus
  background); label text raised to 16sp so it reads at TV distance
  for the app's 50s–60s users. The row sits between the URL field and
  the MAC field in the layout, so D-pad traversal reaches the chips
  right after the URL field with no focus overrides.
- Tapping a chip replaces the Portal URL field's content with that
  server's bare HTTPS origin (see Research). No network call on tap;
  the user can keep editing afterwards.

### 3. No-plaintext constraint (hard, from Karan)

Karan: "Please avoid committing those server or providers in
plaintext", upgraded to: "Encrypt the string please and simple
base64 encode doesn't do justice."

- The four labels and URLs exist in the repository ONLY as
  AES-256-GCM ciphertext byte arrays (numeric literals) in
  `ServerSuggestions.kt`, each field with its own salt (16 bytes)
  and IV (12 bytes) stored alongside (salt/IV are not secret).
- Key derivation: PBKDF2-HMAC-SHA256, 8192 iterations, 256-bit key.
  `SecretKeyFactory` offers PBKDF2WithHmacSHA256 only from API 26
  and the app floor is API 24, so the KDF is implemented directly on
  `javax.crypto.Mac` ("HmacSHA256") — the same RFC 2898
  construction, deterministic on every supported API level; a unit
  test pins its output against the JCE factory implementation.
- The passphrase is assembled at runtime from innocuous fragments
  scattered across the feature's code (several literal fragments in
  the vault file, plus the MAC OUI digits owned by the randomizer's
  constants in `MacAddress.kt`). No single string literal in the
  repo reconstructs it, and no fragment spells or hints at any
  server name or host.
- Decryption happens when the form builds its suggestion row;
  plaintext lives only in the form's memory for its lifetime.
  Nothing is persisted, logged, or written to saved state.
- Honest limit (stated plainly, as with the earlier stream-endpoint
  work): the key material necessarily ships inside the app, so this
  defeats code search/indexing, string dumps, and casual reading,
  and raises extraction to deliberate reverse engineering. It is
  real encryption, not DRM.
- The pre-existing assembled-endpoint precedent in `Addons.kt`
  uses mere fragment encoding; it is out of scope and left as is.
- Gates (mirroring the earlier scrub, extended):
  - Case-insensitive grep of the tracked tree for each server name
    and host: this feature must add ZERO matches. (Pre-existing
    matches in historical plan docs from the Nov 2026 portal
    research predate this constraint; they are other features'
    records, reported separately rather than rewritten here — one
    feature per branch.)
  - Strings scan of the built APK's dexes for the names/hosts: zero.
  - Scan for the passphrase as a contiguous string in tree and
    dexes: absent by construction.
  - Tests pin the decrypted label/URL values by SHA-256 digest
    only, never by literal.

## Tests

- `MacAddressTest`: format regex `^00:1A:79(:[0-9A-F]{2}){3}$` over
  seeded draws; prefix pinned; seeded source yields distinct
  outputs; a scripted byte source that first emits a taken MAC
  proves the collision re-roll returns the next, untaken candidate
  (taken set spelled with dashes/lowercase — matching is
  normalization-insensitive); the re-roll is bounded.
- `ServerSuggestionsTest`: exactly four suggestions; per-entry
  SHA-256 of the decrypted label and URL matches pinned digests (no
  literals); labels distinct and non-blank; URLs are bare HTTPS
  origins that pass the form's own `portalAddress` validation; the
  production decrypt path is what the test exercises; the manual
  PBKDF2 output equals the JCE `SecretKeyFactory` output.
- Full pure-JVM suite: the 46 known environmental failures
  (MockWebServer / JVM-TCP) remain the only failures, set-identical
  to the pre-feature baseline.

## Deliverables

- This plan commit, then the implementation commit(s) on
  `feature/mac-randomizer-server-suggestions`.
- @code-reviewer and @security-reviewer passes (security review
  covers the AES-GCM/PBKDF2 construction and the no-plaintext
  gates); a fail blocks merge. Merge to main; push.
- Rebuilt .dev APK via the manual pipeline;
  `~/workspace/verify-apk.sh` must print "APK GATE: PASS"; dev3
  release asset replaced and size-verified; release notes line
  appended.
- Karan's TV check: Add IPTV profile → tap each suggestion chip
  (the URL fills), tap Generate (a `00:1A:79:…` MAC fills), save
  and test the connection as usual.

## Out of scope

- Scrubbing the historical plan docs that already name the portals
  (separate decision, like the parked history purge).
- Changing the `Addons.kt` encoded-fragment endpoint to encryption.
- Any change to grouping, failover, or the duplicate guard itself.

## Outcome (2026-11-30)

Shipped. Sequencing held: branched from main @55c3f7a, which
contains the domain-grouping merge (b17cbc2); the tree carries the
bulk-import and per-domain code, and the shipped APK contains both
features. Implementation a72cf6f; merged to main as 6ade04f and
pushed.

- Tests: full pure-JVM suite 310 run / 46 failed, failure set
  identical to the environmental baseline; new classes 8/8 pass.
  The collision test caught a real bug during development — the
  candidate was compared un-normalized against normalized taken
  values (the repo's normalizedMac strips separators); fixed
  before commit.
- Reviews: @code-reviewer APPROVE (no blockers);
  @security-reviewer PASS — independently cross-decrypted all
  eight sealed fields with a separate PBKDF2/AES-GCM
  implementation: GCM tags valid, digests match the test pins,
  all (salt, IV) pairs unique. Two Low notes accepted by design
  (8192 iterations is not password storage; key bytes not zeroed
  after use — in-memory only, per the stated lifetime).
- Gates: "APK GATE: PASS" on the delivered APK; defined-class
  parity vs the previous build is +10 classes (the feature's),
  zero lost; case-insensitive grep of this feature's files and
  strings-scan of all four dexes in the built APK: zero matches
  for every server name/host and for the contiguous passphrase.
- APK: ~/workspace/777tv-0.14.1-dev.apk, 6,481,576 bytes,
  SHA-256 ecab6e0a2bcc442b3cc6675316e6144a4693f0aebe0d642d5599160e973b89c5.
  Release v0.14.1-dev3 asset replaced (size verified via gh) with
  a notes line appended.
- TV check for Karan: Add provider → Stalker — tap each of the
  four suggestion buttons (the portal URL fills; nothing loads
  until Test connection), then tap Generate beside the MAC field
  a few times (fresh 00:1A:79 address each tap); repeat in an
  Edit form and confirm a generated address is never one already
  used by another profile on the same host.
