# Plan: VOD episode drill-down takes forever — page progressively, terminate the sweep

Status: APPROVED by Karan 2026-11-28 (reported from his TV: drilling
into a TV show, "Query took forever"; "Can't select episode for a tv
show" because nothing rendered until the load finished).

## Root cause (verified in code, 2026-11-28)

`StalkerClient.vodSeriesDetail()` (Stalker.kt) sweeps **every** page of
a drill level sequentially — one session round trip per page, up to
`MAX_DETAIL_PAGES = 50` — and returns nothing until the sweep ends.
`VodScreen` shows nothing until then, so a show's seasons/episodes can
take up to 50 serialized portal round trips before a single row renders.

The sweep's total-based stop often never fires: `parseVodDetail` maps a
missing/non-positive `total_items` to **-1 (unknown)**. With the total
unknown, termination depends on the empty-page and short-page stops. A
portal that returns `max_page_items = 0`, or that effectively ignores
the `p` parameter on detail calls and keeps returning the same full
page, satisfies neither — the loop runs to the 50-page cap. Karan's
portal behaves this way on drill-down calls.

## Fix

### 1. Shared termination + dedupe: `VodDetailAccumulator` (Stalker.kt)

A small internal accumulator used by every drill-level paging path:

- Keeps rows in portal order, **deduped by row id, first occurrence
  wins** (today the sweep can return the same page's rows repeatedly).
- `add(page)` returns whether another page may exist. Stops on:
  an empty page; a page adding **zero new row ids** (the repeated-page
  case — new stop, this is the bug); the reported total being reached;
  a short page (`rows < max_page_items` when the portal reports one).

### 2. Sweep hardened, page API added (Stalker.kt)

- `vodSeriesDetail()` is rebuilt on the accumulator (same signature,
  same rows/order for well-behaved portals) so its termination is the
  accumulator's, not the open-coded loop's.
- New `vodSeriesDetailPage(provider, …, page): VodDetailPage` — one
  page through one session — for progressive UI loading.
- `MAX_DETAIL_PAGES` drops **50 → 20**. Justification: the cap is only
  a backstop against a portal fabricating endless *distinct* pages;
  termination is data-driven (above). Observed portal page sizes are
  ≥14 (fixtures and vclub behavior), so 20 pages still cover ≥280
  rows — beyond any real season's episode count or one episode's file
  count; a show's seasons arrive in a single page in practice. 20
  bounds the pathological case to 20 round trips instead of 50.

### 3. Repository (Repository.kt)

- Replace the `vodSeriesDetail` passthrough with
  `vodSeriesDetailPage(...)` (Dispatchers.Default, like its siblings).
  The client sweep remains for tests and any future bulk caller.

### 4. Progressive drill levels (VodScreen.kt)

- A drill level **renders its first page immediately**; remaining
  pages append in the background through a per-level pager stored on
  the level (accumulator + next page + done flag + the level's kind),
  reusing the screen's existing patterns: serialized repository calls,
  generation/closed guards, adapter submits of list copies. Appends
  only touch the adapter while that level is on top of the drill
  stack; popping Back to an unfinished level resumes its paging.
  A background page failure ends that level's paging silently — the
  rows already shown stay usable (same contract as movie prefetch).
- The entry guard changes from "play job active" to a dedicated
  **first-page-in-flight flag**: taps are ignored only until page 1
  lands (matching today's no-double-drill protection), and rows of a
  rendered level stay clickable while its tail pages append.
  Playback entry points cancel drill paging, as they cancel prefetch
  today.
- Branch decisions (seasons vs episodes vs files vs flat list vs play)
  are made from **page 1's rows** with the existing priority. Per the
  portal's own client (vclub.js), one drill query returns rows of a
  single kind, so page 1 determines the level kind; later pages append
  rows of that kind only.
- File levels keep today's terminal behavior whenever page 1 completes
  the level: exactly one file plays at once, several become a level.
  When more pages may exist, the files render as a level and append
  (the one deliberate consequence of progressive rendering). The
  episode→files step whose first page has **no** file rows keeps
  waiting — bounded by the accumulator's stops, so the repeated-page
  portal now resolves in 2 fetches instead of 50 — then plays the
  episode directly, as today, when no files exist at all.

## Out of scope

- Movie-list paging/prefetch (already progressive), session reuse,
  handshake throttling, 429 handling — untouched.
- Playback paths, create_link shapes, drill state machine semantics
  (vclub.js ground truth) — unchanged.
- Version bump (stays 0.14.1 / versionCode 18). No new dependencies.

## Risks

- App data: none — no storage changes; drill state stays transient.
- Playback: create_link/watch paths untouched; only *when* rows render
  changes.
- API 24: no new APIs; coroutines + RecyclerView patterns already in
  the screen.
- Focus: appending below the viewport must not steal focus — submits
  are whole-list copies like the movie list's, and focus tags are
  unchanged.

## Tests

- Pure-JVM, existing fixture styles:
  - Accumulator unit tests (StalkerVodTest): a repeated page stops the
    sweep with first occurrences kept; unknown total + short last page
    stops; pages append in portal order; reported-total stop; empty
    page stop.
  - Client tests over the in-memory FakePortal (StalkerSessionTest):
    a portal that ignores `p` on detail calls — `vodSeriesDetail`
    returns page 1's rows after exactly 2 list calls;
    `vodSeriesDetailPage` fetches exactly one page; a portal
    fabricating endless distinct full pages stops at the page cap.
  - Suites: StalkerVodTest, StalkerSessionTest, StalkerFetchTest,
    AudioLanguageTest (MockWebServer suites are not a gate on this VM).
- Full app compile on the kotlinc cluster.
- Reviews: @code-reviewer, @security-reviewer (fail blocks merge).
- APK via the manual pipeline + `~/workspace/verify-apk.sh` must print
  APK GATE: PASS (persistent keystore f693872b…, only the app dex
  changes, class-parity deltas explained).
- TV check is Karan's: open a show → seasons/episodes render from the
  first page without the long wait; an episode can be selected and
  plays; Back climbs out level by level.

## Outcome

Shipped 2026-11-28. Plan 39fbc0d; implementation 79de44f + review
fixes b2cb277, dc66517 on feature/vod-detail-paging-fix; merged to
main as a21dd00 and pushed (main + feature branch).

- Reviews: @security-reviewer PASS (no secrets, no new endpoints or
  logging, request volume strictly down). @code-reviewer CHANGES
  REQUESTED on 79de44f (1 blocking MEDIUM: startPlayback ignored the
  new detailBusy guard and could strand a drill mid-load; 3 LOW:
  pump cancelling its own caller job, popLevel not cancelling
  in-flight work, loadFiles loop treating a fetch failure as "no
  files") — all fixed in b2cb277 (startPlayback early-returns on
  detailBusy; appends moved to a dedicated pagerJob; popLevel aborts
  an in-flight deeper load and stops a popped level's appends;
  mid-loop failures surface via showPlayError). Re-review APPROVE,
  plus one cosmetic LOW (stale "Loading…" after a Back-abort at
  depth ≥ 2) fixed in dc66517.
- Tests: full app compile clean on the kotlinc cluster. Pure-JVM
  45/45: StalkerVodTest 27/27 (5 new accumulator tests),
  StalkerSessionTest 11/11 (3 new: repeated page stops the sweep
  after exactly 2 list calls, single-page fetch, endless pages stop
  at the 20-page cap), StalkerFetchTest 4/4, AudioLanguageTest 3/3.
- APK: ~/workspace/777tv-0.14.1-dev.apk rebuilt via the manual
  pipeline (kotlinc → d8 → swap classes3.dex → zipalign → apksigner),
  6,411,944 bytes, SHA-256
  f48191e78207abcf27a6e825ab114890f89595c9e33f5a33af155da0bbe48521.
  `verify-apk.sh`: APK GATE: PASS (signer f693872b…, zipalign OK,
  resources.arsc Stored, manifest xyz.billybishop4.fleet.tv.dev,
  11,907 defined classes). classes.dex/classes2.dex/classes4.dex,
  AndroidManifest.xml and resources.arsc byte-identical to the
  previous build; only classes3.dex changed. App-dex parity 647 →
  654 defined classes: +12 are VodDetailAccumulator,
  VodScreen$DetailPager, the vodSeriesDetailPage coroutine classes
  and the new drill/pump lambdas; −5 are the removed
  Repository.vodSeriesDetail wrapper, the old sweep's inner lambda,
  and the renumbered drill lambdas it superseded.
- TV check is Karan's: open a show → seasons/episodes render from
  the first page without the long wait; an episode can be selected
  and plays; Back climbs out one level at a time.
