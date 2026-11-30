# Feature: multi-account failover + load balancing per host

Status: specified (locked design, feasibility-reviewed with Karan);
ready to implement. No live portal calls (standing boundary); no new
portal behavior is invented — the failover triggers are the auth signals
the tolerant classification shipped at fb5ec11 already produces.

Confirmed decisions folded in after Karan's review (these supersede any
conflicting defaults below): 12-hour auth-failure cooldown; the usage
metric is "successful established answers"; the feature is gated by a
default-ON Settings toggle with visible account switches; Stalker
portal only; an explicit profile pick serves that profile regardless of
rank and counts as usage; failover/rotation NEVER cross hosts, even for
the same MAC; duplicate host+MAC profiles are rejected at save time.
The ship gate is the FakePortal test suite — Karan's second real
account on the host is for a later TV check, not a build dependency.

## Karan's feature, verbatim

> "Auto switch profile if there are multiple accounts to a host. For
> example if user configures multiple account for the same server, we
> should have ability to do load balancing. If current account faces
> authorization error we must switch to another possible account."

Confirmed constraint: "mid stream outages should not [trigger] this
failover."

Selection-policy update (supersedes plain round-robin):

> "selection of the account should be based on how frequently its used,
> we should avoid using most frequently accessed account."

## Design

### Host groups

A profile is a `Provider` (portal URL + MAC + optional login). Profiles
group by server host: the group key is `portalHostKey(url)` — the
lowercase host plus the effective port (explicit port, else 443 for
https / 80 for http) parsed from the stored profile URL. Two entries for
the same server group together even if one was typed as a bare domain
and the other as a fuller path (same scheme/host/port, different path).
An http and an https entry for the same host are different keys under
the host+port rule. A URL that does not parse to a host yields no key:
that profile is always a singleton group. Only `kind == "stalker"`
profiles group. A group of 1 behaves exactly as today.

### Selection policy: least-frequently-used (LFU)

Per-profile usage stats are persisted in Store (key `account-usage`, a
JSON object mapping providerId → {"count": n, "lastUsed": epochMs}),
following the hidden-categories JSON-map pattern.

**Metric (confirmed: "successful established answers"):** an account's
counter increments when it establishes and successfully answers — once
per user operation, credited at the exact point the serving account's
portal answer succeeds, inside the Repository fetch workers (not the
wrapper). A `channels()` answered purely from the account's own disk
catalog cache does NOT count (nothing was established), and neither do
Repository in-memory cache hits for VOD/guide. `liveWatch` counts its
create_link answer (its internal catalog re-resolve is part of the
same establishment and does not count separately). Failed attempts
never increment — neither the account that failed during a failover
pass nor an operation that fails on every sibling. `probe()` is a
per-account diagnostic, is not wrapped, and never counts.

**Cooldown (confirmed, 12 hours):** each profile's persisted record
also carries `lastFailureMs`, written whenever an account throws a
denial or an exhausted-auth failure inside the failover wrapper, and
cleared by a successful counted serve. Selection order (below) places
any account whose last failure is less than 12 hours old AFTER all
non-cooling siblings — it is skipped while a healthy alternative
exists, but still tried when every other sibling is cooling or has
failed in the same pass. A cooled-down account is better than no
attempt; cooldown deprioritizes, it never hard-excludes.

**Ordering** (failover candidate order only — see the 2026-11-29
amendment at the end of this document):
non-cooling accounts first, then cooling ones; within each partition,
ascending usage count, ties broken by least-recently-used (smallest
lastUsed), remaining ties keep the stored profile order (stable sort).
The most-used account is therefore deliberately the last resort, and a
recently failed account sits behind even that while it cools down.

**Cumulative counts, no decay.** LFU self-balances: the least-used
account is picked until its count catches up, so counts converge over
time without any time-window bookkeeping. No decay is implemented.

### Active account

Per host group, one profile is active, persisted in Store (key
`active-provider-by-host`, hostKey → providerId, same JSON-map pattern).
Operations initiated for ANY profile of a host resolve to the group's
active profile at the Repository entry points. Resolution rule: the
recorded active if it is still in the group, else the group default
(see the amendment).

- **Startup (amended 2026-11-29):** FleetModel.init (once per process,
  before the first section is entered) records each multi-account
  group's DEFAULT account as its active account — unconditionally,
  with no usage or cooldown consultation. Within a session the active
  account is sticky — it changes only on failover or explicit
  selection, even if its usage count rises past a sibling's during
  that session. The next startup returns to the default again.
  (Originally this bullet specified an LFU re-pick at cold start; the
  amendment at the end of this document supersedes it.)
