# Plan: Three-section shell (Live TV | VOD | On-Demand) + VOD list/album browse

Status: approved by Karan 2026-11-28 ("Let's converge" — the converged
spec assembled from his directives that day); in progress
Requested by: Karan — "We need Live Tv | VOD | On-Demand"; "VOD
browsing should be very similar to MAG portal or Ministra"; "instead
of rendering image cards we will display list and a album card"; "the
content is showing card based display instead of list based like MAG";
"Let's remove genre filter selection". Standing constraint, same day:
"our user base is old ppl" (50s–60s users first).

## Relationship to earlier plans

- Supersedes `vod-ministra-browse.md` (plan committed @8a2490b, never
  implemented — its build was paused before any code landed). The VOD
  presentation design below is that plan's, with two changes: the
  breadcrumb now sits at the top of the VOD section (there is no
  in-screen section bar anymore), and the shell work in §1 is new.
- Supersedes the user-facing half of `top-section-bar.md` (@0e0947f):
  the in-screen "Live TV"/"VOD" tab pair inside the LiveScreen and
  VodScreen headers is removed (§1c). The shell's chrome tabs in
  MainActivity become the single junction, now with three sections.

## Goal and user-visible behavior

The Browse shell gains a third top-level destination: the chrome tabs
read **Live TV | VOD | On-Demand**. VOD is no longer buried inside a
provider's Channels screen — it is a peer section showing the default
profile's video club (add-a-profile empty state when there is none).
Inside VOD, browsing follows the Ministra Videoclub pattern: a tall-row
list with small covers plus an album card for the focused item, an
in-screen drill-down for shows (seasons → episodes → files in the same
list, Back climbs out), a breadcrumb line, and no genre filter —
picking a category goes straight to its full list.

## Ground truth

- Layout/flow model is the Ministra Videoclub as implemented by the
  portal's own client: `~/workspace/xpcom-compare/mod/zkat-vclub.js`
  (state machine movie_id → season_id → episode_id, sortby=added —
  already shipped in the fetch layer) and the template facts in
  `~/workspace/xpcom-compare/FINDINGS.md`: Videoclub is a LIST with
  small covers plus an info panel, not a poster grid. Layout and flow
  only — the app's existing visual language stays; no Ministra re-skin.
- The list request keeps `genre="*"` — already verified CORRECT against
  the portal server source `Vod::getData()` (see vod-fetch-performance
  outcome). Removing the genre UI does not change what is requested.

## Current state (verified in code, 2026-11-28)

- Shell: `Section { LIVE("Live TV"), SEARCH("On-Demand") }` in
  FleetModel; MainActivity.topBar() renders two chrome tabs calling
  `model.top(section)`. `top(LIVE)` enters the default profile's
  Channels route (or Browse(LIVE) → ProfilesScreen when none).
  `open(Route.Channels|Route.Vod)` forces `section = LIVE`.
  Route.Browse(SEARCH) → SearchScreen; other Browse sections →
  ProfilesScreen. `load()` handles Browse(LIVE) with cancelLoad.
- `preferences.startSection` is a stored string ("On-Demand" /
  "Live TV"), parsed in Preferences and FleetModel:43, chosen in
  SettingsScreen:112.
- VodScreen: categories pane | genre row + 4-column PosterCard grid |
  detail pane; drill-down is a chain of AlertDialog pickers; genre
  state threaded through paging/prefetch/save-restore;
  `Repository.vodGenres` has exactly one caller (VodScreen);
  `StalkerClient.vodGenres` is exercised by tests and stays.
- Headers of LiveScreen and VodScreen carry the sectionTab pair added
  by the top-section-bar build; `Context.sectionTab` (NativeUi.kt) has
  exactly those two call sites.

## Change

### 1. Three-section shell (FleetModel, MainActivity, Preferences, SettingsScreen)

