# Feature: multi-account failover + load balancing per host

Status: specified (locked design, feasibility-reviewed with Karan);
ready to implement. No live portal calls (standing boundary); no new
portal behavior is invented — the failover triggers are the auth signals
the tolerant classification shipped at fb5ec11 already produces.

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

**Metric:** successful Stalker operations served through the Repository
failover wrapper — one increment per successful operation, credited to
the account that served it, counted at the wrapper's single success
path. An operation the account's own catalog cache answers still counts
(the content is that account's; the count means "operations served",
not "bytes fetched"). Failed attempts never increment — neither the
account that failed during a failover pass nor an operation that fails
on every sibling. `probe()` is a per-account diagnostic, is not wrapped,
and never counts.

**Ordering** (used by both the cold-start pick and failover): ascending
usage count; ties broken by least-recently-used (smallest lastUsed);
remaining ties keep the stored profile order (stable sort). The
most-used account is therefore deliberately the last resort.

**Cumulative counts, no decay.** LFU self-balances: the least-used
account is picked until its count catches up, so counts converge over
time without any time-window bookkeeping. No decay is implemented.

### Active account

Per host group, one profile is active, persisted in Store (key
`active-provider-by-host`, hostKey → providerId, same JSON-map pattern).
Operations initiated for ANY profile of a host resolve to the group's
active profile at the Repository entry points. Resolution rule: the
recorded active if it is still in the group, else the LFU pick.

- **Cold start:** FleetModel.init (once per process, before the first
  section is entered) re-picks the active account for every
  multi-account host by LFU and records it. Rotation never happens
  mid-session: within a session the active account is sticky — it
  changes only on failover or explicit selection, even if its usage
  count rises past a sibling's during that session. The next cold start
  re-picks by LFU.
- **Explicit selection:** opening a specific profile (Route.Channels /
  Route.Vod via FleetModel.open) makes it the active one for its host,
  regardless of usage counts.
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
active account; on either signal it tries the remaining siblings in LFU
order (each with its own session and its own single throttled re-auth,
via the unchanged StalkerClient), one pass, each sibling at most once.
First success: served, marked active, usage incremented. All siblings
auth-fail: surface the most informative error — a denial if any account
denied, else the authorization failure.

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

### Wiring

- `AccountGroups.kt` (new): `portalHostKey`, `AccountUsage`,
  `ActiveAccountStore` interface, `StalkerAccounts` (grouping,
  LFU ordering, active resolution, cold-start pick, failover order,
  markActive, noteServed).
- `Store`: implements `ActiveAccountStore` over two prefs keys
  (`active-provider-by-host`, `account-usage`); `resetProviders()`
  removes both keys.
- `Repository`: two new trailing optional constructor params
  (`stalkerProviders: () -> List<Provider> = { emptyList() }`,
  `accounts: StalkerAccounts? = null`) — every existing construction
  (app + tests) compiles unchanged, and a null `accounts` keeps today's
  behavior exactly. Plus `rotateAccountsForColdStart(providers)` and
  `noteProfileOpened(provider)` passthroughs for FleetModel.
- `FleetModel`: both Repository constructions go through one private
  factory supplying `{ providers }` and `StalkerAccounts(store)`; init
  calls the cold-start pick before entering the initial section;
  `open()` marks an explicitly opened Channels/Vod profile active;
  `removeProvider()` scrubs the removed id from both persisted maps.
- `Stalker.kt`: the two exception classes and three throw-site swaps.
  Nothing else in the client changes; sessions, throttling and the
  tolerant classification are untouched.

Out of scope (deliberate): the profile-status rejection inside
`authenticate()` ("The portal rejected this account or device…") is not
a failover trigger — the locked triggers are the denial classification
and exhausted re-auth only. No protocol changes, no new dependencies,
tokens remain in-memory per account, nothing about credentials is
persisted beyond the existing profile storage and the two new non-secret
maps (host keys, provider ids, counts, timestamps).

## Tests

Pure-JVM, in-memory transports only (FakePortal style; no
MockWebServer, no sockets). Note: Repository-level tests run
StalkerClient on its real clock, so handshake-interval / re-auth
throttling costs a few real 2 s waits across the suite — accepted.

`StalkerAccountsTest` (pure logic, in-memory store):
- Grouping: bare domain vs fuller path group together; different port
  or different host do not; unparseable URL is a singleton.
- Cold-start pick chooses the least-used sibling and skips the
  most-used; equal counts pick the least-recently-used; no stats picks
  the first sibling (baseline).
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
- Stickiness within a session: after the cold-start pick, repeated
  operations stay on the picked account even once its count passes a
  sibling's (no mid-session re-pick).
- Single-account host behaves exactly as today (denial surfaces
  directly, same handshake counts as the bare client).

All other suites green vs the environmental baseline (203 run / 46
known MockWebServer/JVM-TCP failures).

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

_(filled in at ship time)_
