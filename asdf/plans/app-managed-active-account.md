# Plan: app-managed active account state replaces the default profile

Status: shipped (see Outcome at the end). Requested by Karan, 2026-11-30:
"Instead of having a default profile, we should manage state in the app
on which profile or account to use" — with stickiness across restarts
explicitly confirmed ("Yes — sticky state across restarts").

Implemented on `feature/app-managed-active-account`, based on main
@ed67c25 (contains the failover stack, hostname grouping + bulk import,
and the input-activity revamp). Amends the failover spec
(`~/workspace/777tv-account-failover-SPEC.md`) as Amendment 5.

## What exists today (verified in code)

The failover system already keeps a **persisted per-host-group active
account** (`StalkerAccounts`, `Store` key `active-provider-by-host`):
explicit profile opens (`markActive` via `Repository.noteProfileOpened`)
and failover winners update it, and screen loads reconcile to it
(`Repository.activeAccountFor`). What still consults the legacy
**default profile** designation (`Preferences.defaultProfileId` /
`FleetModel.defaultProfile`):

| # | Consumer | Today |
|---|----------|-------|
| 1 | `StalkerAccounts.selectStartupActive` + `groupDefault` + ctor `defaultProviderId` | Every process start, each multi-account group's active account is **reset** to the group default (app default provider if in the group, else earliest-created) — unconditionally, erasing a previous session's failover pick |
| 2 | `FleetModel.enterLive` / `enterVod` | Live TV and the VOD section open the **default profile** (fallback: first stalker profile) |
| 3 | `FleetModel.top` root checks | "Already at root" tests compare against `defaultProfile == null` |
| 4 | `FleetModel.makeDefaultProfile` + callers in `saveProvider` / `importAccounts` | Saving or importing auto-designates a default whenever the stored one is blank/dangling |
| 5 | `FleetModel.removeProvider` | Deleting the default re-designates the first remaining stalker profile |
| 6 | `FleetModel.resetProviders` | Clears `defaultProfileId` via a preferences copy |
| 7 | `SettingsScreen` "Reset playback and appearance" | Rebuilds `Preferences(...)` preserving only `defaultProfileId` |
| 8 | `NativeBrowse` ProfilesScreen | "Set as default" options action, "Default profile" card subtitle, header "Your default profile opens with Live TV.", initial focus prefers the default's card |
| 9 | `Preferences` | `defaultProfileId` field, written by `json()`, read by `decode()` |
| 10 | Tests | Pure-JVM: `StalkerAccountsTest` startup/default tests, `StalkerAccountFailoverTest` startup tests, `RobustnessTest` preferences round-trips. Device-only androidTest: `NavigationRobustnessTest`, `ProvisionProfileTest`, `BrowseNavigationTest`, `SettingsNavigationTest` (incl. `playbackResetKeepsTheDefaultProfileAndProviderData`), `TvFlowTest` (`defaultProfilePersistsAndDeletingDefaultSelectsRemaining`), `PerformanceTest` |

## Design

### 1. Startup: persisted active wins; bootstrap only fills gaps

`StalkerAccounts.selectStartupActive` is replaced by
`ensureStartupActive(providers)`:

- A group whose recorded active account is still a member **keeps it**
  — a failover winner or an explicit pick from a previous session is
  the next launch's starting account. No bounce-back.
- A group with no recorded active (fresh install, new group) or whose
  recorded active is gone (deleted) **bootstraps** to its
  earliest-created profile (stored list order) and records it.
- Usage counts and cooldown stamps are never consulted; no switch
  event or toast is raised; no network requests. Singletons stay
  unrecorded, exactly as today.

`activeFor`'s no-record fallback becomes the same bootstrap
(earliest-created) instead of the group default. `groupDefault()` and
the `defaultProviderId` constructor parameter are deleted.

### 2. One-time upgrade seeding from the legacy default

On the first run of this build, groups lacking a recorded active are
seeded with the **old** default rule — the legacy default provider if
it belongs to the group, else earliest-created — so the first launch
behaves like the previous build; state rules alone govern afterwards.

- New `StalkerAccounts.seedActiveFromLegacyDefault(providers,
  legacyDefaultId)`: fills only groups with no recorded active; never
  overwrites an existing entry.
- The legacy value is read by a new `Store.legacyDefaultProfileId()`,
  which reads the raw stored preferences JSON directly (the
  `Preferences` field itself is removed — see §4).
- Seeding runs in `FleetModel.init` before `ensureStartupActive`,
  guarded by a persisted one-shot marker (`Store.activeStateSeeded()` /
  `markActiveStateSeeded()`, key `active-state-seeded-v1`). The marker
  is set only when the seed actually ran (account grouping present);
  with the failover flag off there is no grouping state to seed, and
  the seed simply happens at the first flag-on process start instead.