- `Section` gains `VOD("VOD")`.
- FleetModel: `enterVod()` mirrors `enterLive()` — default profile
  null → `Route.Browse(Section.VOD)`; else `Route.Vod(profile)`.
  `init` enters VOD when it is the start section. `top(VOD)` gets the
  same root/no-op treatment as LIVE (root = on Route.Vod, or on
  Browse(VOD) with no profile). `open()` maps Route.Vod →
  `section = VOD` (Route.Channels still maps to LIVE). `load()`:
  Browse(VOD) → cancelLoad, like LIVE.
- MainActivity: a third chrome tab "VOD" between "Live TV" and
  "On-Demand" (same tab builder, `model.top(Section.VOD)`);
  `live/search` selected-state line gains `vod.isSelected =
  model.section == Section.VOD`. Browse(VOD) renders ProfilesScreen —
  the same screen (and add-a-profile empty state) the Live TV section
  uses when no profile is open.
- Start-section preference: "VOD" becomes a third accepted value
  (Preferences parse list, FleetModel initial-section mapping,
  SettingsScreen choice list). The two existing stored values keep
  working unchanged; no data migration.
- 1c. Remove the sectionTab pair from the LiveScreen and VodScreen
  headers, and delete `Context.sectionTab` from NativeUi.kt (dead
  after the above — its only call sites are those two headers).
  Header titles, the LiveScreen Options button and the VodScreen
  status text are untouched.

### 2. Genre filter removed (VodScreen + Repository)

- Delete the genre row, `genreAdapter`, `selectGenre`, `genresFailed`,
  `restoredGenreId`, and the `"genre"` save-state key from VodScreen.
  Category select now loads page 1 directly (one fetch per switch
  instead of two). All list/detail requests pass genre `"*"` — the
  existing `vodMovies` / `vodSeriesDetail` signatures keep their
  genreId parameter; the protocol layer is unchanged.
- Delete `Repository.vodGenres` and the `vodGenreCache` field (dead
  after the above; epoch-clear line updated). Keep
  `StalkerClient.vodGenres`.

### 3. List + album card (VodScreen)

- The poster grid becomes a single vertical list
  (LinearLayoutManager) of tall rows (~84dp): small cover thumbnail at
  left (portrait, rounded panel background), title in large text
  (17sp), one secondary line (year · genres, 13sp muted), and a plain
  "Series" marker for shows. Focus treatment is the app's unmissable
  one — focused row = raised background with a white stroke (same
  StateListDrawable family as Live rows / nav buttons). Selection
  follows focus: focusing a row updates the album card, as Live's
  preview follows focus.
- The existing detail pane becomes the album card: large poster,
  title, meta, description, Play button, error line — same views, same
  behavior, now driven by the focused row. OK on a focused title row
  runs the exact `startPlayback` flow the grid used (PLAY in place,
  flat-episode list, or drill), and the Play button still plays the
  focused item.
- Paging, prefetch (8-page window, 2 in flight), session reuse and
  the page cache are unchanged; the scroll listener moves from the
  grid's GridLayoutManager to the list's LinearLayoutManager.

### 4. In-screen drill-down (replaces the picker dialogs)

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
  the list's `dispatchKeyEvent` (the LiveScreen/SearchScreen
  pattern), only while a drill level is open.
- Drill state is transient like the dialogs it replaces: it is not
  saved/restored across leaving the screen. Top-level browse state
  (category, loaded pages, selected movie, list scroll) saves and
  restores exactly as before, minus the genre key.

### 5. Breadcrumb

- One line at the top of the VOD section, plain text, updated with
  navigation: category title at the top level, then
  `Category · Show`, `Category · Show · Season` while drilling.
  Muted 13sp, single line.

### 6. Older-user pass (standing constraint)

- Row height and type sized up (above); focus impossible to miss;
  labels are plain words ("Series", "Season", "Episode", "File");
  nothing in the new flow is reachable only by long-press; navigation
  depth is one list + Back. The three shell tabs are large, labeled
  targets in the existing chrome.

## Out of scope

