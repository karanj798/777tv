# Query Performance Audit — Stalker portal client (READ-ONLY)

Date: 2026-11-28 · Tree audited: main @15b141a · Method: code reading only
(Stalker.kt, Repository.kt, VodScreen.kt, LiveScreen.kt, SearchScreen.kt,
FleetModel.kt, StalkerCache.kt, Http.kt, Playback.kt, MainActivity.kt,
NativeUi.kt) against on-disk portal ground truth
(~/workspace/xpcom-compare/mod/zkat-vclub.js, xpcom.common.js, FINDINGS.md).
No live portal calls were made. No code was changed.

Counting convention: one "request" = one load.php call (or one HTTP fetch for
artwork/discovery). The theoretical minimum is what the portal protocol, as
evidenced by the portal's own client JS on disk, needs to produce the same
screen.

## Architecture facts the counts rest on

- **One authenticated session per provider**, cached in memory (LRU, 4
  providers), token never on disk. Every portal operation runs inside that
  session; `handshake` + `get_profile` happen only in `authenticate()` —
  once per session creation and once after a token rejection. `get_profile`
  is never called anywhere else. This part is optimal.
- **All portal operations serialize through a single client-wide Mutex**
  (`StalkerClient.operations`). No two portal calls are ever in flight at
  once, whatever the UI asks for. Every wait analysis below follows from
  this plus the two throttles.
- **Throttles:** `MIN_HANDSHAKE_INTERVAL_MS` = 2000 (client-global, not
  per-provider) spaces handshakes; `REAUTH_DELAY_MS` = 2000 is waited out
  **while holding the mutex** after an `ExpiredPortal`, before the single
  allowed re-auth. A token expiry can therefore stall every queued portal
  operation by ~2 s (re-auth delay) + up to ~2 s (handshake-interval
  remainder) + the re-auth round trips themselves.
- **Errors:** `HttpFailure` (including **429**) is never retried and never
  triggers re-auth — portal-polite and correct. Portal call timeout is
  15 s. `ExpiredPortal` retries the *whole operation* exactly once (see §7).
- **HTTP layer** (Http.kt): manual redirect following (≤5), gzip, 20 MB
  body cap, cancellation disconnects the socket — so cancelling a coroutine
  does abort an in-flight portal call and release the mutex.

## 1. Live TV open

| Path | Requests today | Minimum | Gap |
|---|---|---|---|
| Re-enter Channels screen, same provider, channels in memory (FleetModel short-circuit) | 0 | 0 | — |
| Cold open, disk catalog cache fresh (≤ 3 days, StalkerCache TTL) | **0** | 0 | — |
| Cold open, cache miss/stale | **4**: handshake, get_profile, get_genres, get_all_channels (6 when the portal demands second-step auth: +do_auth, +get_profile) | 4 (6) | — |
| "Refresh channels" (Options → Refresh / retry on the Channels route) | same as cold miss: full catalog re-download + cache rewrite | 4 — the protocol on disk has no delta/conditional catalog call | — in count; see §7 for the byte cost |

Notes:

- The happy path is optimal. On Karan's portal the catalog is one
  `get_all_channels` response (≈5,842 channels / ≈8.4 MB, measured during
  the earlier catalog-cache work, not re-measured here).
- **Fallback cliff:** if `get_all_channels` errors (400/404/405/501) or
  returns a short page, `catalog()` falls back to paging
  `itv get_ordered_list` over the *entire lineup* — `ceil(total_items /
  max_page_items)` sequential calls inside the same session (loop cap
  3,000 pages). Which branch a given portal takes cannot be determined
  from code alone.
- **Discovery tax (one-time per session):** if the configured URL's first
  endpoint is not a Stalker API, auth costs 1–2 failed handshakes + a
  `finalUrl` redirect walk (body never read) + handshakes on discovered
  candidates. The winning address is kept in the session, so this is paid
  once per session lifetime, not per operation.

## 2. Category switch

| Where | Requests today | Minimum | Gap |
|---|---|---|---|
| Live TV category / group / search | **0** — in-memory `ChannelIndex` filter; search debounced 150 ms, also in-memory | 0 | — |
| VOD category switch | **1** `get_ordered_list` page 1 (session already authenticated — no handshake/profile), **plus up to 8 speculative prefetch pages** (see §3) | 1 | up to +8 speculative |

Wait-stacking on a VOD switch: the page-1 call queues on the single mutex
behind whatever is in flight — typically one prefetch page from the
*previous* category (prefetch is cancelled on switch, and cancellation
disconnects the socket, so the residue is at most the current call's
remainder, worst case bounded by the 15 s timeout).

## 3. VOD browse (list paging, prefetch, posters, search)

