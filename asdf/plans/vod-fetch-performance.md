# Plan: VOD category switching is extremely slow — rethink fetching

Status: SHIPPED 2026-11-28 (branch feature/vod-parity-and-fetch; see
Outcome and Amendments below)
Requested by: Karan — switching categories in portal VOD is extremely
slow; "we need to rethink how we fetch vod content."

## Measured root cause (code inspection, 2026-11-28)

One category switch in VodScreen currently costs:

1. `vodGenres` → opens a **fresh session**: handshake + get_profile +
   get_genres_by_category.
2. Then `vodMovies(page 1)` → **another fresh session**: handshake +
   get_profile + get_ordered_list.
3. All sessions are serialized through one Mutex, and handshakes are
   spaced by the 2s MIN_HANDSHAKE_INTERVAL throttle (added to stop
   token-request bombardment) — so a switch can pay the throttle wait
   *twice*, plus 4+ portal round trips, before a single poster renders.
   The grid also waits for genres before it even asks for movies.

Live TV never feels this because the 3-day catalog cache hides it. The
Repository's in-memory VOD caches (categories/genres/pages) only help
*repeat* visits; every first visit per category pays full price.

## Parity bug (reported by Karan 2026-11-28, fix FIRST)

Karan compares against StbEmu (real MAG client) on the same server:
same category shows different content in 777tv. Suspects in our request
shape, ranked:

1. **sortby=name** — vodList forces alphabetical order. The MAG client /
   reference clients use the portal default (sortby=added, newest
   first), so page 1 shows completely different titles → reads as
   "wrong content" even if the underlying set matches.
2. **genre="*"** — VodScreen's "All genres" sends genre=* literally.
   Whether the server treats "*" as all-genres must be verified against
   the open-source server vod class (vod.class.php GetOrderedList)
   before assuming; the MAG client's convention wins.
3. Parser drops rows with a blank cmd — check against server behavior
   whether playable rows can lack cmd at list time.

Fix = make our get_ordered_list request byte-shape match the MAG
client's (params, defaults, all-genre convention), verified from the
server source and public client code, NOT from live probes of Karan's
portal. Fixture tests pin the outgoing param map.

## Fix (three parts, in order of impact)

1. **Reuse the authenticated session.** StalkerClient caches one
   authenticated Session per provider (token held in memory only, never
   on disk) and reuses it across operations instead of handshaking per
   call. On ExpiredPortal: invalidate, re-auth once through the existing
   throttled path (2s delay + 2s minimum handshake spacing still apply
   to *actual* handshakes), retry once. Thread-safety stays with the
   existing operations Mutex. This speeds up every portal call (VOD,
   guide, watch) and removes the throttle wait from browsing entirely —
   the throttle then only bites on genuine re-auth, as intended.
2. **One session, one switch.** A category switch becomes a single
   repository operation that, inside one session, fetches genres and
   page 1 — and VodScreen renders the movie grid as soon as page 1
   lands, filling the genre row in when it arrives (no more blocking
   the grid on genres).
3. **Keep and lean on the caches.** Existing Repository in-memory
   caches stay; with (1) a first visit costs 2 plain portal calls and a
   repeat visit costs 0. No on-disk VOD cache (unchanged from the VOD
   plan); no speculative prefetch of other categories (portal-friendly).

## Out of scope

- Portal-side slowness itself (a slow get_ordered_list stays slow; this
  plan removes OUR overhead: handshakes, profile calls, serialization).
- Changing page size or sort order.
- Series (still blocked on the missing vclub JS evidence).

## Amendments (Karan, 2026-11-28, after approval)