- **Explicit selection (confirmed):** opening a specific profile
  (Route.Channels / Route.Vod via FleetModel.open) makes it the active
  one for its host and serves that profile regardless of LFU rank or
  cooldown. It counts as usage under the same metric — its served
  operations increment like any other account's; there is no exemption
  and no artificial increment for the open itself.
- **Failover success:** the serving sibling becomes the active account
  (sticky, as above).

### Failover

Triggers — auth-class failures ONLY, at operation-establishment time.
Two new typed signals in Stalker.kt, both subclasses of `UserMessage`
with byte-identical messages (UI rendering unchanged):

- `PortalDeniedException` — thrown where `Session.call()` today throws
  the PORTAL_DENIED_MESSAGE UserMessage (bare-body and envelope
  "access denied" classifications).
- `PortalAuthFailedException` — thrown where `session()` today throws
  "Portal authorization failed…" after the single same-account re-auth
  is exhausted.

The Repository wrapper (`stalkerOp`) runs the operation against the
active account; on either signal it records the account's failure
timestamp (starting its cooldown) and tries the remaining siblings in
selection order (each with its own session and its own single throttled
re-auth, via the unchanged StalkerClient), one pass, each sibling at
most once. First success: served, marked active, its failure timestamp
cleared and its usage incremented at the worker's answer point. All
siblings auth-fail: surface the most informative error — a denial if
any account denied, else the authorization failure.

Groups are strictly per host: failover and rotation NEVER cross hosts,
even when two hosts share the same MAC (confirmed forbidden). Grouping
keys on the host only; the MAC plays no role in it.

NEVER fail over on: `HttpFailure` of any status (429 explicitly —
account-hopping must not dodge rate limits), WrongEndpoint/discovery
failures, HTML/invalid-response errors, network errors, or any other
UserMessage. Those propagate immediately, as today. Cancellation is
never caught (the wrapper catches only the two typed signals).