- **Open the VOD section:** `vodCategories` = 1 request (then held in
  Repository's session-only cache, cap 8), + page 1 of the first category
  = 1, + prefetch ≤ 8 → **2 to render, up to 10 actually issued**. Minimum
  to render: 2.
- **Scroll paging:** 1 request per new page, triggered 6 rows before the
  end; pages are deduplicated by Repository's session page cache (cap 64
  pages across categories). Matches the protocol minimum — vclub.js also
  pages one `get_ordered_list` at a time and renders per page.
- **Prefetch discipline:** after every applied page, `armPrefetch()`
  warms a sliding window of **8 pages past the highest loaded page**, at
  most **2 concurrent** (further serialized by the client mutex anyway),
  only when the portal reported a usable total + page size. Pages land in
  the page cache, so they are not wasted if the user keeps scrolling in
  the same category; they are pure waste when the user switches category
  or backs out — and they compete for the single mutex with
  user-initiated calls (drill-downs, create_link). 8 pages ≈ 8× the
  render minimum per switch.
- **Posters/artwork:** Coil with 16 MB memory / 64 MB disk cache, sized
  requests (52×72 row thumbs, 200×250 album card), dispose-on-recycle.
  No N+1 — poster URLs arrive inside the list payload. Minor: the two
  sizes of the same URL are separate cache keys, so one screenshot can be
  downloaded twice (thumb + card). Portal screenshots are small; low
  impact.
- **Search:** portal VOD has **no search UI at all** (SearchScreen is the
  Stremio section). vclub.js on disk drives its search box through the
  same `get_ordered_list`. This is a feature gap, not a performance
  defect, and is noted only so it is not mistaken for an audited flow.

## 4. Drill-down (seasons / episodes / files) — KNOWN ISSUE, fix in flight

Summarized, not re-derived: `StalkerClient.vodSeriesDetail()` sweeps
**every page of a level sequentially (cap `MAX_DETAIL_PAGES` = 50) and
returns nothing until the sweep completes**; `parseVodDetail` maps a
missing/non-positive `total_items` to −1, which defeats the total-based
stop, so a portal that reports no usable total (or keeps returning full
pages) burns the full sweep. Three levels (seasons → episodes → files) =
three sweeps. Repository deliberately does **not** cache drill levels, so
backing out and re-entering the same season re-sweeps from page 1.
Protocol minimum per vclub.js: 1 page per level to render, further pages
on demand. The concurrent feature branch addresses the sweep; the
uncached-levels point is *not* part of that fix's stated scope and is
recorded here for the ranking in §8.

## 5. Playback start (OK press → first frame)

| Action | Requests today | Minimum | Gap |
|---|---|---|---|
| Live: OK on a channel (preview starts) | **1** `create_link` (refresh=false, existing cmd) | 1 — create_link is per-play by protocol | — |
| Live: OK again (expand preview to fullscreen) | **0** — same player instance expands | 0 | — |
| Live: zap to another channel | **1** `create_link` per tune | 1 | — |
| VOD: play a movie / episode / file | **1** `create_link` (vodWatch) | 1 | — |
| **Live: playback error → automatic retry** (up to `preferences.liveRetries` times) | **per retry: full `catalog()`** — get_genres + get_all_channels (or the entire ordered-list paging fallback) — **+ 1 create_link** | 1 create_link with a fresh cmd; at most one targeted refresh | **the full catalog, fetched and discarded except one channel's cmd** |

The retry path is the most expensive hidden flow in the app:
`Playback.connect(refresh=true)` → `Repository.liveWatch(refresh=true)` →
`StalkerClient.watch()` calls `Session.channels()` = a live `catalog()`
fetch, **bypassing the Repository disk catalog cache entirely**, only to
look up the one channel's current `command`. On Karan's portal that is
≈8.4 MB and, on the fallback branch, potentially hundreds of sequential
page calls — paid *per retry*, on exactly the path that runs when the
portal is already misbehaving.

## 6. Guide / short EPG, per-row queries, local writes

- **Trigger discipline is good:** the schedule loads only when a channel
  is OK'd into preview (`openChannel` → `loadGuide`), never on focus —
  no per-row or per-focus N+1. Channel rows make zero portal calls.
- **Poll/TTL mismatch:** `loadGuide` re-polls every **60 s** for as long
  as the channel stays selected, but Repository's guide cache TTL is
  **300 s** (cap 24 channels). Network cost is therefore ≈1
  `get_short_epg` (size=8, small) per 5 min per selected channel — the
  60 s loop is mostly cache hits, but it wakes, re-checks and re-renders
  5× more often than the data can change.