1. **Series unblocked and folded in as the top parity item.** Karan:
   "Movies play fine but not tv shows." The missing evidence arrived
   the same day: the portal's own Video Club module was fetched from
   Karan's portal as a static asset — `~/workspace/xpcom-compare/mod/
   zkat-vclub.js` (Ministra 5.6.1) — and it establishes the whole
   browsing contract (see Outcome). Series rows already present in the
   vod list are in scope, including the drill-down. The `type=series`
   browsing endpoints remain out of scope (still ungrounded).
   UX rule from Karan: after selecting a show, the user picks a season
   OR an episode depending on what the server returns for that show —
   the flow is data-driven, not fixed.
2. **Same-category pagination prefetch is in scope** (per the tasking
   brief, refining Fix §3's "no speculative prefetch" — that clause
   was about *other categories*): after page 1, remaining pages of the
   current category+genre are warmed in the background with bounded
   concurrency, cancelled on any category/genre change. No prefetch
   across categories, none when the portal reports no usable total.
3. **Fix §2's shape changed during review.** The single "bundle"
   operation was built first, but @code-reviewer found it still made
   the grid wait for genres. Session reuse (Fix §1) already guarantees
   one login per switch, so the switch is now two cache-backed
   repository calls over the shared session — genres as a concurrent
   child, page 1 rendered the moment it lands — which is what Fix §2
   actually asked for ("renders the grid as soon as page 1 lands,
   filling the genre row in when it arrives").

## Tests & gates

- Unit tests: session-reuse logic (second operation performs no new
  handshake against a fixture counter), expiry path (one re-auth,
  throttled), switch bundle returns genres + page 1 from one session.
  Where the VM's JVM-TCP denial blocks MockWebServer tests, structure
  the reuse logic so the handshake-count behavior is testable in the
  pure cluster; report honestly what ran.
- @code-reviewer (concurrency focus: cached session under the Mutex,
  invalidation races) + @security-reviewer (token in memory only, never
  logged/persisted; re-auth still throttled, 429 never retried).
- Full compile; manual-pipeline .dev APK per the verification skill
  (class parity, R classes, same keystore f693872b…).
- Karan's TV check: open VOD, switch across several categories —
  first switch per category should feel like two portal calls, repeat
  switches instant; Live TV and playback unaffected.

## Sequencing

Stacks on the in-flight "remove All category" fix (feature branch);
start after that merges.

## Outcome (2026-11-28)

Shipped on feature/vod-parity-and-fetch, stacked on the merged
drop-pseudo-All fix (main 4c642cc). No live calls were made to Karan's
portals at any point; all protocol behavior below is grounded in the
portal's own client JS or the open-source server source.

### Parity evidence and the rule implemented for each item

Ground truth: `~/workspace/xpcom-compare/mod/zkat-vclub.js` (the exact
Video Club module StbEmu runs on Karan's portal, Ministra 5.6.1),
cross-checked against grinco/stalker_portal-1 `server/lib/vod.class.php`.

1. **Default sort.** vclub.js L13-20: one `get_ordered_list` call with
   `load_params {movie_id:0, season_id:0, episode_id:0, category, genre,
   sortby, p, fav, hd, not_ended}`. `_show()` (L278-302) applies the
   sort menu on entry; the menu's first/default entry is
   `vclub_by_addtime` → `sortby='added'` (L1586-1587). Server side,
   `Vod::getMoviesList()` maps `added` to `video.added DESC` and an
   absent sortby to name order — our old forced `sortby=name` made
   page 1 a different set from StbEmu's. **Rule: send `sortby=added`,
   with the full client param shape** (drill ids always present,
   `fav=0, hd=0, not_ended=0`), pinned by fixture
   (`StalkerVodTest.browseParamsPinThePortalClientShape`).
2. **All-genres convention.** Server `Vod::getData()` applies the
   genre filter only when `genre` is set, `!== '*'`, and category is
   not `'*'`; the client's genre list itself starts with
   `{id:'*', title:'*'}`. **Rule: `genre="*"` for All genres is
   correct and stays.** Separately, the genres *call* was wrong:
   vclub.js L230 calls `get_genres_by_category_alias` with `cat_alias`,
   not the id-keyed call we shipped. **Rule: genres are fetched by the
   category's alias** (`VodCategory` now parses `alias` from
   `get_categories`); portals whose categories omit the alias fall back
   to the id-keyed call rather than sending an empty alias.
3. **Blank-cmd rows.** Server `prepareMoviesList()` synthesizes `cmd`
   for every list row (`rtsp_url` when usable, else `/media/<id>.mpg`),
   and the same holds for file rows in drill-downs. **Rule: playable
   rows cannot have a blank cmd from this server; parsers keep
   dropping blank-cmd rows** (list rows, and now `is_file` drill rows
   too). Season/episode drill rows legitimately carry no cmd and are
   kept.
4. **Series (amendment 1).** The list mixes movies and shows; vclub's
   `action()` (L858-902) branches on the row: `is_file` plays;
   `is_movie && has_files == '0'` plays in place — via the flat
   episode picker when `series[]` is non-empty (`check_for_series`,
   L1069-1088, sets `cur_series`); anything else drills by setting
   `movie_id`, then `season_id`, then `episode_id` on the SAME
   `get_ordered_list` call. Drill rows are flagged `is_season`
   (with `season_number`), `is_episode` (with `series_number` and the
   season's `series[]`), `is_file`; a file inherits its episode's
   `cur_series` (`shift_row_callback`, L629-652), and playing calls
   `create_link('vod', cmd, cur_series || 0)` (`get_link`, L1090-1132).
   A drill level returning exactly one file plays it immediately
   (`fill_list`, L851). **Rule: implemented as exactly this state
   machine** — `vodRowFlow` mirrors the branch conditions (explicit
   `has_files` off → play/picker; on or unreported → drill, matching
   the client's loose-equality behavior), `parseVodDetail` reads the
   row flags, the screen walks season → episode → file pickers only
   as far as the server's rows go (flat episode rows skip the season
   step; a lone file auto-plays), and `vodWatch` sends the chosen
   episode as create_link's `series`. Shows are marked SERIES in the
   grid and "Series" in the detail pane. Karan's intentional
   divergence stands: the pseudo-"All" category stays dropped even
   though the client defaults to category `"*"` — his portal cannot
   fetch all.

### Fetch rework, as built

- **Session reuse:** `StalkerClient` caches one authenticated
  `Session` per validated provider in an in-memory `LruMap`
  (capacity 4; eviction invalidates the evicted token). Token lives
  only in `Session`, never on disk or in a log. On `ExpiredPortal`
  the session is removed + invalidated and re-authentication happens
  exactly once through the existing throttled path
  (`REAUTH_DELAY_MS` / `MIN_HANDSHAKE_INTERVAL_MS` still govern actual
  handshakes; `HttpFailure`/429 never retried). The session is cached
  as soon as `authenticate()` succeeds, so a later operation failure
  doesn't discard a still-valid token. All access stays under the
  operations Mutex.
- **Category switch:** progressive two-call switch over the shared
  session (see amendment 3) — one handshake, grid on page 1, genre
  row when ready; genres failure is soft (`genresFailed`, status line
  says so) except expiry/cancellation.
- **Prefetch:** `vodPageCount(totalItems, pageSize)` (null when either
  is unusable → no prefetch, on-demand paging as before); sliding
  window of 8 pages past the highest loaded page, `Semaphore(2)`,
  into the Repository page cache only; cancelled on category/genre
  change, on restore, on close, and the moment the user taps play.
- **Drill-down paging:** each level page is its own session operation
  (mutex released between pages), capped at 50 pages per level.

### Reviews

- @security-reviewer: **PASS** (initial + delta re-review). Token
  in-memory only, never logged/persisted/in exceptions; rejection
  path removes + invalidates before the single throttled re-auth;
  429 never retried; fixtures synthetic; no new permissions or
  endpoints. Its one observation (evicted session's token only
  dereferenced) was fixed with the LruMap eviction hook.
- @code-reviewer: **changes requested → all fixed → delta re-review
  Approve.** The critical find: the drill-down's in-job branches
  called the playJob-guarded entry point and would have silently
  done nothing (single-file auto-play included). Fixed by splitting
  the guarded `playMovie` from the suspend terminal `launchWatch`.
  Also fixed from that review: progressive render (above), prefetch
  cancelled on play, per-page sessions for drill-downs, alias-less
  genre fallback, uniform grid row heights, dialog dismissal on
  close, blank-cmd file rows dropped, and three minor follow-ups
  (stale genresFailed label, restore cancelling prefetch,
  picker-initiated plays cancelling prefetch).

### Tests

- Pure cluster, all executed green on this VM: StalkerVodTest 22/22
  (param-map pin, page-count math incl. unknown total, series/detail
  parsing, flow branches), StalkerFetchTest 4/4 (LruMap incl.
  eviction hook), **StalkerSessionTest 8/8** (new: the real client
  over an in-memory `Http` fake — reuse = 1 handshake across
  categories/genres/list/watch, expiry = exactly one re-auth then
  reuse, persistent rejection = 2 handshakes, 429 handshake never
  retried, cross-provider handshake spacing, alias fallback, drill
  paging in one session, create_link carries the episode), plus
  Protocol 6, Guide 3, AudioLanguage 3, VideoPicture 5.
- MockWebServer suites (StalkerTest incl. new VOD-over-HTTP tests,
  StalkerCacheTest with the rewritten spacing test) compile with the
  new expectations but cannot execute on this VM — JVM direct TCP is
  denied (`HttpFailure: Server returned -1`; pristine main fails
  identically). They still need one green run where JVM TCP is
  allowed. Full main + test compile is clean.

### APK

Manual pipeline .dev build (Gradle cannot run on this VM): kotlinc →
D8 → classes3.dex swapped into the previous .dev APK → zipalign →
apksigner with the persistent debug keystore (cert f693872b…, so it
installs over the top). Verified: package
`xyz.billybishop4.fleet.tv.dev`, versionCode 18 / versionName 0.14.1,
minSdk 24; class parity vs the Gradle reference — 0 real classes
missing (the single delta is the known D8 synthetic-lambda naming
artifact, `StalkerClient$Session$$ExternalSyntheticLambda0`, whose
host moved in an earlier refactor); R classes 151/151, set identical
to the previous build. Size 6,399,656 bytes, SHA-256
2724a6945e2fccf3b8b7225c7b1067a8cb4f819d1e9c30362749514a73a91cea,
written to `~/workspace/777tv-0.14.1-dev.apk`.
**Change label: VOD parity + fetch rework + series playback** —
request shape now matches the portal's own client (sort, genres,
drill-down), sessions are reused, category switches render
progressively with prefetch, and TV shows play through the
season/episode flow. Live TV behavior is unchanged except that its
portal calls also reuse the session.

### TV check for Karan

Open VOD: switch categories (first switch should feel like two quick
portal calls, repeats instant); open a TV show — pick a season (when
offered), then an episode, and confirm it plays; a show with a flat
episode list should offer episodes directly; movies play as before.
