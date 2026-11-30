# Domain-grouped accounts, bulk import, per-domain categories & favorites

Status: plan + research complete; design confidence 92/100 (gate ≥90 met —
implementation authorized). Amends the failover spec
(`~/workspace/777tv-account-failover-SPEC.md`) and
[account-failover.md](account-failover.md).

Karan's feature (2026-11-30): *"we should be grouping accounts by their
domain instead of fqdn. user inputs a collection of accounts. user selects
which categories to hide or show for that provider (domain), and all the
local favorites persist for that provider (domain)."*

Karan's correction, same day, which supersedes any registrable-domain
reading: **"No subdomains should not be aggregated."** The group key is the
portal URL's **hostname exactly as entered (lowercased)** — what he calls
the "domain". Subdomains are never merged: `z.example` ≠ `tv.example`.
Scheme, port and path are ignored by the key, so
`http://z.example:8080/c/` and `https://z.example/` are ONE group (today's
`scheme://host:port` key splits them — that FQDN behavior is what is being
replaced). One notation variant collapses by design: a trailing-dot FQDN
(`z.example.`) is the same host in DNS, so it keys as `z.example` —
spelling variants of one hostname group together; different hostnames
never do.

## The three changes

### 1. Group by hostname

`portalHostKey(url)` (`scheme://host:port`) becomes
`portalGroupKey(url)`: the lowercase hostname parsed from the stored URL,
nothing else. IP-literal hosts key by the IP string itself; a bare
single-label host keys by itself; an unparseable URL still yields null
(singleton group). Every consumer re-keys unchanged in structure:
`StalkerAccounts.groups/groupFor/recordedActiveId/markActive`,
`duplicateAccount`, and the persisted `active-provider-by-host` map (its
keys become hostnames; the prefs key name is kept).

Duplicate guard under hostname grouping (decided, see research):
same **hostname** (any scheme/port/path) + same normalized MAC =
duplicate, rejected naming the existing profile. Same MAC under a
different hostname — including a sibling subdomain — is a different
provider and stays allowed. Same hostname + different MAC is the
multi-account feature itself.

### 2. Bulk account import

ProviderForm, Add flow only: an "Import multiple accounts" section with a
multiline text field and an Import button. One account per line; each
line carries a portal URL and a MAC separated by a comma or whitespace;
the URL may omit the scheme (http:// is assumed) and may carry a path;
MACs may be colon-, dash- or bare-hex-spelled. Blank lines and `#`
comment lines are skipped.

A pure parser (`BulkImport.kt`) classifies each line's two tokens (the
MAC-shaped token is the MAC), so order within a line does not matter.
FleetModel.importAccounts runs every parsed entry through the existing
`validatedPortal` and the duplicate guard — against existing profiles
AND against earlier accepted lines of the same paste. Because the
parser accepts bare-hex MACs while `validatedPortal` requires the
colon form, the per-line step (`importLine`) canonicalizes a bare
12-hex MAC to colon form before validation; validation itself is
unchanged and remains the only gate. All valid lines
import in one action (one providers write). Invalid or duplicate lines
never block the valid ones; each is reported by line number with a plain
reason in an on-screen report ("Imported 3 accounts." + one line per
problem). Import makes **no network calls** — no test-connection, no
repository use.

Auto-naming is deterministic: `<hostname> · <last MAC octet>`
(e.g. `z.example · 56`); on a name collision (existing profile or
earlier import) a ` (2)`, ` (3)` suffix is appended. Imported profiles
are ordinary stalker profiles with default device values. If no default
profile is set afterwards, the first imported profile becomes the
default, mirroring single-add.

### 3. Per-domain categories and favorites