- **Fallback payload:** if `get_short_epg` returns 400/404/405/501, the
  client falls back to `get_epg_info` with `period=2` and **no ch_id** —
  a period-wide EPG pull; `parseGuide` then keeps only the selected
  channel's rows. On a portal without short EPG, every selected channel
  (re)fetches a lineup-wide payload and discards nearly all of it. (The
  exact server-side payload scope cannot be verified from code alone;
  the on-disk client uses `get_epg_info` as a general EPG pull in
  xpcom.common.js.)
- **Favorites / history / progress:** `toggleFavorite`, watch progress,
  saved titles — local store writes only, **0 requests**. Optimal.

## 7. Cross-cutting

- **Redundant calls within one flow:** none found on the happy paths —
  categories, pages, guide and catalog are all cached at the right layer.
  The exceptions are the §5 retry catalog refetch and the §3 prefetch
  speculation.
- **ExpiredPortal duplication:** the single allowed retry re-runs the
  *whole* operation. For `catalog()` (get_genres → get_all_channels), an
  expiry on the second call fetches genres twice. Bounded (≤2×) and rare;
  noted, not ranked high. Drill pages are per-page session calls, so an
  expiry there retries only that page — good granularity.
- **Handshake frequency:** 1 per session creation + 1 per expiry. With
  the session LRU at 4 providers, alternating between 5+ providers would
  thrash sessions and re-auth per switch; not a real-world pattern for
  this app's user base (1–2 profiles), recorded for completeness.
- **Profile-test cost:** `FleetModel.testProvider()` (the profile
  form's test action) calls `repository.channels()` — a **full cold
  catalog fetch** (≈8.4 MB on Karan's portal) to answer "can I connect?".
  `handshake` + `get_profile` (2 small requests) prove the same thing.
- **VOD restore-after-player:** `restorePages()` re-walks pages 1..N
  (≤50) *sequentially*. While the pages survive in the 64-entry session
  page cache this costs 0 portal requests; after eviction it is N
  sequential fetches before the list is whole again.
- **Fetched and discarded:** §5's retry catalog (all but one row), §6's
  fallback EPG (all but one channel), §3's abandoned prefetch pages.
  Nothing else found.

## 8. Ranked fixes (impact × effort)

1. **Live playback retry must not refetch the catalog.** Resolve the
   refreshed command from the Repository/disk catalog cache (or retry
   `create_link` with the existing cmd first). Removes multi-MB,
   potentially hundreds-of-pages stalls from the failure path.
   Impact: high. Effort: small–medium.
2. **Drill-down paging** — *already in flight* on the concurrent feature
   branch (render page 1, page on demand, terminate on repeated/empty
   page). Add to that scope or a follow-up: **cache drill levels** in
   Repository like pages are, so re-entering a season is free.
   Impact: high. Effort: (in flight) + small for caching.
3. **Shrink the VOD prefetch window** from 8 pages ahead to 2–3 (or
   next-page-only until the user actually scrolls). Cuts up to ~5–6
   speculative requests per category switch and per appended page, and
   unblocks the single mutex sooner for drill/play calls.
   Impact: medium. Effort: trivial (one constant + arm condition).
4. **Lightweight provider test:** auth-only probe
   (handshake + get_profile) instead of a full catalog fetch in
   `testProvider`. Impact: medium (every profile setup/edit).
   Effort: small (one new client method).
5. **Align the guide poll with the cache TTL** (poll at ≥300 s, or drop
   the loop and refresh on selection + TTL expiry). Impact: low.
   Effort: trivial.
6. **Scope the EPG fallback** — investigate whether the portal accepts a
   ch_id on `get_epg_info`; if yes, send it. Impact: medium on
   short-EPG-less portals, zero on Karan's if it serves short EPG.
   Effort: small, but **verification needs a live portal** — do not ship
   from code reading alone (standing protocol rule).
7. **De-duplicate the ExpiredPortal retry for catalog()** (retain the
   genres result across the single retry). Impact: low (rare, ≤1 extra
   small call). Effort: small.

## 9. What could NOT be verified from code alone

- Real per-request latency and byte counts on Karan's live portal (no
  live calls permitted). The ≈5,842 channels / ≈8.4 MB catalog figures
  come from the earlier catalog-cache work in project history.
- Which `catalog()` branch Karan's portal actually takes
  (`get_all_channels` one-shot vs ordered-list paging) — depends on its
  response shape at runtime.
- Whether Karan's portal reports usable `total_items`/`max_page_items`
  on drill calls (the −1 path is inferred from `parseVodDetail` + the
  on-TV symptom).
- The true payload scope of `get_epg_info?period=2` without a ch_id
  (server-side behavior).
- How much of the prefetch window is wasted in practice (depends on real
  scrolling behavior; no telemetry exists).
- Anything after `create_link` (ExoPlayer segment fetching, CDN
  behavior) — outside the portal-query scope of this audit.
- SearchScreen / FleetModel add-on (Stremio) traffic — a different
  backend, out of scope except where noted.