### 3. Current profile: the model's tracked state

`FleetModel` gains a persisted **current profile** — the profile the
user is currently on:

- `Store.currentProfileId()` / setter, key `current-profile-id`
  (app state, not a user preference; `Store.resetProviders` also
  removes the key).
- `FleetModel.currentProfile`: the stalker profile with that id, or
  null. Updated (and persisted) when:
  - a profile is explicitly opened (`open()` on Channels/Vod routes —
    the same place that already calls `noteProfileOpened`),
  - a Channels/Vod load reconciles to the **serving** account (so a
    failover moves "current" to the account actually serving),
  - Live/VOD section entry lands on a profile (entry makes it current).
- Section entry resolution is a pure function,
  `resolveEntryProfile(providers, currentId)`: the current profile if
  it still exists, else the first stalker profile overall (bootstrap),
  else null. `enterLive` / `enterVod` use it; null keeps today's
  no-provider behavior (`Route.Browse(section)` — profiles screen for
  Live, the same browse root for VOD). `top()`'s root checks use the
  same resolution in place of `defaultProfile == null`.
- `FleetModel.defaultProfile` and `makeDefaultProfile` are deleted,
  along with the auto-designation blocks in `saveProvider` and
  `importAccounts` (first-run behavior is preserved by the bootstrap:
  saving the first profile already opens its channels, which makes it
  current; an import with no current bootstraps to the first profile
  at next entry).
- `removeProvider`: deleting the current profile clears the persisted
  current id (bootstrap on next use). The existing active-map scrub
  already clears the group entry; `ensureStartupActive` / `activeFor`
  bootstrap the group to its earliest-created remaining profile.
  Group favorites/category data retention is unchanged.
- `resetProviders`: clears the current id instead of copying
  `defaultProfileId` into preferences.

### 4. The designation leaves Preferences and the UI

- `Preferences.defaultProfileId` is removed from the data class,
  `json()`, and `decode()`. A stored `defaultProfileId` key becomes an
  orphaned, never-read key — the same treatment the removed theme
  preference got (see the comment in `Preferences.decode`). No user
  data is wiped; the one consumer of the old value is the §2 seed,
  which reads the raw JSON before any preferences rewrite.
- `SettingsScreen` reset now rebuilds plain `Preferences()`.
- ProfilesScreen: the "Set as default" action is deleted; the card
  subtitle "Default profile" becomes "Current profile" (for the
  model's current profile); the header becomes "Your current profile
  opens with Live TV."; initial focus prefers the current profile's
  card. `ProfileRow.default` is renamed `current`.

### 5. Unchanged, deliberately

The failover ladder, LFU selection order, 12h cooldown ordering,
yield-on-theft, the duplicate guard, hostname grouping, per-group
favorites/category visibility, and the "Automatic account switching"
flag (off = grouping code not constructed; current-profile tracking is
model state and works either way) are all untouched.

## Deliberate test-expectation changes

Pure-JVM (compiled and run here):

- `StalkerAccountsTest`:
  - `startup undoes a failover pick from a previous session by
    returning to the default` is **reversed** into `startup keeps a
    failover pick from a previous session` — the headline stickiness
    guarantee of this feature.
  - `startup selects the app default provider when it belongs to the
    group` is **replaced** by upgrade-seeding tests: seeding records
    the legacy default for a group with no recorded active; seeding
    never overwrites a recorded active; seeding falls back to
    earliest-created when the legacy default is not in the group.
  - `startup selects the earliest created profile as the group default
    regardless of usage` becomes the bootstrap rule (no recorded
    active → earliest-created, usage ignored) — same assertions, new
    meaning.
  - The cooldown startup tests reframe from "startup selects the
    default" to the bootstrap/sticky rules (a cooling account with no
    recorded active still bootstraps by stored order; cooldown never
    affects startup) — assertions preserved where the rule coincides.
  - `a recorded active that left the group falls back to the group
    default` → falls back to the earliest-created profile; extended:
    `ensureStartupActive` re-records the earliest remaining profile
    after the recorded active was deleted.
  - New `resolveEntryProfile` tests: current wins; deleted/unknown
    current bootstraps to the first stalker profile; non-stalker
    profiles are never the entry profile; no stalker profiles → null.
- `StalkerAccountFailoverTest`: the two startup tests keep their
  assertions (bootstrap coincides with the old default in their
  fixtures) and are renamed/re-commented to the bootstrap rule;
  `selectStartupAccounts` calls become `ensureStartupAccounts`.
- `RobustnessTest`: the two preferences round-trips drop
  `defaultProfileId` (the field no longer exists); a stored JSON
  carrying the orphaned key must still decode — covered by the
  existing legacy-key pattern in the same tests.

