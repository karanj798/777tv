# Manage profiles grouped by host

Status: plan + research complete; the blocking in-flight build
("app-managed active account state replaces default profile") has
merged to main @30ad1be and its post-merge state is verified below.
Implementation proceeds on `feature/manage-profiles-grouped-by-host`.

Karan's spec (2026-11-30), verbatim structure:

```
Provider or Host
- account 1
- account 2

Provider or Host
- account 1
- account 2
```

Presentation revamp only: no behavior changes to grouping, failover,
favorites, or account-state logic.

## Surfaces found (research)

- **`ProfilesScreen` (`NativeBrowse.kt`) is the only profile-list
  management surface.** It is reached two ways, both landing on the
  same screen: the Live TV section's Browse
  (`Route.Browse(Section.LIVE)`), and Settings → "Manage IPTV
  profiles" (`FleetModel.manageProfiles()` → the same route).
  Settings has no profile list of its own — only that entry button
  and the storage actions. **The grouped layout applies to
  `ProfilesScreen`; both entry points get it for free.**
- `ProviderForm` is the add/edit form, not a list surface. It hosts
  Test connection and (Add flow only) the bulk-import section. It is
  unchanged by this build; it remains the destination those actions
  are reached through.

## Post-merge state (verified on main @30ad1be)

- The default designation is gone: no `defaultProfile`,
  `makeDefaultProfile`, "Set as default", or "Default profile"
  anywhere in main sources (only the bounded legacy read of the
  orphaned stored key remains, in `Store.legacyDefaultProfileId()`).
  Nothing default-shaped may (re)appear in this build.
- `ProfilesScreen` rows are `ProfileRow(provider, current)`; the
  subtitle shows "Current profile" for the app-wide current
  profile; the "⋯" menu is exactly **Edit profile** / **Delete
  profile**; the screen subtitle reads "Your current profile opens
  with Live TV."; `focusTarget()` prefers the entry profile
  (`resolveEntryProfile`).
- The per-group active state is the persisted map
  `Store.activeByHost()` (group key → profile id), and
  `FleetModel.store` is public, so the screen can read it directly
  — **no new model accessor is needed**. The map is authoritative:
  an explicit open records the opened profile as its group's
  active (`Repository.noteProfileOpened` → `markActive`), a
  failover success does the same, and startup bootstraps any
  multi-account group that lacks a record
  (`ensureStartupActive`). Singletons are never recorded (the
  state layer leaves them untouched), and when the failover flag
  is off the map is not maintained at all.

## Pre-existing action inventory (all preserved)

| Action | Today | After this build |
| --- | --- | --- |
| Open/select profile (stalker → Channels; non-stalker → edit form) | card click | account-row click, same routes |
| Edit profile | row "⋯" menu | row "⋯" menu, same |
| Delete profile (confirm dialog, domain-grouping retention rules) | row "⋯" menu | row "⋯" menu, same |
| Test connection | inside ProviderForm (add/edit) | unchanged — reached via Edit profile, exactly as today |
| Add profile | screen header button | unchanged |
| Bulk import | ProviderForm Add flow | unchanged — reached via Add profile |
| Storage-broken repair state | empty state + "Open settings" | unchanged |

## Design

### Pure assembly — new file `ProfileGroups.kt` (no Android deps)

```kotlin
sealed interface ProfileListRow
data class ProfileGroupHeader(val groupKey: String, val label: String) : ProfileListRow
data class ProfileAccountRow(
    val provider: Provider,
    val active: Boolean,
    val macHint: String?,
    val setupRequired: Boolean,
) : ProfileListRow

fun assembleProfileList(
    providers: List<Provider>,
    activeIdByGroup: Map<String, String>,
): List<ProfileListRow>
```

Rules:

- **Group key** = `providerGroupKey(provider)` — the hostname
  grouping shipped 2026-11-30 (`portalGroupKey`: URL hostname
  lowercased, scheme/port/path ignored, subdomains distinct;
  `"provider:<id>"` singleton fallback for an unparseable URL).
