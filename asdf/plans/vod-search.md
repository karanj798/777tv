# Plan: VOD search (Live-style)

Status: APPROVED by Karan 2026-11-28, verbatim: "Add search
functionality like we have on Live TV page."

## Ground truth (portal's own client, read before design)

`~/workspace/xpcom-compare/mod/zkat-vclub.js` (Ministra 5.6.1 video
club) establishes a server-side search on the same call the app
already browses with:

- `video_search()` (lines 493–509) sets `load_params.search` to the
  input text and calls `load_data()`. `load_params` is the single
  parameter map for `type=vod, action=get_ordered_list` (initial
  map lines 13–19: movie_id/season_id/episode_id zeroed; category,
  genre, sortby, p added as the user browses). A search request is
  therefore the browse request plus `search=<query>`.
- Trigger rule (line 499): search runs only when
  `query.length >= 3 || query.length == 0`. It fires live on input;
  the empty string is the clear — it sets `search=''` and reloads
  the plain browse list.
- Scoping: `video_search` never touches `category`, `genre` or
  `sortby`, so search runs **inside the current category** (and the
  current sort), not across the whole catalog.
- Paging: identical to browse — `p` is a load_param and the list
  restarts at page 1 for a new query.
- Drill-down: selecting a row pushes a history level holding a clone
  of `load_params` (search rides along, but the call is then scoped
  by movie_id/season_id/episode_id and the header path clears the
  search crumb for display, line 885). Back restores the saved
  level's params and reloads — the user lands back on the search
  results.
- Exit: emptying the input (or the layer hiding / sidebar switch,
  which reset the box) returns to the current category's browse.

The query-performance audit (asdf/plans/query-performance-audit.md,
§3) noted the same gap: the portal VOD has a search, the app has
none.

## Goal and user-visible behavior

The VOD tab gains a search field at the top of the browse pane,
built and behaved like the Live TV screen's "Search channels"
field: a text input with a Clear button beside it that appears
while a query is present. Typing at least 3 characters searches the
current category on the portal; results replace the browse list in
the same list + album-card presentation, page in as the user
scrolls, and drill into seasons/episodes/files exactly like
browse results. Clearing the field returns to the category's
browse list. Plain label "Search", hint "Search movies and shows";
large type and the same unmissable focus treatment as Live
(user base is 50s–60s; no hidden gestures).

## Design decisions (each grounded above)

1. **Same request, one added parameter.** `vodBrowseParams` gains
   `search: String = ""` and includes the `search` key **only when
   the query is non-blank**. Until a search runs, the portal client
   sends no `search` key at all, and today's browse requests stay
   byte-identical — zero regression surface on the hot path.