"Domain" below = the hostname group of §1. The scope key everywhere is
`providerGroupKey(provider)` = `portalGroupKey(url)`, falling back to
`provider:<id>` for a URL with no parseable host (singleton scope, =
today's behavior for such a profile).

**Category visibility — Live and VOD — is stored per group and keyed by
normalized category title.** Normalization: trim, collapse internal
whitespace, lowercase. Live hidden categories were already title-valued
(per-provider) — they re-scope and normalize. VOD hidden categories were
**id-valued** — they convert to title-keying (below). Consequences,
accepted and documented:

- Two categories in one account whose titles normalize equal are shown
  and hidden together.
- A category whose title genuinely differs between sibling accounts is
  a different category for visibility purposes; case/whitespace
  differences are unified by normalization.

**Local favorites — Live channels and VOD — are stored per group.**

- Live: the favorite key's prefix changes from provider id to group key;
  the payload stays `channel.identity` (see research for why identity is
  stable across same-portal accounts). `ChannelIndex.select` keeps its
  prefix-parameter shape; callers pass the group key. Hidden-group
  filtering inside `select` compares normalized titles.
- VOD: `VodFavorite`'s scope field (JSON key `providerId`, kept for
  format compatibility) now carries the group key; toggle/list match on
  (group key, movie id) as before, just re-scoped. Favorites render from
  their snapshots under any serving account of the group; playback
  resolves through the serving account, exactly as browse rows already
  do under failover.
- Matching rule across accounts: exact key match (channel identity /
  movie id). A sibling whose catalog assigns different ids to the same
  content simply doesn't match — the favorite stays stored and matches
  again when an account with the same catalog serves. Nothing is ever
  deleted by a mismatch.

**Migration (no data loss, idempotent).** Runs from pure functions
(`DomainGroups.kt`) at FleetModel construction, in property-initializer
order after `providers` loads:

- Live favorites: any key prefixed by a current provider id is rewritten
  to that provider's group key; union on collision (set semantics).
- Live hidden categories: provider-id map keys become group keys;
  values union across the group and normalize.
- VOD favorites: entries whose scope is a current provider id are
  rewritten to the group key; (group, movie id) duplicates collapse,
  first wins.
- Active-account map: legacy `scheme://host:port` keys (recognizable by
  `://`) are re-keyed through the recorded provider's group; first
  recorded active per group wins. Startup selection immediately
  re-pins multi-account groups to their default, so fidelity here is
  not load-bearing.
- VOD hidden categories are the one lazy migration: legacy values are
  category *ids*, unresolvable without a catalog. The legacy map is kept
  untouched under its existing prefs key; the first time a provider's
  VOD categories load in VodScreen, ids are translated to normalized
  titles, unioned into the new group store (new prefs key
  `hidden-vod-categories-by-group`), and that provider's legacy entry is
  dropped. Until then the legacy entry is inert (the new build reads
  only the group store) — nothing is lost, and translation happens
  before the visibility filter applies to that load.

Idempotency rests on key formats: provider ids are UUIDs, group keys
are hostnames, legacy active keys contain `://`. A re-run converts
nothing.

**Deletion.** Deleting a profile no longer scrubs group favorites or
group category visibility (they belong to the group). It still scrubs
the profile's usage record, active-map entries, and disk catalog cache.
Deleting the **last** profile of a group **retains** the group data:
re-adding an account on the same hostname restores the user's hides and
favorites; silently deleting data the user didn't ask to remove is the
surprising direction. Orphaned group entries are a few small strings.
Full provider reset (Settings) still wipes everything, including the
group stores.

**Spec narrowing.** Failover spec §5's "per-account state stays
per-account" narrows to: sessions and disk catalog caches stay
per-account; favorites and category visibility are per-group. §11's
"a switch changes favorites context" trade-off is retired by this
feature. §2/§3/§10/§12/§13 wording updated to hostname grouping.

## Research

**Grouping.** `portalHostKey` (AccountGroups.kt) is the single key
source; consumers are `StalkerAccounts` (groups/groupFor/recorded
ActiveId/markActive), `duplicateAccount`, tests, and FleetModel's
active-map scrub in removeProvider (key-agnostic). Repository reaches
grouping only through StalkerAccounts. Extraction after Karan's
correction is trivial — `URI(url).host?.lowercase()` — so no
public-suffix machinery is needed or wanted (an earlier registrable-
domain reading was discarded on his correction). Failure modes: a URL
whose host is an IP literal groups by the IP (two portal names pointing
at one IP are different groups — correct under "hostname as entered");
a scheme-relative or hostless URL yields null → singleton, as today.