Device-only androidTest (cannot compile on this VM — no androidx.test
artifacts, no device; updated for coherence, flagged as unverified
here, same standing caveat as previous builds):

- `NavigationRobustnessTest`: drops `makeDefaultProfile`; the
  first-save assertion compares the route provider against the
  model's current profile.
- `ProvisionProfileTest`: drops `makeDefaultProfile` and the stored
  `defaultProfileId` assertion; asserts the provisioned profile is
  the model's current profile.
- `BrowseNavigationTest`: drops `makeDefaultProfile` and the
  "Set as default" action; the awaited state is the second profile
  becoming current by being opened.
- `SettingsNavigationTest`: `fresh.defaultProfile` →
  `fresh.currentProfile`; the stored-`defaultProfileId` assertion
  becomes a current-profile assertion; `playbackResetKeepsTheDefault
  ProfileAndProviderData` is renamed `playbackResetKeepsTheCurrent
  ProfileAndProviderData` — the reset no longer preserves a default
  (there is none); it must leave the current profile and provider
  data intact.
- `TvFlowTest.defaultProfilePersistsAndDeletingDefaultSelects
  Remaining` is rewritten as `currentProfilePersistsAndDeleting
  CurrentSelectsRemaining`: opening a profile makes it current and
  it survives a model recreation; deleting the current profile
  falls back to the remaining one; deleting the last leaves none.
- `PerformanceTest`: `defaultProfile != null` → `currentProfile != null`.

## TV check for Karan

1. Fail over once (StbEmu steals the default account's token) so the
   app switches to the sibling; force-stop and relaunch — Live TV
   should open on the **sibling**, not bounce back.
2. Profiles screen: no "Set as default" anywhere; the profile you
   last opened carries the "Current profile" label.
3. Open provider B from the profiles screen, then tap the VOD tab —
   VOD opens **B's** video club, not the old default's.
4. Delete the current profile — Live/VOD entry falls back to the
   remaining profile; nothing dangles.

## Outcome (2026-11-30)

Shipped. Implementation bb9ee59 on `feature/app-managed-active-account`,
security-nit fix f909ea1, review fix round c825796; merged to main as
30ad1be and pushed. Failover spec amended (Amendment 5).

- Consumer inventory: the plan's table held; the implementation also
  found and updated three extra androidTest call sites
  (`OptimizationRegressionTest`, `LiveNavigationTest`,
  `SettingsNavigationTest:78`). Every `defaultProfile` /
  `makeDefaultProfile` / `groupDefault` / `selectStartupActive`
  reference is gone from main, test, and androidTest sources; the only
  surviving reads of the legacy key are `Store.legacyDefaultProfileId()`
  (raw JSON, bounded to 256 chars) and the RobustnessTest orphan-key
  pin.
- Tests: full pure-JVM suite 319 run / 46 failed, failure set
  byte-identical to the environmental baseline; StalkerAccountsTest
  40/40, StalkerAccountFailoverTest 30/30 — including the reversed
  stickiness test, the previous-session-winner-serves-first test, the
  three seeding tests plus the stale-entry seed test added in the fix
  round, and the four `resolveEntryProfile` tests.
- Reviews: @security-reviewer PASS (one defense-in-depth nit — the
  256-char bound — fixed in f909ea1). @code-reviewer CHANGES REQUESTED
  with no production blockers: one major androidTest coherence defect
  (the startup test's SEARCH cold start asserted a current profile
  nothing had established — setup now opens the profile), the seed's
  stale-entry divergence (fixed to the membership test, mirroring
  `ensureStartupActive`), and four minors (explicit open in
  ProvisionProfileTest, PerformanceTest gate restored to "any stalker
  profile", profiles focus follows `resolveEntryProfile`,
  resetProviders ordering). Delta re-review: APPROVE, all six fixed,
  no new defects.
- Gates: "APK GATE: PASS" on the delivered APK. Class parity on
  classes3.dex vs the previous build: 743 → 736 defined; the 7 absent
  classes are all unreferenced compiler synthetics of the removed
  code paths (the deleted constructor-default lambda, the "Set as
  default" lambda, three d8 backports) — verified zero references in
  the new dex; every other APK entry is CRC-identical to the previous
  build.
- APK: ~/workspace/777tv-0.14.1-dev.apk, 6,481,600 bytes, SHA-256
  52ded6181e41c247926ed2df6b3e7c095430c7282fb4af0f1e38ed19cb730f5a.
  Release v0.14.1-dev3 asset replaced (size + digest verified via gh)
  with a notes update appended.
- TV check for Karan: the four scenarios in the plan above (sticky
  relaunch after a failover, no "Set as default" + "Current profile"
  label, VOD opens the current profile's club, deleting the current
  profile falls back cleanly).