- On-Demand (Stremio) shelves stay card-based; Detail/Sources/Player
  untouched.
- Live Channels screen layout beyond removing the section tabs.
- Stalker protocol/fetch behavior beyond the genre removal; session
  reuse and prefetch untouched.
- Version bump (stays 0.14.1 / versionCode 18). No new dependencies.

## Risks

- App data: none — no storage schema changes; the start-section
  preference only gains an accepted value. Saved VOD screen state
  loses its "genre" key (ignored on restore, not a migration).
- Playback: playback resolution paths are reused unchanged; the
  drill-down re-skins only how rows are picked.
- API 24: no new APIs; RecyclerView/LinearLayoutManager only.
- Focus: shell tab focus order gains one stop; VOD list focus and
  Back interception follow the established LiveScreen pattern.

## Tests

- Full app compile on the kotlinc cluster.
- Pure-JVM tests: StalkerVodTest, StalkerSessionTest, StalkerFetchTest,
  AudioLanguageTest (MockWebServer suites fail environmentally on this
  VM — JVM direct TCP denied — and are not a gate).
- Reviews: @code-reviewer, @security-reviewer (fail blocks merge).
- Manual-pipeline APK per the verification skill: R-class parity,
  defined-class parity vs the previous build (only the app dex should
  change), persistent keystore f693872b… so `adb install -r` works.
- TV check is Karan's: shell shows Live TV | VOD | On-Demand; VOD tab
  opens the default profile's video club (profiles/empty state when
  none); category switch lands straight in the list (no genre row);
  focus a movie → album card follows; a show with seasons drills
  in-screen to a playing episode; Back climbs out one level at a time;
  Live TV and On-Demand unchanged.

## Outcome

Shipped 2026-11-28. Implementation 19e3622 + review fixes 1626e8e on
feature/three-section-shell-vod-list; merged to main as bd454d9 and
pushed (main + feature branch).

- Reviews: @security-reviewer PASS (no secrets, permissions, or new
  network surface; genre fetch deleted). @code-reviewer CHANGES
  REQUESTED on 19e3622 (3 MEDIUM: Play re-entry during drill pushing
  duplicate levels; Back ACTION_UP leak after the final pop;
  popLevel missing focus fallback + detail-row focus tags missing
  seriesNumber) — all fixed in 1626e8e; re-review APPROVE.
- Deviation from §4, recorded per the re-review: Back interception
  sits on the VodScreen ROOT view's dispatchKeyEvent, not only the
  list's, so Back climbs out of a drill level when focus is on the
  category pane or the album card/Play button too. Strictly wider
  coverage, same one-level-at-a-time behavior.
- Tests: full app compile clean (265 app classes). Pure-JVM:
  StalkerVodTest 22/22, StalkerSessionTest 8/8, StalkerFetchTest 4/4,
  AudioLanguageTest 3/3 (37/37). MockWebServer suites were run with
  the local-socket classpath and are included in the 37; no
  environmental failures gated the merge.
- APK: ~/workspace/777tv-0.14.1-dev.apk rebuilt via the manual
  pipeline (kotlinc → d8 → swap classes3.dex → zipalign → apksigner),
  6,103,088 bytes, SHA-256
  acad70cc4bf3000daff90dada94d3056adca30cdcff121fd96142fd16cf62359.
  Verified per the manual-APK skill: signer cert f693872b… (persistent
  debug keystore, `adb install -r` works); classes.dex, classes2.dex,
  classes4.dex, AndroidManifest.xml and resources.arsc byte-identical
  to the previous build; only classes3.dex changed. Defined classes
  11,900 vs 11,904 — the 14 missing are exactly the deleted genre
  plumbing (Repository$vodGenres*, the selectCategory genre block),
  the deleted sectionTab lambda, and renumbered D8 synthetics in the
  two edited screens; 10 added are the new VodRow/VodListRow/
  DrillLevel classes. R$ inner classes 109 in both builds;
  androidx/startup/R$string present.
- TV check is Karan's (see Tests).