**Duplicate guard.** `duplicateAccount` compares group key +
`normalizedMac`. Under hostname grouping, the same account entered via
`http://h:8080` and `https://h` is one account (same token, same MAC) —
it must conflict, else the twin-account problem the guard exists to
prevent returns through the port/scheme door. Same MAC on a different
hostname is a different provider's account (MACs are per-provider
registrations) — allowed, matching the pre-feature rule's intent.

**Category keying.** Live hidden values are category **titles** today
(`setCategoryVisible(providerId, category: String)`, compared against
`channel.group`); VOD hidden values are category **ids**
(`setVodCategoryVisible(providerId, categoryId)`; the dialog already
displays titles and maps index → id). Ids are assigned by the portal's
database; sibling accounts on one portal backend share the catalog and
its ids, but titles are the only key that survives a sibling whose
catalog was rebuilt, and titles are what the user sees and picks. The
feature brief's direction (normalized title) is also the only keying
that makes Live and VOD consistent. Chosen: **normalized title for
both**, with the collision/difference fallbacks documented above.

**Channel favorites keying.** Stalker channels are built with `url = ""`
(Stalker.kt parse: `Channel(id, name, "", genreTitle, …, command =
cmd)`), so `channel.identity` = SHA-256 over (portal channel id, name,
group title). Channel ids are portal-global catalog ids in
Ministra/Stalker — accounts on one backend differ in subscription, not
catalog — so identity is stable across sibling accounts in a group, and
the existing payload can be kept verbatim; only the scope prefix
changes. (MainActivity's preview identity `${provider.id}/${channel.
identity}` is playback-preview dedup, not a favorite — left per-account
on purpose.)

**VOD favorites keying.** `VodFavorite(providerId, movie snapshot)`;
toggle/list key on (providerId, movie.id). Movie ids are the same
portal-catalog ids, stable across same-backend siblings on the same
reasoning. The snapshot's `command` is sent to the *serving* account's
create_link — already true under failover for browse rows, and portal
cmds are catalog artifacts, not per-account tokens. Re-scoping the
existing field is sufficient; no format change beyond the scope value,
plus migration rewriting legacy provider-id scopes.

**Import.** ProviderForm is a draft-driven single-profile form
(`providerDraft`, `editProviderDraft`, submit → saveProvider/
testProvider); a multi-create flow doesn't fit the draft, so import is
a self-contained section on the Add form calling one FleetModel method,
reporting through a dedicated model status string the form renders —
the same idiom as `connectionStatus`. Validation reuses
`validatedPortal` (URL shape, MAC normalization + regex, single-line
rules) and `duplicateAccount`; ids are `UUID.randomUUID()` as in
single-add. No new dependencies; OkHttp exists only as a test
dependency and no PSL is present in the tree — none is needed after the
correction.

**Test-expectation changes this feature deliberately makes**
(called out per the brief):

- StalkerAccountsTest: the four `portalHostKey` tests are replaced by a
  `portalGroupKey` matrix (hostname only; scheme/port/path ignored;
  subdomains distinct; IP literal; bare host; unparseable → null).
- `http and https on the same explicit port do not group` — REVERSED:
  they now group (same hostname).
- `different port or different host do not group` — SPLIT: different
  port now groups; different host (incl. subdomain) still doesn't.
- Duplicate matrix: `same host different mac and same mac different
  host both pass` narrows — same MAC + same host with different
  scheme/port now CONFLICTS (new test); same MAC + different hostname
  still passes.
- StalkerAccountFailoverTest: the fake store's active-map assertions
  keyed `"http://portal.example:80"` become `"portal.example"` (the
  recorded-active key format changed; behavior identical).
- VodFavoritesTest: `favorites are isolated per provider even with
  identical movie ids` becomes isolation per **scope** (different
  scopes isolate; one scope shares across its accounts).

Everything else in the failover/startup/yield suites is key-format-
agnostic and must pass unchanged.

## Confidence gate

**Design confidence: 92/100 — gate met, implementation proceeds.**

Evidence: every mechanism above was verified in the current code
(file/symbol level) rather than assumed — the key source and all its
consumers, both category stores' value types, the channel-identity
inputs (Stalker channels carry `url = ""`), the VodFavorite format,
ProviderForm's draft idiom, and the manual build pipeline. The two
residual unknowns, converted to documented defaults instead of guesses:

1. *Sibling catalogs could theoretically assign different ids to the
   same content* (different backends behind one hostname). Default:
   exact-match keying; a mismatch never loses data, it just doesn't
   light up under that sibling. Accepted in the plan and the spec.
2. *Android-bound wiring* (ProviderForm import section, VodScreen
   migration hook, FleetModel initializer migration) can't run on this
   VM's JVM harness — the same limitation the failover audit already
   recorded. Default: keep wiring thin, push every decision into pure
   functions, and pin those with tests; the TV check remains the
   behavioral gate for the wiring itself.

## TV check (behavioral gate)

1. Two accounts, one entered as `http://host:8080/c/`, one as
   `https://host/` — they appear as one group: startup on the default,
   StbEmu token theft on the default yields to the sibling with the
   toast, StbEmu keeps playing.
