# Plan: VOD browse rework — Ministra-style list + album card, genre filter removed

Status: approved by Karan 2026-11-28 (three directives combined, below);
in progress
Requested by: Karan — "VOD browsing should be very similar to MAG portal
or Ministra"; "instead of rendering image cards we will display list
and a album card"; "Let's remove genre filter selection". Standing
constraint, same day: "our user base is old ppl" (50s–60s users first).

## Ground truth

- Layout/flow model is the Ministra Videoclub as implemented by the
  portal's own client: `~/workspace/xpcom-compare/mod/zkat-vclub.js`
  (state machine movie_id → season_id → episode_id, sortby=added —
  already shipped in the fetch layer) and the template facts in
  `~/workspace/xpcom-compare/FINDINGS.md`: Videoclub is a LIST with
  small covers plus an info panel, not a poster grid. This change is
  layout and flow only — the app's existing visual language (colors,
  chrome, section bar) stays; no Ministra re-skin.
- The list request keeps `genre="*"` — already verified CORRECT against
  the portal server source `Vod::getData()` (see vod-fetch-performance
  outcome). Removing the genre UI does not change what is requested.

## Current state (verified in code, 2026-11-28)

- `VodScreen.kt`: categories pane | browse pane (horizontal genre row +
  4-column `PosterCard` grid) | detail pane (poster, meta, description,
  Play). Category switch fires the genre fetch and page 1 side by side;
  genre state (`selectedGenreId`, `genreAdapter`, `genresFailed`) is
  threaded through paging, prefetch and state save/restore.
- Series drill-down is a chain of `AlertDialog` pickers
  (season → episode → file; flat episode picker for rows carrying an
  inline episode list). Playback resolution itself
  (`Repository.vodSeriesDetail` / `vodWatch`, `vodRowFlow`) is correct
  and stays untouched.
- `Repository.vodGenres` has exactly one caller: `VodScreen`.
  `StalkerClient.vodGenres` is exercised by StalkerTest /
  StalkerSessionTest and stays (protocol capability, not UI plumbing).

## Change

### 1. Genre filter removed (VodScreen + Repository)

- Delete the genre row, `genreAdapter`, `selectGenre`, `genresFailed`,
  `restoredGenreId`, and the `"genre"` save-state key from VodScreen.
  Category select now loads page 1 directly (one fetch per switch
  instead of two). All list/detail requests pass genre `"*"` — the
  existing `vodMovies` / `vodSeriesDetail` signatures keep their
  genreId parameter; the protocol layer is unchanged.
- Delete `Repository.vodGenres` and the `vodGenreCache` field (dead
  after the above; epoch-clear line updated). Keep
  `StalkerClient.vodGenres`.

### 2. List + album card (VodScreen)

- The poster grid becomes a single vertical list (LinearLayoutManager)
  of tall rows (~84dp): small cover thumbnail at left (portrait,
  rounded panel background), title in large text (17sp), one secondary
  line (year · genres, 13sp muted), and a plain "Series" marker for
  shows. Focus treatment is the app's unmissable one — focused row =
  raised background with a white stroke (same StateListDrawable family
  as Live rows / nav buttons). Selection follows focus: focusing a row
  updates the album card, as Live's preview follows focus.
- The existing detail pane becomes the album card: large poster, title,
  meta, description, Play button, error line — same views, same
  behavior, now driven by the focused row. OK on a focused title row
  runs the exact `startPlayback` flow the grid used (PLAY in place,
  flat-episode list, or drill), and the Play button still plays the
  focused item.
- Paging, prefetch (8-page window, 2 in flight), session reuse and the
  page cache are unchanged; the scroll listener moves from the grid's
  GridLayoutManager to the list's LinearLayoutManager.

### 3. In-screen drill-down (replaces the picker dialogs)

- Seasons, episodes, files and flat episode lists render in the SAME
  list pane (rows: large name, kind as plain secondary text —
  "Season" / "Episode" / "File"), with the show's album card staying
  on the right. The repository calls and the play resolution are
  byte-for-byte the current ones: single playable file still plays
  immediately; episode with no files still plays via
  `launchWatch(movie, seriesNumber)`; file rows play
  `movie.copy(id, command)` with the episode number.
- Drill state is a small stack (level + rows + focus position), so
  Back pops one level and restores the previous list and focus; Back
  at the top level leaves the screen as today. Back is intercepted in
  the list's `dispatchKeyEvent` (the LiveScreen/SearchScreen pattern),
  only while a drill level is open.
- Drill state is transient like the dialogs it replaces: it is not
  saved/restored across leaving the screen. Top-level browse state
  (category, loaded pages, selected movie, list scroll) saves and
  restores exactly as before, minus the genre key.

### 4. Breadcrumb

- One line under the section bar, plain text, updated with navigation:
  category title at the top level, then `Category · Show`,
  `Category · Show · Season` while drilling. Muted 13sp, single line.

### 5. Older-user pass (standing constraint)

- Row height and type sized up (above); focus impossible to miss;
  labels are plain words ("Series", "Season", "Episode", "File");
  nothing in the new flow is reachable only by long-press; navigation
  depth is one list + Back.

## Out of scope

- The top section bar mechanics (shipped @0e0947f) — header row is
  untouched except that the breadcrumb sits under it.
- Live TV screen, playback, profiles, Stalker protocol/fetch behavior
  beyond the genre removal, session reuse and prefetch.
- Version bump (stays 0.14.1 / versionCode 18).

## Tests

- Full app compile on the kotlinc cluster.
- Pure-JVM tests: StalkerVodTest, StalkerSessionTest, StalkerFetchTest,
  AudioLanguageTest (MockWebServer suites fail environmentally on this
  VM — JVM direct TCP denied — and are not a gate).
- Reviews: @code-reviewer, @security-reviewer (fail blocks merge).
- Manual-pipeline APK per the verification skill: R-class parity,
  defined-class parity vs the previous build (only the app dex should
  change), persistent keystore f693872b… so `adb install -r` works.
- TV check is Karan's: category switch lands straight in the list
  (no genre row); focus a movie → album card follows; a show with
  seasons drills in-screen to a playing episode; Back climbs out one
  level at a time; Live TV and the section bar unchanged.
