# Plan: Query optimization bundle — retry, prefetch, test-connection, guide, drill cache

Status: APPROVED by Karan 2026-11-28 ("Bundle all four fixes after the
drill fix lands"), plus the audit's drill-level caching footnote.
Source: `asdf/plans/query-performance-audit.md` (committed alongside
this plan), items 1, 3, 4, 5 and 6-narrowed of its §8 ranking. The
drill-down sweep itself (audit item 2, first half) already shipped in
the VOD drill-down paging fix (main @3184cf1).

Ground rules for the whole bundle: no behavior change to what is
displayed or played; request volume only goes down; session reuse,
throttling (`MIN_HANDSHAKE_INTERVAL_MS`, `REAUTH_DELAY_MS`) and the
429-never-retried rules are untouched; no version bump; no new
dependencies; Kotlin only.

## 1. Live playback retry must not refetch the catalog

Today: `Playback.connect(refresh = true)` on a retry →
`Repository.liveWatch(refresh = true)` → `StalkerClient.watch(refresh =
true)`, which inside the session calls `Session.channels()` — a live
`catalog()` (`get_genres` + `get_all_channels`, or the entire
ordered-list paging fallback) that **bypasses the Repository disk
catalog cache entirely**, only to look up one channel's current
`command`, discarding everything else. Paid per retry, on exactly the
path that runs when the portal is already misbehaving (≈8.4 MB on
Karan's portal).

Fix:

- `StalkerClient.watch(provider, channel)` loses the `refresh`
  parameter and the in-session `channels()` lookup. It create_links
  the channel it is given — 1 request, always.
- `Repository.liveWatch(p, c, refresh)` owns refresh resolution:
  - `refresh = false`: unchanged — `stalker.watch(p, c)`.
  - `refresh = true`: resolve the channel from `channels(p)` — the
    normal disk-cache path (0 requests while the cache is fresh; a
    live fetch only on miss/stale, and that fetch *rewrites* the
    cache instead of being discarded). If the channel is absent
    there, fall back once to `channels(p, forceRefresh = true)`; if
    still absent, throw the existing message ("This channel is no
    longer in the portal. Refresh the channels."). Then
    `stalker.watch(p, resolved)`.
  - Worst case is therefore one catalog fetch through the shared
    cache path; the common retry costs exactly 1 `create_link`.
- `Playback.kt` is untouched (same `liveWatch` signature).

## 2. VOD prefetch window: 8 pages ahead → a 3-page window

`VodScreen.PREFETCH_AHEAD_PAGES` is 8: every applied page warms up to
8 speculative pages, which are pure waste on a category switch and
compete for the single operations mutex with drill/play calls.

Fix: the in-hand window becomes **3 pages total including the frontier
(highest loaded) page** — i.e. `PREFETCH_AHEAD_PAGES = 2` with the
constant's doc updated to state the window semantics ("pages warmed
past the highest loaded page; highest loaded + warmed = a 3-page
window"). `PREFETCH_CONCURRENCY` stays 2; the sliding-window arming
logic is unchanged. Scroll-ahead feel is preserved: the list triggers
the next page 6 rows before the end, and 2 warmed pages sit behind it.

## 3. Provider test connection: auth-only probe

Today: `FleetModel.testProvider()` calls `repository.channels()` — a
full cold catalog fetch (≈8.4 MB) to answer "can I connect?".

Fix:

- New `StalkerClient.probe(provider)`: runs one empty session
  operation, so session creation performs exactly `handshake` +
  `get_profile` (2 requests for a not-yet-cached provider; 0 for an
  already-authenticated session, which is still a valid proof).
  Expiry/re-auth semantics come free from `session()`.
- New `Repository.probe(p)` delegating to it.
- `FleetModel.testProvider()` calls `repository.probe(valid)` instead
  of `repository.channels(valid)`. Success/failure surfacing is the
  same mechanism (`connectionStatus` on success, `error` via the same
  `request {}` path on failure). **One visible string change:**
  the success text loses its channel count ("Connected · N channels"
  → "Connected") because an auth-only probe cannot know the count.
  Nothing in browse/playback changes.

## 4. Guide: poll aligned to TTL; EPG fallback narrowed, not re-parameterized

Two audit blemishes (§6):

a) `LiveScreen.loadGuide` re-polls every **60 s** while
   `Repository.guide` caches for **300 s** — 5× more wake/check/render
   cycles than the data can change. Fix: `delay(60000)` →
   `delay(300000)` in the poll loop, matching the cache TTL.

b) The `get_epg_info` fallback fetches period-wide data (no `ch_id`)
   and `parseGuide` discards all but one channel — per selected
   channel, per TTL expiry.

   **Ground-truth check (done at plan time, per the standing protocol
   rule):** the portal's own client on disk
   (`xpcom.common.js`, `epg_loader.load`, all four portal variants)
   calls `get_epg_info` with only `type`, `action` and `period` —
   **it never sends `ch_id`**, and no on-disk source evidences a
   per-channel variant of this call. Per Karan's instruction, no
   protocol parameter may be guessed: `ch_id` scoping is therefore
   NOT shipped.
   
   Narrowing instead (displayed data identical — same response, same
   `parseGuide` filter): `StalkerClient` caches the period-wide
   fallback response per provider for the same 300 s the Repository
   guide cache uses (keyed by provider hash, timestamped with the
   client's injectable clock). On a short-EPG-less portal the fallback
   then costs **one period-wide fetch per provider per TTL window**
   instead of one per selected channel; every channel's guide is
   parsed locally from the cached response. The `get_short_epg` path
   is untouched.

## 5. Cache drill-down pages in Repository for the session

`Repository.vodSeriesDetailPage` is deliberately uncached today, so
backing out of a season and re-entering it re-fetches every page.

Fix: cache drill pages exactly like VOD list pages — a session-only
in-memory map (`vodDrillPageCache`) keyed
`"${p.hashCode()}/drill/$categoryId/$genreId/$movieId/$seasonId/$episodeId/$page"`,
capacity 64, stored through the existing `remember()` helper, and
cleared in `Repository.refresh()` alongside `vodPageCache` /
`vodCategoryCache`. Provider-hash keys give the same invalidation
story as the existing VOD caches (edits change the hash; provider
switch uses a different key; forced refresh clears via `refresh()`).
Update the function's "uncached" doc comment.

## Tests (pure JVM, in-memory FakePortal transport — no sockets)

Extend the existing suites (StalkerSessionTest-style fake transport
that records every query):

- **Item 1 (request counting):** Repository over a fake portal with a
  pre-seeded `StalkerCatalogFileCache` (temp dir) and a warm session:
  `liveWatch(refresh = true)` issues exactly one request —
  `create_link` — and zero `get_all_channels` / catalog
  `get_ordered_list` calls. Plus: channel absent from the disk cache
  triggers at most one catalog fetch (through `channels()`), then the
  create_link.
- **Item 3 (request counting):** fresh client `probe()` issues
  exactly `[handshake, get_profile]`; a second `probe()` on the same
  client issues no further requests (session reuse).
- **Item 4b:** fake portal where `get_short_epg` fails 404 and
  `get_epg_info` returns two channels' programs: `guide()` for both
  channels issues exactly one `get_epg_info` request, and each result
  contains only its own channel's rows.
- **Item 5:** `Repository.vodSeriesDetailPage` called twice with
  identical arguments issues the underlying `get_ordered_list` once;
  a different page argument fetches again.
- Items 2 and 4a are constant changes in UI code with no existing
  unit-test surface; verified by code review + the on-TV check below.

Existing suites must stay green: StalkerVodTest, StalkerSessionTest,
StalkerFetchTest, AudioLanguageTest (and the rest of the pure-JVM
cluster where the environment allows).

## Manual check (TV, after install)

- Kill a live stream's portal connection (or use a flaky channel) and
  confirm retry reconnects noticeably faster than before.
- Test-connection on the profile form answers quickly.
- Open a show, enter a season, back out, re-enter: episodes appear
  instantly (no Loading…).
- Guide on a selected channel still populates and updates.

## Outcome

Shipped 2026-11-28. Implementation commit `37c73ba` on
`feature/query-optimization-bundle`, merged to main as `9c30845`
and pushed (main + feature branch).

- **Item 1:** `StalkerClient.watch()` create_links the given channel
  only; `Repository.liveWatch(refresh = true)` resolves through the
  disk catalog cache with exactly one forced-refresh fallback.
  Proven by request counting: a refresh with a warm cache issues
  exactly `[create_link]`; channel absent → exactly one
  `get_all_channels`, then the create_link.
- **Item 2:** `PREFETCH_AHEAD_PAGES` 8 → 2 (highest loaded + 2 warmed
  = a 3-page window); concurrency unchanged at 2.
- **Item 3:** `StalkerClient.probe()` / `Repository.probe()` added;
  `testProvider` is auth-only (`[handshake, get_profile]` exactly,
  second probe adds none). Success string is now "Connected" (the
  flagged count removal).
- **Item 4:** guide poll 60 s → 300 s; the `get_epg_info` fallback
  response is cached per provider for 300 s in `StalkerClient` — two
  channels' guides cost one period-wide fetch. No `ch_id` shipped,
  per the ground-truth decision above.
- **Item 5:** `Repository.vodDrillPageCache` (session-only, cap 64,
  cleared in `refresh()`); identical drill-page calls now fetch once.

Reviews: @code-reviewer APPROVE (no blocking findings; two info
notes — the slash-joined drill key follows the existing vodPageCache
convention, and `epgInfoCache` self-expires on read with no explicit
clear, same note as @security-reviewer). @security-reviewer PASS
(fixtures synthetic only; caches memory-only; no new network surface;
user data untouched).

Tests: 54/54 pure-JVM — StalkerVodTest 27/27, StalkerSessionTest
11/11, StalkerFetchTest 4/4, AudioLanguageTest 3/3, GuideTest 3/3,
new QueryOptimizationTest 6/6 (request-count assertions for items 1,
3, 4b, 5). Full app compiles clean. One deviation: the item-1 test
warms the session via the new `probe()` instead of `channels()`
(a seeded disk cache makes `channels()` issue zero requests and
create no session); the `[create_link]` assertion is unchanged.

APK: ~/workspace/777tv-0.14.1-dev.apk rebuilt via the manual
pipeline (kotlinc → d8 → swap classes3.dex → zipalign → apksigner),
6,416,040 bytes, SHA-256
dc3c77df54c1e66827256f38b5eb1c519b326561f2201bd374b0fe44f5a64a00.
`verify-apk.sh`: APK GATE: PASS (signer f693872b…, zipalign OK,
resources.arsc Stored, manifest xyz.billybishop4.fleet.tv.dev,
11,910 defined classes). Only classes3.dex changed vs the previous
build (442 of 446 entries byte-identical). App-dex parity 654 →
657 defined classes: +4 are the probe() coroutine state machines
(Repository/StalkerClient) and the cached vodSeriesDetailPage
wrapper classes; −1 is the old uncached vodSeriesDetailPage state
machine it replaced; everything else is in-place body changes.

TV check is Karan's: a live retry reconnects without the long
catalog stall; profile test-connection answers quickly; re-entering
a season renders instantly; the guide still populates.
