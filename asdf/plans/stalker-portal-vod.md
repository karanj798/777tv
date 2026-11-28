# Plan: Stalker portal VOD (movies + series) in 777tv

Status: approved by Karan 2026-11-28 (scope amended by Karan the same day:
"Add series and movies" — both modules in this plan). Implemented
2026-11-28 on feature/stalker-portal-vod: movies shipped; series blocked
on missing client evidence (see Outcome).
Requested by: Karan — the Stalker portal's own VOD library (the movies and
series the provider serves via Ministra's video club), browsable and
playable in the app. Today the app does Live TV from the portal and VOD
only via Stremio add-ons. This reopens the portal-VOD item Karan parked
on 2026-11-21.

## What the portal offers (Stalker/Ministra API, type=vod)

All through the existing authenticated Session.call(type, action, args):
- `get_categories` — VOD categories.
- `get_genres_by_category` (cat_id) — genres inside a category.
- `get_ordered_list` (category, genre, sortby, p) — paged movie rows:
  name, cmd (play command), screenshot_uri (poster), year, rating,
  description, genres, director, actors, age, time (duration).
- `create_link` (cmd) — resolves the playable stream URL, same pattern as
  live `itv/create_link` already in use.

Series use the parallel module (type=series):
- `get_categories` / `get_genres_by_category` — same shape as vod.
- `get_ordered_list` — series rows; each carries its season/episode map.
- Episode playback resolves through `create_link` with the episode's cmd.
  The exact series cmd format must be taken from the portal client JS
  already on disk (~/workspace/xpcom-compare/, fetched 2026-11-21) — NOT
  from live probes of Karan's providers.

## Design

1. **StalkerClient** — new Session calls mirroring the live catalog code:
   `vodCategories(provider)`, `vodList(provider, category, genre, page)`
   returning a new `VodMovie` model (id, name, cmd, poster, year, rating,
   description, duration), `vodWatch(provider, movie)` → create_link →
   existing `Watch` (live=false). Same throttled re-auth/token handling as
   live; no new auth surface.
2. **Repository** — thin pass-throughs like channels()/liveWatch(); in-memory
   page cache keyed by provider+category+genre+page (session-lifetime only;
   NO on-disk VOD cache in v1 — the 3-day catalog cache stays Live-only).
3. **UI** — new "VOD" entry on the Live TV screen for the selected provider
   (next to the categories column flow): opens a VOD screen with a
   Movies / Series switch, then category → genre → poster grid (reuse the
   existing poster/browse components and focus patterns from On-Demand
   where practical), paging via "load more" when a page returns full
   (portal page size). A movie's detail/play action hands the Watch to
   the existing NativePlayback (VodControls, resume, English-audio
   default all come for free). A series opens a season → episode list;
   picking an episode plays it through the same player, with resume keyed
   per episode via the existing Watch/episode plumbing.
   DPAD behavior consistent with the rest of the app.
4. **Errors/empties** — provider with no VOD (empty categories) shows a
   plain "No VOD on this provider" state; create_link failures surface the
   same user-facing error style as live playback.

## Out of scope (v1)

- Portal favorites for VOD/series, VOD search, watched/resume sync with
  the portal (local Watch history/resume via existing models only, if
  free).
- Catch-up/archive. On-disk VOD caching.

## Tests & gates

- Pure-JVM unit tests with synthetic fixtures for vod and series row
  parsing (get_ordered_list JSON → VodMovie / series season-episode map),
  including missing poster/description fields and an empty page. No live
  portal calls in tests, no real credentials (standing boundary: never
  probe Karan's providers' live auth endpoints; verification is his TV
  against his own login).
- @code-reviewer + @security-reviewer passes (security focus: cmd strings
  from the server go only to create_link as data; stream URLs never logged).
- Full app compile; manual-pipeline .dev APK per the verification skill
  (class parity vs Gradle ground truth, R classes, same persistent
  keystore f693872b…); package xyz.billybishop4.fleet.tv.dev, version
  unchanged (feature change, not a release).