- **Header label** = the hostname when one parses. For a singleton
  fallback group there is no hostname; the header shows the sole
  profile's name (documented default — the group still gets a
  header so the structure is uniform).
- **Every profile appears exactly once.** This deliberately does
  NOT reuse `StalkerAccounts.groups()`: that function is
  stalker-only and MAC-deduped for failover, and a management view
  must never hide a profile the user may need to edit or delete
  (a legacy duplicate-MAC profile stays visible here). Grouping
  here is presentation-only, over all profiles regardless of kind.
- **Ordering (deterministic):** groups in order of their
  earliest-created profile — first-appearance order over the input
  list, which is Store/creation order; accounts within a group in
  input order. The current UI is a flat list in Store order, so
  relative account order is unchanged; grouping only inserts
  headers. No sort change is being smuggled in.
- **Active marking:** an account is `active` when
  `activeIdByGroup[groupKey] == provider.id` — with one
  presentation rule on top: a **singleton group's sole account is
  always marked active** (it is the only account that can serve
  that host; the state layer simply never records singletons).
  A multi-account group with no recorded active marks none (the
  requirement's "or none" case), and no group can ever show two.
  The screen passes the recorded map only when the failover flag
  is on (`preferences.accountFailover`); with the flag off the map
  is unmaintained, so the screen passes an empty map and only the
  singleton rule marks anything — the marker never claims a
  managed active account the state layer isn't keeping.
- **"Current profile" subtitle is superseded** by this marker.
  The current profile is always its own group's recorded active
  (explicit opens and failover both record it), so it stays
  marked; the per-group "Active account" label additionally
  covers every other group's serving account, which the single
  global label could not express. One state label per row, in
  plain language.
- **MAC hint:** when two or more accounts **in the same group**
  share a name (trimmed, case-insensitive), each of them gets
  `macHint = "MAC ends in XX"` — the last octet of the normalized
  MAC, uppercase. Last octet is the ceiling: no fuller MAC on the
  row (full MACs stay in the edit form, as today). Unique names
  get no hint; same name in different groups gets no hint; a MAC
  that normalizes to fewer than 2 hex digits gets no hint.
- `setupRequired = kind != "stalker"` — preserves today's
  "Setup required" subtitle behavior for non-stalker profiles.

### Screen changes — `ProfilesScreen` + `ProfileCard` (`NativeBrowse.kt`)

- The adapter becomes `NativeAdapter<ProfileListRow>` with two
  view types (the adapter already supports a `type` lambda):
  header rows and account rows. DiffUtil keys: `"header:<groupKey>"`
  for headers, the provider id for accounts (stable ids and the
  existing focus tags `"profile:<id>"` / `"profile-options:<id>"`
  are preserved verbatim).
- **Header row:** a plain, non-focusable, non-clickable text view —
  hostname at 19sp bold in the theme text color, with clear
  spacing above its group. Non-focusable items are skipped by
  RecyclerView's D-pad focus search, so traversal runs
  account → account across group boundaries without stranding
  focus on a header. Headers carry no action.
- **Account row (`ProfileCard`):** name as today; the subtitle is
  composed from parts joined with " · ": "Active account" when
  active, "Setup required" when non-stalker, and the MAC hint
  when present. The "⋯" options menu is untouched (Edit/Delete).
- **Screen subtitle copy:** "Your current profile opens with
  Live TV." is replaced with copy describing the grouped view:
  "Grouped by portal. The active account is the one in use for
  each portal."
- **Initial focus:** unchanged in spirit — the entry profile's
  card (`resolveEntryProfile`, as the sticky build left it).
  Implementation care: the current `focusTarget()` casts every
  list child to `ProfileCard`; with header views interleaved that
  cast would throw, so child lookup must use a safe cast and skip
  headers. `restoreFocus` keeps working off the same tags; its
  index lookup searches the row list for the account row
  (headers shift adapter positions — handled by searching rows,
  not assuming position == profile index).
- Empty-providers and storage-broken states are untouched.

## Steps

1. Branch `feature/manage-profiles-grouped-by-host` off main
   @30ad1be (contains the sticky-state build — verified).
2. `ProfileGroups.kt` + `ProfileGroupsTest` (pure JVM).
3. `ProfilesScreen`/`ProfileCard` rework per above.
4. Full pure-JVM suite; @code-reviewer; @security-reviewer;
   fix rounds as needed.
5. Merge to main, push, rebuild APK, `~/workspace/verify-apk.sh`
   must print APK GATE: PASS, replace the dev3 release asset
   (size-verified), append release notes.

## Tests

`ProfileGroupsTest` pins: multi-group assembly with headers in
first-appearance group order; accounts in input order within a
group; single-account groups (sole account marked active);
interleaved input still groups correctly; active marking (exactly
the recorded account in a multi-account group; none when the
group has no record; none when the recorded id is not in the
group; never two); MAC hint only for same-named accounts within
the same group (not across groups, not for unique names, not for
an unparseable MAC); unparseable URL → singleton group with
fallback header label; non-stalker profile grouped with
`setupRequired`; empty input → empty list.

Full pure-JVM suite at the environmental baseline (46 failures,
set-identical) apart from documented changes.

## Risks / rules touched

- **App data:** none — presentation only; no storage format
  changes; no profile is created, altered, or hidden.
- **Playback:** none.
- **API 24:** no new APIs; `sealed interface` is Kotlin-only.
- **Secrets:** rows show at most a MAC last octet; no URLs, full
  MACs, or credentials are added to any screen, log, or test
  (fixtures use synthetic hosts/MACs).
- **Focus (file-scoped rule — check focus order for every new
  screen):** headers non-focusable; account focus order follows
  list order; focus restore by tag unchanged. The behavioral
  proof is Karan's TV check, as with all UI builds on this VM.

## Manual TV check (for Karan)

Open Manage profiles (or Live TV with no profile open): profiles
appear under hostname headers; the serving account in each group
reads "Active account"; two same-named accounts on one host show
"MAC ends in …"; D-pad moves through accounts without landing on
headers; Edit/Delete/Test connection behave as before.

## Outcome

SHIPPED 2026-11-30. Implementation 3b23187 on
`feature/manage-profiles-grouped-by-host`, merged to main @5885f92,
pushed. Reviews: @code-reviewer APPROVE (no blockers; its one
minor note referenced a stale comment that grep shows does not
exist in the tree — zero `ProfileRow` occurrences remain, nothing
to sweep), @security-reviewer PASS (hostname header is a strict
subset of what the edit form already shows; last-octet ceiling
verified at the single subtitle sink; contentDescriptions clean;
fixtures synthetic).

As built: `assembleProfileList` in `ProfileGroups.kt` (pure) +
`ProfilesScreen` adapter over `ProfileListRow` with non-focusable
19sp header rows; active ids read from `m.store.activeByHost()`
only when `preferences.accountFailover` is on; subtitle parts
"Active account" / "Setup required" / "MAC ends in XX";
`focusTarget()` safe-cast child scan (the pre-existing hard cast
would have thrown on header views); `restoreFocus` searches rows
for the account entry. No FleetModel accessor was needed —
`FleetModel.store` is public. Tests: ProfileGroupsTest 13/13;
full pure-JVM suite 332 run / 46 failures, set-identical to the
environmental baseline. APK: classes3.dex defined-class diff vs
the previous build is exactly this change (+ProfileGroups classes
and adapter synthetics, −ProfileRow and one renumbered synthetic);
APK GATE: PASS; dev3 asset replaced and size-verified
(6,485,696 bytes, SHA-256 df533a2f…). Karan's TV check remains
the behavioral gate (grouped headers, Active labels, D-pad
traversal skipping headers).