2. Hide a category and favorite a channel + a VOD title under account
   A; force a switch to B: the category stays hidden, both favorites
   persist.
3. Paste 3 accounts (one bad line, one duplicate): 1 imports... (adjust
   counts to the paste) — valid lines import together, problems are
   reported by line.
4. Upgrade path: on the previous build, hide/favorite under two
   profiles of one host; install this build: the union is in effect.

## Outcome

SHIPPED 2026-11-30, main @b17cbc2 (merge of feature/domain-grouped-accounts:
plan @ecda871, implementation @a44861d, review fix round @2e92048, hostname
scrub follow-up @f43584b). Failover spec amended (Amendment 4) to match.

- **Reviews:** code review of @a44861d = CHANGES REQUESTED (B1 import abort,
  B2 retained-hides wipe, M1–M3); security review = FAIL on one item (real
  portal hostname in a test + this plan). Fix round @2e92048 addressed all;
  delta re-reviews: code **APPROVE**, security **PASS**. The security
  follow-up also scrubbed the same hostname from
  `asdf/plans/portal-endpoint-discovery.md` (@f43584b); the remaining
  `zkat-vclub.js` mentions in older plans are a local filename stem, not a
  hostname.
- **Tests:** full pure-JVM suite 302 run / 46 failures — the failure set is
  byte-identical to the pre-existing environmental baseline
  (MockWebServer/JVM-TCP). Targeted: StalkerAccountsTest 32/32,
  StalkerAccountFailoverTest 29/29, StalkerSessionTest 31/31,
  DomainGroupsTest 10/10, BulkImportTest 12/12, VodFavoritesTest 5/5.
- **APK:** manual pipeline from merged main; class parity vs the previous
  APK = 0 missing, exactly the 10 new feature classes added.
  `~/workspace/verify-apk.sh` → **APK GATE: PASS**.
  `~/workspace/777tv-0.14.1-dev.apk`, 6,477,504 bytes,
  SHA-256 5c077259ba7f2c1dac2f4b67da83f1bafbf981a0fd698a6952f204a19a7432f3.
  GitHub release v0.14.1-dev3 asset replaced and size-verified
  (6,477,504 bytes, state uploaded); release notes appended.
- **Behavioral gate:** Karan's TV check per the list above (the JVM harness
  cannot reach the Android-bound FleetModel wiring — import loop, lazy VOD
  migration trigger, wholesale map persistence — so items 1–4 on the TV
  are the proof for those paths).