- TV check is Karan's: open VOD on his provider, browse a category, play a
  movie, confirm it starts (and on the English track); open a series,
  pick an episode from a later season, confirm it plays the right one.

## Outcome (2026-11-28)

**Movies: shipped.** StalkerClient gained vodCategories / vodGenres /
vodList / vodWatch over the existing authenticated session (type=vod:
get_categories, get_genres_by_category, get_ordered_list paged,
create_link with the same argument shape and loopback-guarded URL
extraction as live playback — the extraction was factored into a shared
top-level `playableUrl`, behavior-identical for live). Repository adds
session-lifetime in-memory caches keyed by provider hash (never disk).
UI: a "VOD" button on the Live TV screen opens Route.Vod → VodScreen
(categories → genres → poster grid with scroll paging → detail pane →
Play through the existing player; browse state and focus are saved and
restored across the player round-trip). Empty-portal and empty-category
states included. Watch titles are provider-scoped so resume/history
cannot collide across portals reusing numeric movie ids.

**Series: BLOCKED, not guessed.** The portal client JS on disk
(~/workspace/xpcom-compare) proves episode *playback* — player.js sends
create_link with type=vod, cmd = the item's cmd, series = the episode
number taken from the item's flat `series` array, and steps episodes
within that array — but the video-club browsing module JS was never
captured (portal modules load on demand; only the bootstrap files plus
tv.js/main_menu.js are on disk). Nothing on disk establishes how series
are browsed (a type=series list vs series rows inside type=vod) or how
seasons are enumerated: player.js treats `series` as one season's flat
episode array and carries `cur_season` as separate display state, which
implies the missing module transforms the list response before playback.
Shipping series browsing would mean inventing that contract. To unblock:
capture the portal's vclub module JS (the files load.php serves for the
video club module) or a recorded get_ordered_list response for series
from a real portal session driven by Karan, then implement browsing
against that evidence; playback can then reuse the proven create_link
shape.

Reviews: @security-reviewer pass (no blocking findings; one pre-existing
observation — poster URLs, like channel logos before them, may point
off-origin and are fetched without credentials). @code-reviewer approve
with fixes — all applied: provider-hash cache keys, VodScreen
save/restore of browse state + restoreFocus, unknown-total paging
fallback (total_items absent/0 → -1, full-page rule), browse-job
cancellation on reassignment, playableUrl extracted + fixture tests,
genre-load failure surfaced in the status line, provider-scoped title
ids. Tests: StalkerVodTest 12/12; existing pure cluster at baseline
(AudioLanguage 3/3, Guide 3/3, VideoPicture 5/5, Protocol 6/6,
Robustness 9/12 with the 3 known environmental MockWebServer failures).
APK: manual pipeline, classes3.dex swapped into the previous .dev build
(manifest/resources/library dexes byte-identical), class parity vs the
Gradle ground truth 11,812 → 11,869 defined with the only "missing"
entry a D8 synthetic lambda whose host moved with the rows() refactor
(Session → StalkerKt), R classes 151/151, same persistent keystore.

## Amendment (2026-11-28): "All" category removed

Karan reported the VOD categories list shows an "All" category and
selecting it tries to fetch the portal's whole catalog, which fails.
The portal's get_categories response itself carries the pseudo row —
VodScreen never synthesized one for categories — and parseVodCategories
passed it through. Fix on feature/vod-remove-all-category:
parseVodCategories gains a dropPseudoAll flag (passed only by
vodCategories) and drops rows whose id is "*"/"0" or whose title,
trimmed and case-insensitive, equals "all" (isVodPseudoAllCategory);
real categories merely containing "all" ("All Movies", "Smallville")
are kept. Genres deliberately unchanged: VodScreen synthesizes its own
scoped "All genres" entry (id "*") at the UI layer and strips fetched
"*" rows — that pseudo-entry fetches within one category, not the whole
catalog, so it does not have the problem; portal genre rows still parse
exactly as before. Tests: StalkerVodTest 14/14 (two new: pseudo-All rows
dropped for categories, genre parse untouched); rest of the pure cluster
at baseline. Manual TV check for Karan: open VOD — the categories list
should start with a real category, no "All".