**No mid-stream failover (Karan's constraint):** a stream already
playing is never migrated. Failover happens only when an operation is
(re)established — catalog load, VOD calls, create_link at play start.
The player's own retry path issuing a fresh `liveWatch` call is a new
establishment and may fail over; the playing stream itself does not
switch accounts.

### Where resolution applies

Repository entry points wrapped: `channels`, `liveWatch`,
`vodCategories`, `vodMovies`, `vodSeriesDetailPage`, `vodWatch`,
`guide`. `liveWatch`'s refresh path uses the non-resolving private
channel fetch so one operation resolves exactly once and stays on one
account. `probe()` is deliberately NOT wrapped: the provider form's
Test button must test exactly the account entered, saved or not.

Per-profile data stays per-profile and correct because everything
server-side keys off the serving (resolved) provider: StalkerClient
sessions, the disk catalog cache (per-provider files), and Repository's
in-memory VOD/guide caches (keyed by provider hash). UI-level
per-profile stores (channel favorites, hidden categories, VOD favorite
snapshots) remain keyed to the profile the user opened — safe because
same-host siblings share one portal catalog and therefore the same
channel/movie identities. A channel object handed to `liveWatch` from
a sibling's catalog is valid for the serving account for the same
reason. VOD drill-down pages are separate establishments; after a
mid-drill failover the active account sticks, so later pages stay on
the serving sibling.

If `channels()` is answered by the active account's fresh disk cache,
no portal call happens and no failover can trigger — correct: failover
reacts to authorization errors, and a cache hit produces none.

### Feature flag + UI visibility (confirmed)

The whole behavior is gated by `Preferences.accountFailover`, a
Settings toggle on the **Live TV settings** page under the "IPTV"
heading ("Automatic account switching", with a one-line caption). It
lives there because it is an IPTV-account behavior, next to "Manage
IPTV profiles". **Default ON**: it is inert unless a host has 2+
accounts, so defaulting on costs single-account users nothing and
multi-account users get the protection without hunting for a switch.
Flag OFF = behavior is exactly today's app, by construction:
FleetModel builds the Repository with `accounts == null`, skips the
startup selection and the selection marking — the pre-feature code path,
not a branch inside it. Toggling the preference rebuilds the
Repository; turning it on mid-session does not re-run startup
selection (process start only).

Account switches are VISIBLE, never silent:

- The Channels and VOD routes are reconciled to the account that
  actually serves: when FleetModel loads a Channels/Vod route whose
  recorded active account differs from the route's profile, the route
  is swapped to the serving profile before the screen is built, so the
  provider-name headers Live and VOD already show name the serving
  account, and per-profile UI state (favorites, hidden categories)
  keys to it too.
- An automatic switch — a failover inside an operation — raises a
  one-shot notice naming the new account ("Switched to account
  '<name>'"). (Startup selection never raises it: returning to the
  default at startup is not a switch — see the amendment.) The app has no Toast idiom today; the model
  exposes a one-shot `accountNotice` state and MainActivity shows it
  as an Android Toast and clears it. A failover during playback start
  raises the same notice from the playback success path (the returned
  Watch carries the serving provider). Repository records failover
  switch events so a switch that happens inside a screen's own loads
  is surfaced at the next model load instead of being lost.

### Duplicate profile validation (confirmed)

Karan: "Make sure user doesn't input another entry with same host and
mac." Saving a Stalker profile (add OR edit) is rejected when another
existing profile has the same host group key AND the same MAC. The
check is a pure function (`duplicateAccount` in AccountGroups.kt) run
by FleetModel.saveProvider after validation; rejection throws a
UserMessage naming the existing profile ("This account already exists
— '<name>' uses the same server and MAC address."), which the existing
save flow turns into an in-form error with the form left open and the
draft intact. No silent dedupe, no overwrite. MAC comparison is
normalized (separators stripped, uppercased), so colon/dash/bare
spellings of one MAC are the same MAC. The profile being edited is
excluded by id: keeping your own host+MAC saves; editing INTO another
profile's pair is rejected. Same host + different MAC (the feature
itself) and same MAC + different host (separate group) are unaffected.
Belt-and-braces: group construction also dedupes by normalized MAC
within a group (first in stored order wins), so profiles created
before this validation existed cannot produce an identical-twin
failover pass.

### Wiring

- `AccountGroups.kt` (new): `portalHostKey`, `AccountUsage`,
  `ActiveAccountStore` interface, `StalkerAccounts` (grouping,
  LFU ordering, active resolution, startup selection, failover order,
  markActive, noteServed).
- `Store`: implements `ActiveAccountStore` over two prefs keys
  (`active-provider-by-host`, `account-usage`); `resetProviders()`
  removes both keys.
- `Repository`: two new trailing optional constructor params
  (`stalkerProviders: () -> List<Provider> = { emptyList() }`,
  `accounts: StalkerAccounts? = null`) — every existing construction
  (app + tests) compiles unchanged, and a null `accounts` keeps today's
  behavior exactly. Plus `selectStartupAccounts(providers)` (originally
  `rotateAccountsForColdStart`; renamed by the amendment) and
  `noteProfileOpened(provider)` passthroughs for FleetModel.
- `FleetModel`: both Repository constructions go through one private
  factory supplying `{ providers }` and `StalkerAccounts(store)`; init
  calls the startup selection before entering the initial section;
  `open()` marks an explicitly opened Channels/Vod profile active;
  `removeProvider()` scrubs the removed id from both persisted maps.
- `Stalker.kt`: the two exception classes and three throw-site swaps.
  Nothing else in the client changes; sessions, throttling and the
  tolerant classification are untouched.
- Round 2: `Preferences.accountFailover` (default true) + the Settings
  toggle; the factory passes `accounts` only while the flag is on and
  `updatePreferences` rebuilds the Repository when the flag flips;
  Channels/Vod route reconciliation + `accountNotice` state in
  FleetModel, Toast display in MainActivity, the playback-start notice
  in Playback; usage counting moves into the Repository fetch workers
  at their portal-answer points; `noteAuthFailure` + cooldown-aware
  ordering in StalkerAccounts (`AccountUsage` gains `lastFailureMs`);
  `duplicateAccount` + `normalizedMac` in AccountGroups.kt, enforced
  in FleetModel.saveProvider, with MAC dedupe inside group
  construction.

Scope (confirmed): Stalker portal only — no Stremio involvement, and
test-connection/provider-setup (`probe()`) remains per-account exact
and never fails over. Out of scope (deliberate): the profile-status
rejection inside `authenticate()` ("The portal rejected this account
or device…") is not a failover trigger — the locked triggers are the
denial classification and exhausted re-auth only. No protocol changes,
no new dependencies, tokens remain in-memory per account, nothing
about credentials is persisted beyond the existing profile storage and
the two new non-secret maps (host keys, provider ids, counts,
timestamps).

## Tests

Pure-JVM, in-memory transports only (FakePortal style; no
MockWebServer, no sockets). Note: Repository-level tests run
StalkerClient on its real clock, so handshake-interval / re-auth
throttling costs a few real 2 s waits across the suite — accepted.

`StalkerAccountsTest` (pure logic, in-memory store):
- Grouping: bare domain vs fuller path group together; different port
  or different host do not; unparseable URL is a singleton.
- Startup selection picks the group default: the app default provider
  when it belongs to the group, else the earliest-created profile —
  regardless of usage counts; no stats picks the first sibling
  (baseline); a previous session's failover pick is undone at startup.
  (These replace the original cold-start LFU-pick expectations — see
  the amendment.)
- Failover order is ascending usage with the most-used last.
- Explicit selection makes that profile active regardless of counts.
- noteServed increments only the serving profile's count and refreshes
  its lastUsed.

`StalkerAccountFailoverTest` (Repository over a per-MAC FakePortal —
behavior keyed by the MAC in the Cookie header; handshakes counted
per MAC):
- Primary denied → sibling serves and becomes active; a later call
  stays on the sibling (no new handshakes against the dead account),
  and only the sibling's usage count rose.
- Primary auth-fails after its re-auth (2 handshakes) → failover;
  sibling serves.
- Failover tries siblings in ascending usage order: with the active
  denied, the less-used sibling is attempted before the most-used one
  (which is never attempted when the less-used serves); when the
  less-used also denies, the most-used serves as last resort.
- All accounts denied → the denial surfaces; each account was tried
  exactly once (one handshake per MAC).
- A different-host profile is never grouped or switched to.
- 429 and network failure → NO failover (only the primary attempted,
  error surfaces unchanged).
- Usage increments only on successful service: an operation that fails
  on every account changes no counts.
- Stickiness within a session: after startup selection, repeated
  operations stay on the default account even once its count passes a
  sibling's (no mid-session re-pick). Startup selection records no
  switch event.
- Reactive selection (amendment): with the default carrying a fresh
  cooldown stamp, startup still selects the default and records no
  switch event; the first operation's denial then begins selection
  and lands on the LFU-first healthy sibling (most-used never
  attempted).
- Single-account host behaves exactly as today (denial surfaces
  directly, same handshake counts as the bare client).

Round-2 additions (confirmed decisions):
- Cooldown: an account that failed 1h ago is ordered after healthy
  siblings in failover candidate order even when it is the least-used;
  a failure 13h old is eligible again; when every sibling is cooling,
  the failover order still leads with the LFU head; in failover, a
  cooling sibling is ordered after the healthy ones and is tried when
  they fail; a successful serve clears the failure timestamp. Startup
  ignores cooldown entirely (amendment): a cooling default still
  starts active.
- Metric: `channels()` answered from a fresh disk catalog cache does
  NOT increment (temp-dir cache fixture, QueryOptimizationTest style);
  a live catalog fetch increments exactly once.
- Flag: Preferences decode defaults `accountFailover` to true and
  round-trips false. Flag-off legacy behavior is the `accounts == null`
  construction, already pinned by every pre-existing Repository suite.
- Duplicate validation: add-duplicate rejected; colon/dash/bare MAC
  spellings all count as the same MAC; edit-into-duplicate rejected;
  edit-self unchanged passes; same-host/different-MAC passes;
  same-MAC/different-host passes; grouping drops a legacy twin MAC.
- Switch events: a failover records a switch event naming the serving
  provider; consuming it clears it.

All other suites green vs the environmental baseline (203 run / 46
known MockWebServer/JVM-TCP failures; 230 run after round 1 + fixes).

## Verification

- Pure-JVM test cluster (kotlinc-embeddable 2.2.21 + JUnit, android.jar
  off the run classpath).
- @code-reviewer and @security-reviewer on the branch diff; a security
  fail blocks merge.
- APK via the manual pipeline, then `~/workspace/verify-apk.sh` must
  print APK GATE: PASS.
- dev3 release asset replaced; notes line appended.
- TV check remains Karan's: configure two accounts on one host, kill
  the active one's token via StbEmu (or use a denied account), and
  confirm Live/VOD keep working on the sibling.

## Outcome

SHIPPED 2026-11-29. Branch feature/account-failover: 6caa35d (plan),
d3ecb2a + 329b7f1 (round-1 implementation + tests), 7e7a9e4 (round-1
review fixes), d6f47ee (plan update: confirmed decisions), 4daab18 +
d5951d5 + 249880a (round 2: cooldown + established-answers metric;
default-on flag, visible switches, duplicate validation; tests),
e27fcf2 (round-2 review fixes); merged to main as 7639c28 and pushed.

- As built: host groups keyed by scheme://host:port; per-host active
  account persisted in Store; LFU selection (count asc, LRU tie-break)
  with a 12h auth-failure cooldown partition (cooled accounts are
  deprioritized, never excluded; success clears the stamp); usage
  counted only at successful portal answers inside the Repository
  fetch workers (cache hits never count); failover on the two typed
  signals only (PortalDeniedException, PortalAuthFailedException —
  UserMessage subclasses with byte-identical messages), one pass over
  the group, denial preferred when all fail; probe() unwrapped;
  no mid-stream failover. Flag: Preferences.accountFailover (default
  ON), toggle on the Live TV settings page; OFF builds the Repository
  with accounts == null (the pre-feature path). Visibility: Channels/
  Vod routes reconcile to the serving account, and automatic switches
  raise a one-shot Toast naming the new account. Duplicates:
  saveProvider rejects a same-host-key + same-normalized-MAC profile,
  naming the existing one; grouping dedupes legacy twin MACs.
- Reviews: round 1 @code-reviewer APPROVE, @security-reviewer PASS;
  round-2 delta @security-reviewer PASS, @code-reviewer CHANGES
  REQUESTED → fixed in e27fcf2 (Playback consumes the pending switch
  event so the notice fires once; cooldown future-timestamp clamp;
  dead lfuOrder removed; refresh-path single-credit, VOD cache-hit,
  12h-boundary and duplicate-edge tests added). Consciously accepted:
  a failover sibling serving channels() from its disk cache is marked
  active but its cooldown is not cleared (cache hits are not counted
  serves, per the confirmed metric); the single-slot notice state can
  coalesce two different hosts' switches raised inside one load().
- Tests: full pure-JVM suite 251 run / 46 failures — the failure set
  is byte-identical to the environmental baseline (MockWebServer /
  JVM-TCP); 48 new account tests across StalkerAccountsTest and
  StalkerAccountFailoverTest, all passing.
- APK: manual pipeline, only classes3.dex replaced (11,948 → 11,973
  defined classes, no source-level class lost; additions are the
  account-failover classes). ~/workspace/777tv-0.14.1-dev.apk,
  6,465,192 bytes, SHA-256 a83e208f…, verify-apk.sh: APK GATE: PASS,
  same persistent cert — installs over the top. dev3 release asset
  replaced (size verified via gh) and notes appended. Scrub:
  git grep -i gdrive = 0.
- Change label: feature: multi-account failover + load balancing
  per host.
- TV check is Karan's: with a second account on the same host (coming
  later), kill the active account's token via StbEmu or use a denied
  account — Live/VOD should keep working on the sibling with a
  "Switched to account" notice; the Settings toggle (Live TV page)
  turns the behavior off entirely.

## Amendment (2026-11-29, post-ship): startup picks the default account; selection is reactive only

Karan, after live testing the shipped build:

> "On startup we should pick default account."

> "Then we should begin our account selection when we face an error."

What he hit: the shipped cold-start LFU rotation re-picked the active
account at every launch, so with a brand-new second account (0 serves)
the app switched away from his main account at startup and fired the
"Switched to account" toast before he had pressed anything.

This amendment supersedes the cold-start rotation wherever the design
above conflicts with it:

- **Cold-start LFU rotation is removed** (`rotateForColdStart` /
  `rotateAccountsForColdStart` and their call sites). Startup never
  re-picks by usage.
- **Group default:** a host group's default account is the app's
  existing default provider — FleetModel's `defaultProfile` notion:
  the stalker profile whose id is `Preferences.defaultProfileId`,
  falling back to the first stalker profile overall — when that
  provider belongs to the group; otherwise the earliest-created
  profile in the group (profiles have no creation timestamp; the
  Store list order is the creation order). Implemented as
  `StalkerAccounts.groupDefault`, fed by a `defaultProviderId` lambda
  wired from FleetModel's preferences — no parallel state.
- **Startup selection is unconditional:** FleetModel.init records the
  group default as each multi-account group's active account, even
  when the default carries a fresh 12h cooldown stamp. No sibling is
  pre-selected for any reason (this drops the earlier considered
  cooldown-at-startup exception). `activeFor`'s no-record fallback
  resolves to the group default as well, so (re)initialized
  active-account state always means the default.
- **Selection is reactive only:** the LFU-ordered, cooldown-aware
  pass over siblings begins only when an operation actually hits an
  auth-class error on the serving account, per the unchanged failover
  triggers. Cooldown still orders candidates during that pass; the
  default's own stamp does not exclude it from being the failing
  incumbent (it is attempted first, pays its single bounded re-auth
  on an exhausted-auth failure, then selection proceeds). If the
  default serves successfully, nothing changes — no hop-back logic
  exists or is needed mid-session, and the next startup simply
  selects the default again.
- **Returning to the default at startup is not a switch:** startup
  selection only writes the persisted active record; it raises no
  switch event and no toast. The "Switched to account" notice remains
  for failover-driven switches during use only.
- **Unchanged:** failover triggers (auth-class only), failover order
  (LFU, most-used last, cooldown-deprioritized), in-session
  stickiness, usage counting (successful established answers),
  duplicate host+MAC validation, the Settings flag (off = pre-feature
  behavior), and explicit profile open serving that profile for the
  session.

Tests amended accordingly: cold-start-pick expectations replaced by
startup-default expectations (both definition branches: app default
in group, earliest-created fallback), startup with the default in
cooldown selects the default, startup records no switch event, the
first-operation error then drives selection to the LFU-first healthy
sibling, and failover order / mid-session stickiness are unchanged.

### Amendment outcome

SHIPPED 2026-11-29. Branch feature/startup-default-account: 1c85a9f
(implementation + tests + this amendment), merged to main (via 64e5dae,
which also carries the player-icon-rasterization merge 1aaf47f) and
pushed.

- As built: `rotateForColdStart`/`rotateAccountsForColdStart` deleted;
  `StalkerAccounts.groupDefault` resolves the group default (app
  default provider via the `defaultProviderId` lambda wired from
  FleetModel's preferences when it is a group member, else the group's
  first profile in stored order); `selectStartupActive` records it for
  every multi-account group at FleetModel.init, consulting neither
  usage nor cooldown; `activeFor`'s no-record fallback is the group
  default. Failover order, triggers, stickiness, counting, duplicate
  validation and the flag are untouched.
- Reviews: @code-reviewer APPROVE (three Low findings: the FleetModel
  startup-toast path is pinned by argument rather than by a model-level
  test; a legacy MAC-deduped twin as default would still reconcile with
  a notice — pre-existing first-twin-wins dedupe semantics; the
  app-default branch is pinned at unit level, Repository-level tests
  cover the earliest-created branch), @security-reviewer PASS.
- Tests: full pure-JVM suite 268 run / 46 failures — the failure set is
  identical to the environmental baseline (MockWebServer / JVM-TCP).
  All startup-default, cooldown-at-startup and reactive-selection tests
  pass.
- Change label: fix: startup selects the default account; LFU orders
  failover only.

## Amendment 2 (2026-11-29, post-ship): switch-first on token death — yield to a sibling instead of stealing the token back

Karan's goal, verbatim:

> "provide auto remediation when token is stolen by another client
> when the user logs in via different app"

What he hit in live testing: he played a channel in 777tv, then opened
StbEmu with the SAME account and played content there. StbEmu's login
invalidated our token (one token per account), our stream died, and
the player's retry re-authenticated on the same account — stealing
the token back and crashing StbEmu. The shipped ladder heals in place
first and only fails over when the fresh token is also rejected. That
is the wrong remediation for his goal: when another client holds the
account, we should YIELD to a sibling account so both apps keep
working, not punish the user's own other app.

This amendment supersedes the heal-first ladder wherever the design
above conflicts with it:

- **Switch-first when a sibling exists:** when an operation hits
  token death (the `ExpiredPortal` classification) on the serving
  account, the host group has at least one sibling, and the
  "Automatic account switching" flag is on, the same-account
  re-authentication is NOT spent. The failure surfaces to the failover
  layer immediately and selection begins (existing LFU/cooldown
  ordering). The first sibling that serves becomes active (existing
  stickiness + "Switched to account" notice). The yielded account
  gets its failure stamp — it is unavailable (held by another
  client), so the stamp's ordering semantics stay honest.
- **Fallback:** if every sibling fails too, the original account's
  single re-auth heal is spent THEN, as the last resort (the death
  may have been mere expiry, or the other client may have left). If
  that also fails, the error surfaces per the existing all-fail rules
  (a denial outranks an authorization failure).
- **No sibling, or flag off:** behavior is EXACTLY the pre-amendment
  ladder — heal in place with the single re-auth; no switch is
  possible or allowed. With the flag off the Repository is built with
  `accounts == null`, so this is by construction, as before.
- **"Access denied": unchanged** — immediate selection when siblings
  exist, the error itself when none.
- **Unchanged:** triggers remain auth-class only; never on
  429/network/HTML/invalid responses; never mid-stream (the player's
  fresh `liveWatch` retry is the establishment that may switch, as
  before); startup still selects the default unconditionally and
  silently; an explicit profile open still serves that profile.

### Implementation (smallest change)

The re-auth lives inside `StalkerClient.session()`, which retries a
token rejection once before throwing `PortalAuthFailedException`.
The session gains a deferral mode instead of a restructuring:

- `session()` and the session-based client operations take a trailing
  `deferReauth: Boolean = false`. With deferral on, the first
  `ExpiredPortal` still evicts the session (nothing stale is reused)
  but throws a new internal signal, `PortalTokenDiedException`,
  instead of pausing and re-authenticating — the re-auth stays
  unspent and the 2 s re-auth pause is skipped, so remediation is
  immediate. `probe()` never defers: it stays per-account exact.
- `Repository.stalkerOp`'s operation lambda gains the deferral flag.
  The first attempt runs deferred ONLY when the failover order has
  more than one candidate (a sibling exists); siblings run with
  their normal in-session re-auth, exactly as before. A
  `PortalTokenDiedException` from the first attempt is caught like
  the other auth signals: the account is stamped and selection
  proceeds.
- The fallback re-runs the incumbent's operation once, still
  deferred. Because the deferred attempt evicted the session, this
  call's fresh authentication IS the deferred re-auth being spent —
  exactly one additional handshake for the original account. If the
  token is rejected again, the deferred signal converts to
  `PortalAuthFailedException` (the failure the in-place ladder would
  have produced). The single-re-auth bound therefore holds in every
  path: per operation, the original account sees at most its initial
  establishment plus one re-auth — the same worst case as before the
  amendment — and each sibling at most its own establishment plus its
  own single re-auth (unchanged). The handshake throttle
  (`MIN_HANDSHAKE_INTERVAL_MS`) and the 429-never-retry invariant are
  untouched. Non-auth errors still abort the pass immediately, as
  today, so a sibling's 429 or network failure skips the fallback
  too — the fallback is the last resort of the AUTH pass, not a
  general retry.

### Accepted cost (documented at Karan's direction)

A mere portal-side token expiry with no thief also moves the session
to a sibling when one exists — the app cannot distinguish a stolen
token from an expired one, and yielding is the remediation Karan
asked for. The move is sticky for the session, the sibling's catalog
cache may be cold on first use, and the next launch returns to the
default account as always.

### Tests amended

`StalkerAccountFailoverTest` (the FakePortal gains a token-validity
model: a handshake records its issued token per MAC, a data call
carrying a superseded token gets the portal's bare "Authorization
failed." answer, and a `steal(mac)` helper plays the other client):

- (a/f) The narrated StbEmu scenario, twice over (channels and
  liveWatch): the account serves and its session is cached; another
  client steals the token; the next operation switches to the
  sibling with NO re-authentication spent on the victim (its
  handshake count does not move), the sibling serves, the switch
  event names it, and the victim is stamped.
- The pre-amendment test "auth failure after reauth fails over to
  sibling" is amended to the new ladder: with a sibling present the
  primary now spends exactly ONE handshake before the switch (its
  deferred token death), not two.
- (b) Every sibling denied after a theft: the yielded account's
  deferred re-auth is spent as the fallback and heals (the thief is
  gone; a fresh handshake revalidates) — the original serves, stays
  active, records no switch event, and the successful serve clears
  its failure stamp. Handshake counts pin the bound: victim 2
  (establishment + the one re-auth), each sibling 1.
- (c) No sibling: a stolen token heals in place with exactly the one
  re-auth (2 handshakes), and a permanently rejecting single account
  surfaces `PortalAuthFailedException` after exactly one re-auth —
  the pre-amendment behavior, unchanged.
- (d) Flag off (`accounts == null`) with a sibling configured: the
  token death heals in place (attempted), the sibling is never
  attempted.
- (e) Denial paths unchanged — including "a denial outranks an
  authorization failure when every account fails", whose handshake
  counts (primary 2, sibling 1) still hold under the new ladder: the
  primary's second handshake is now its fallback establishment.
- Full suite stays at the environmental baseline (46 failures,
  set-identical).

### Amendment 2 outcome

SHIPPED 2026-11-29. Branch feature/yield-on-token-theft: 96e993c
(this amendment), 1ab346a (implementation + tests), 42bad64
(code-review fixes); fast-forwarded to main and pushed.

- As built: `StalkerClient.session()` takes `deferReauth`; on the
  first `ExpiredPortal` it evicts the session and throws the new
  internal `PortalTokenDiedException` (no message, no data) with the
  re-auth unspent and the re-auth pause skipped. The session-based
  client operations thread the flag through; `probe()` never defers.
  `Repository.stalkerOp` defers only the first attempt and only when
  the failover order has a sibling; the deferred token death is
  stamped like the other auth signals and selection begins. The
  fallback re-runs the incumbent deferred after every sibling fails —
  its fresh establishment is the deferred re-auth (exactly one extra
  handshake) — and a renewed token death converts to
  `PortalAuthFailedException`. Review fixes: the yield flag is set
  only by the first attempt; a sibling's 429 after a yield is pinned
  to abort the pass with the fallback unspent; a steal()-based
  flag-off test was added.
- Reviews: @code-reviewer APPROVE (three Low findings, all fixed in
  42bad64), @security-reviewer PASS (deferral is fail-closed on the
  auth-class classification only; throttle and 429 invariants
  verified intact; the new exception carries nothing).
- Tests: full pure-JVM suite 276 run / 46 failures — the failure set
  is byte-identical to the environmental baseline (MockWebServer /
  JVM-TCP). StalkerAccountFailoverTest is 29/29: the switch-first
  test pins the victim at 1 handshake before the switch; the StbEmu
  theft tests (channels + liveWatch) pin the victim's handshake
  count frozen across the theft; the fallback-heals test pins
  victim 2 / siblings 1 each, no switch event, stamp cleared by the
  heal; single-account and flag-off constructions heal in place.
- APK: manual pipeline from merged main, only classes3.dex replaced
  (722 → 723 defined classes; the one addition is
  PortalTokenDiedException; no class lost). ~/workspace/777tv-0.14.1-dev.apk,
  6,469,288 bytes, SHA-256 b67a372c…, verify-apk.sh: APK GATE: PASS,
  same persistent cert — installs over the top. dev3 release asset
  replaced (size verified via gh) and notes appended.
- Change label: fix: yield to a sibling account on token theft
  instead of stealing the token back.
- TV check is Karan's: play a channel in 777tv, then log in via
  StbEmu on the SAME account — 777tv should now hop to the second
  account with the "Switched to account" notice and StbEmu should
  keep playing (no more token tug-of-war).

## Amendment 3 (2026-11-30, audit-gap closure): MAC edit resets the account record

The ASDF confidence audit found spec §10's last housekeeping bullet
unimplemented: "Editing a profile's MAC resets its usage count and
failure stamp (it is effectively a new account)". `saveProvider`
replaced the profile but never touched the persisted `account-usage`
record, so a MAC-swapped profile silently inherited the old account's
LFU usage count and any live 12h cooldown stamp.

- Fix: `StalkerAccounts.resetIfMacChanged(previous, updated)` drops
  the profile's whole usage record when the normalized MAC differs
  (the duplicate guard's comparison — a respelling does not reset).
  `FleetModel.saveProvider` calls it on the edit path only; new
  profiles have no record. FleetModel now shares one
  `StalkerAccounts` instance between `makeRepository` and the save
  path, so the reset serializes on the same lock as Repository
  accounting.
- Reviews: @code-reviewer APPROVE (one minor — sibling-isolation
  assertion — applied), @security-reviewer PASS.
- Tests: three new cases in `StalkerAccountsTest` (change resets,
  unchanged/respelled preserves, reset profile leads LFU order as a
  fresh account; sibling isolation pinned). Full suite 279 run / 46
  failures, set-identical to the environmental baseline.
- Change label: fix: editing a profile's MAC resets its usage count
  and failure stamp (spec §10).