2. **Current-category scope.** Search sends the selected category's
   id, genre `"*"` (the app has no genre filter; `"*"` is the
   client's no-filter wildcard), sortby `added` — the browse values
   — plus the query. Switching category with a query active re-runs
   the same search in the new category (in the portal, category is
   just another load_param; nothing clears the search).
3. **Portal trigger rule, network-appropriate timing.** Live's
   search is in-memory and debounces 150 ms; VOD search is a
   network call, so the field debounces 400 ms, fires at ≥3 chars,
   ignores 1–2 chars (no request — the portal's rule), and treats
   empty as exit-search.
4. **Results are the top level.** Search results load through the
   same paging state (`movies`/`byKey`/`page`/`total`/`pageSize`),
   scroll-append, and prefetch window as browse; first page renders
   as soon as it lands. Drill-down and Back need no new machinery:
   Back from a level already restores the top-level rows, which in
   search mode are the results.
5. **Drill calls unchanged.** No `search` key is added to
   movie_id-scoped drill requests: the evidence shows the parameter
   is inert there (the call is scoped by the drill ids; the portal
   even clears the search crumb from the header at that point), and
   today's drill requests work. This keeps the drill path
   byte-identical too.
6. **Breadcrumb shows the search.** While searching at the top
   level, the breadcrumb reads `Category · "query"` — the portal's
   header path shows the quoted search item the same way. Drill
   crumbs are unchanged (the portal clears the search crumb on
   drill).
7. **State restore.** The query joins VodScreen's saved state
   (category, pages, selection, scroll). Returning from the player
   re-runs the search's loaded pages through the existing restore
   flow; the repository page cache serves already-fetched pages
   without new portal calls.
8. **Search is a top-level control** (added at code review,
   2026-11-28). While a drill level is open, the field is frozen on
   the active query and leaves the focus chain; entering a level
   discards pending (not-yet-fired) typing. A category switch first
   syncs the query from the field — a typed ≥3-char query becomes
   the search, an emptied field ends it, partial 1–2 characters
   reset to the active query — and cancels any pending debounce, so
   a switch always makes exactly one fetch with the query the user
   sees, and field, breadcrumb and results cannot diverge.
9. **Focus knows the field** (added at code review). With a search
   showing no results, `focusTarget()` returns the search field —
   Live's behavior for the same state — and `restoreFocus()` handles
   the field's and Clear's focus tags.

## Changes

- `Stalker.kt`
  - `vodBrowseParams(...)`: add `search: String = ""` parameter;
    append `"search" to search` when non-blank. KDoc updated to
    name the evidence.
  - `Session.vodListPage(categoryId, genreId, page, search)` and
    `StalkerClient.vodList(provider, categoryId, genreId, page,
    search = "")` pass it through. No other call changes.
- `Repository.kt`
  - `vodMovies(p, categoryId, genreId, page, search = "")`: passes
    search to the client; the in-memory page-cache key gains a
    search segment only when non-blank, so browse keys are
    unchanged. The query is an in-memory map key only — never
    logged, persisted, or written to disk (VOD pages are already
    session-memory-only).
- `VodScreen.kt`
  - Browse pane gains Live's search construction: `a.field("Search",
    "")` with its label/help children hidden the way LiveScreen
    hides them, the EditText retagged from `field.findTag`, hint
    "Search movies and shows", 13sp, 38dp tall; a quiet "Clear"
    action beside it, visible only while the query is non-blank,
    which empties the field and keeps focus in it (Live's
    `clearQuery` behavior).
  - `searchQuery` state + debounce job; `onSearchChanged` applies
    the trigger rule: ≥3 chars (or a changed ≥3 query) starts a
    search load of page 1; empty exits to the category browse;
    1–2 chars leaves the current list untouched.
  - The page-loading path (`selectCategory`, `loadPage`,
    `loadFirstPage`, `restorePages`, `armPrefetch`) passes the
    active query to `vodMovies`. Category switches re-run the
    active search per decision 2.
  - Status line in search mode: `"N of M results"` / `"N results"`,
    keeping browse's count pattern. Empty results state:
    `No results for "query"` / "Try another search or clear it."
    (mirrors Live's "No channels found" copy pattern).
  - `updateBreadcrumb` adds the quoted query segment at the top
    level while searching.
  - `saveState`/`restoreState` carry the query; restore replays
    the search's pages like browse pages.
- Tests: new `VodSearchTest` (below). No changes to Live search,
  On-Demand search, Continue Watching rules (VOD plays still record
  no progress), or the removed Play button (not reintroduced).

## Risks

- App data: none — no store changes; the query lives in screen
  state and the existing saved-state bundle.
- Playback: untouched; plays from results go through the same
  `startPlayback`/`vodWatch` path, so the Continue Watching
  exclusion for VOD plays applies unchanged.
- Request volume: one `get_ordered_list` per search page — the
  same cost as browse paging, through the existing session,
  operations mutex, and throttling. Debounce + the ≥3 rule keep
  typing from multiplying requests; 429 handling unchanged.
- API 24: no new APIs; the field/EditText machinery is Live's.

## Tests

Pure-JVM, existing fixture style (synthetic fixtures; no portal
contacted):

- `vodBrowseParams` with a query returns the exact browse map plus
  `search=<query>` (position/values pinned); with a blank query the
  map is identical to today's browse map (no `search` key); with a
  movie id set (drill shape) and no query, still no `search` key.
- FakePortal request-counting (QueryOptimizationTest style):
  `Repository.vodMovies(..., search = "heat")` issues exactly one
  `get_ordered_list` whose decoded params are the browse params
  plus `search=heat`; page 2 carries the same query; the same
  query+page again is served from the page cache (no second
  fetch); a different query fetches anew.
- Search paging data: a search-shaped response's `total_items` /
  `max_page_items` parse into the same `VodPage` fields the
  screen's stop conditions use (shared `parseVodPage` — pinned so
  search results terminate paging exactly like browse).
- All existing suites stay green: StalkerVodTest,
  StalkerSessionTest, StalkerFetchTest, AudioLanguageTest,
  GuideTest, QueryOptimizationTest, ProgressRecordingTest,
  ProtocolTest, VideoPictureTest. (MockWebServer suites are
  environmentally blocked on this VM — JVM direct TCP denied —
  with failure counts identical to pristine main; not a
  regression.)

## Manual check (TV, after install)

- In the VOD tab, type 3+ letters of a title in the current
  category: results appear in the list, the album card follows
  focus, the breadcrumb shows the quoted query.
- Scroll: more results page in. Open a series result: seasons →
  episodes drill works; Back returns to the results, Back again
  (after clearing) or Clear returns to the category browse.
- Switch category mid-search: the same query runs in the new
  category. Clear empties the field and restores the browse list.
- A query with no matches shows "No results" with the clear hint.
- Play a result partway: it does not appear in Continue Watching
  (standing rule), and there is still no Play button.

## Outcome

Shipped 2026-11-28. Implementation `30aaec3` on
`feature/vod-search`, code-review fixes `488f402`, re-review fixes
`2c646bb`, merged to main as `9ce5337` and pushed (main + feature
branch).

- **Mechanism, as evidenced:** `vodBrowseParams` appends the
  client's `search` entry only while a query is active, so browse
  and drill requests are byte-identical to before;
  `Repository.vodMovies` threads the query with a per-query
  in-memory page-cache segment (never logged or persisted);
  VodScreen's field is Live's construction (hint "Search movies and
  shows", Clear beside it), the portal trigger rule applies
  (≥3 chars, 400 ms network debounce, empty exits to browse), and
  results share the browse paging state — same list, album card,
  drill-down, Back and prefetch. Category switches re-run the
  active search; the breadcrumb shows `Category · "query"` at the
  top level; the query is saved and restored with the browse state.
- **Reviews:** @security-reviewer PASS (fixtures synthetic; the
  query flows only to the provider's own portal, the in-memory
  cache key, and the plan-approved saved-state bundle; no new
  permissions or persistence). @code-reviewer took three rounds:
  round 1 requested drill gating instead of drill destruction,
  category-switch query sync (one fetch, no divergence), and
  field-aware focus; round 2 closed those and found the
  pre-category generation race, the drill-load debounce race, and
  focus-order breadth; the final verification APPROVED all fixes
  (decisions 8–9 record the adopted behaviors).
- **Tests:** full app compiles clean on the kotlinc cluster.
  Pure-JVM 74/74: VodSearchTest 5/5 (new — exact browse/search
  param maps with key order pinned, drill params carry no search
  entry, FakePortal request counting for end-to-end search paging
  and per-query caching, parseVodPage totals), StalkerVodTest
  27/27, StalkerSessionTest 11/11, StalkerFetchTest 4/4,
  AudioLanguageTest 3/3, GuideTest 3/3, QueryOptimizationTest 6/6,
  ProgressRecordingTest 4/4, ProtocolTest 6/6, VideoPictureTest
  5/5. The MockWebServer suites fail with counts identical to
  pristine main on this VM (environmental — JVM direct TCP
  denied), not a regression.

APK: ~/workspace/777tv-0.14.1-dev.apk rebuilt via the manual
pipeline (kotlinc → d8 → swap classes3.dex → zipalign →
apksigner), 6,416,040 bytes, SHA-256
559fb219208fcbc7f5d21d69a83144df07970d75c51edc08c7eb4f55a39f8fef.
`verify-apk.sh`: APK GATE: PASS (signer f693872b…, zipalign OK,
resources.arsc Stored, manifest xyz.billybishop4.fleet.tv.dev,
11,912 defined classes). App-dex parity 656 → 659 defined
classes: +2 synthetic lambdas and the new `onSearchText` debounce
coroutine; the one "missing" class is the selectCategory
coroutine renumbered 2 → 3 by the insertion — every delta
explained, no class lost. Only classes3.dex changed; all other
entries byte-identical to the previous build.

TV check is Karan's: in the VOD tab, search a title in the current
category (3+ letters) — results in the list, album card follows
focus, breadcrumb quotes the query; a series result drills and
Back returns to the results; Clear restores the browse list; a
no-match query shows "No results"; a part-played result stays out
of Continue Watching and there is still no Play button.
