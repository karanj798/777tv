# Plan: VOD favorites

Status: APPROVED by Karan 2026-11-28, verbatim: "New feature, we
should allow user to favorite content in VOD and we should have
favorites under the Categories."

## Step 0 — the server-side protocol exists (branch (a) evidence)

`~/workspace/xpcom-compare/mod/zkat-vclub.js` (Ministra 5.6.1 video
club) establishes a **server-side** VOD favorites protocol:

- **Favorite a title** — `set_fav(id)` (lines 1507–1521):
  `stb.load({type: "vod", action: "set_fav", video_id: <id>})`.
  Fire-and-forget: the callback is empty.
- **Unfavorite** — `del_fav(id)` (lines 1523–1537): same shape,
  `action: "del_fav"`.
- **Toggle** — `add_del_fav()` (lines 1493–1505) dispatches on the
  row's own `fav` flag; `add_to_fav`/`del_from_fav` (lines
  1471–1491) set `data_items[cur_row].fav = 1/0` optimistically,
  before the call, and show/hide the row's fav marker.
- **Favorites list** — the sort menu's "Only favorite" entry (line
  1591) sets `load_params.sortby = 'name'` and
  `load_params.fav = true` and reloads: the favorites list is the
  same `type=vod, action=get_ordered_list` call the app already
  browses with, with the `fav` entry on.
- **Row flag** — every list row carries `fav` (the row template's
  block list, line 11, includes `'fav'`); the client renders a fav
  marker from `data_items[i].fav`.

This evidence is why branch (a), server-side favorites, was the
initial call: no local store would be needed and favorites would
match StbEmu/the portal exactly.

## Override — Karan chose the local store (branch (b))

Karan read the plan and overrode the branch decision on
2026-11-28, verbatim: **"I need local store favorites, not server
side."**

Branch (b) is therefore the plan. **No server-side favorites
protocol is implemented or called**: no `set_fav`/`del_fav`, no
`fav=1` list calls, no reliance on the portal's `fav` row flag.
The browse call keeps exactly the shape it already had (including
its pre-existing `"fav" to "0"` parity default); this feature
never uses any fav parameter.

## Goal and user-visible behavior

- The VOD category pane gains a **"Favorites"** entry, first,
  above the portal categories. Selecting it lists this provider's
  locally favorited movies and shows in the same tall-row list +
  album card. Series favorites drill down into seasons/episodes/
  files exactly like browse rows; Back climbs back into the
  favorites list.
- The album card gains a visible, focusable button labeled
  **"Favorite"**, or **"★ Favorited"** when the focused title is
  a favorite. Activating it toggles the title's favorite state in
  the local store. No long-press, no hidden gesture — the user
  base is 50s–60s.
- Favorited titles show a plain **"★ Favorite"** marker in their
  browse/search/favorites row.
- An empty favorites list says so plainly: "No favorites yet —
  titles you mark as Favorite will show here."
- Toggling works from browse, from search results, and from the
  Favorites view itself. In the Favorites view, unfavoriting
  removes the row at once, like Live TV's favorites view;
  re-entering the view shows the store's truth.
- Favorites are per-provider and survive restarts; they live only
  on the device and are never sent to the portal.

## Design decisions

1. **Local store only, mirroring Live TV's favorites.** Live
   keeps channel favorites as a SharedPreferences string set
   (`Store.favorites()`, "channel-favorites"), held on FleetModel
   as state, toggled synchronously, and scrubbed per provider in
   `removeProvider`. VOD favorites follow the same shape, with
   one necessary difference: VOD titles are paged, so an id alone
   cannot render the favorites list — the store keeps a
   **snapshot** of each favorited row.
2. **Snapshot store.** `Store.vodFavorites()` /
   `Store.vodFavorites(value)` persist a JSON array under the
   "vod-favorites" prefs key, mirroring `Store.saved()` /
   `saveTitles` (per-entry decode, malformed rows skipped, list
   capped at 500).
3. **Pure core in Models.kt (org.json only, JVM-testable).**
   `VodFavorite(providerId, movie)` with JSON encode/decode —
   decode returns null for an entry missing providerId, id, name
   or command, so unplayable or corrupt entries are skipped and
   never crash the read. The encode carries every VodMovie field
   the UI, playback and drill-down need (id, name, command,
   poster, year, rating, description, duration, genres, series,
   isSeries, hasFiles — the nullable hasFiles encoded with its
   presence explicit). Pure helpers `toggleVodFavorite(list,
   providerId, movie)` (symmetric: present → removed, absent →
   snapshot appended) and `vodFavoritesFor(list, providerId)`
   hold the logic the model and tests share.
4. **FleetModel owns the state.** `var vodFavorites by
   state(store.vodFavorites())`; `toggleVodFavorite(provider,
   movie)` applies the pure toggle and persists synchronously.
   `removeProvider` also drops that provider's VOD favorites and
   persists, mirroring the channel-favorites scrub.
5. **Favorites is a screen-level pseudo-category.**
   `VodScreen` prepends `VodCategory("favorites", "Favorites")`
   to the loaded categories. The sentinel id never leaves the
   device: selecting it loads **no portal data** — the list is
   built from the store's snapshots for this provider and fed
   through the existing applyPage path as one
   `VodPage(totalItems = size, pageSize = size)`, so rendering,
   drill-down and focus stay shared with browse. An active search
   query filters the snapshots locally by name (case-insensitive
   contains), Live-style. Drill-down calls from the Favorites
   view send `category="*"` — the portal's all-categories value —
   since a snapshot has no home category. Saved state stores the
   sentinel like any category id and restores into the Favorites
   view.
6. **Toggle is synchronous.** FleetModel persists immediately,
   so there is no async job, no optimistic network revert and no
   error banner. After a toggle the screen refreshes the button
   label and the row markers; in the Favorites view it rebuilds
   the list from the store, keeping the selection on the nearest
   remaining row (or the empty state when none remain).
7. **Nothing else moves.** Category switching, search trigger
   rules, drill-down/Back, the Continue Watching exclusion
   (favoriting is not playing; VOD plays still record no
   progress), and the absent Play button are untouched. Live TV
   favorites (a separate channel mechanism) are not touched.
   `Stalker.kt` and `Repository.kt` gain no favorites code at
   all.

## Tests (pure JVM)

Rewritten `VodFavoritesTest` for branch (b):
- VodFavorite JSON round-trip preserves all fields, including
  the series list and each hasFiles state (true, false, absent).
- Toggle symmetry: toggle on adds a snapshot, toggling again
  removes it, a third toggle re-adds it.
- Per-provider isolation: `vodFavoritesFor` returns only that
  provider's movies, and toggling under provider A never affects
  provider B's entries, even with identical movie ids.
- Malformed entries (missing command, missing id, non-object
  rows) are skipped on decode without failing the valid ones.
- Browse-params regression: `vodBrowseParams` output is exactly
  main's map — this feature adds no fav/sortby parameters.

All existing suites stay green (74 baseline + the new tests).

## Out of scope

- Any use of the portal's server-side favorites protocol
  (Step 0 documents it; Karan's override rules it out).
- Favoriting individual episodes/files (favorites exist only on
  top-level titles).
- A favorites section anywhere but the VOD category pane.
- Syncing favorites across devices or with StbEmu — the store
  is local by the user's explicit choice.

## Outcome

Shipped 2026-11-28, merged to main as f73a770 (feature branch
feature/vod-favorites: ef2cd12 plan, 7127e3e implementation).
Implemented exactly as branch (b): local store only, zero changes
to Stalker.kt/Repository.kt (verified byte-identical to main),
snapshots under the "vod-favorites" prefs key, Favorites
pseudo-category first in the VOD pane, visible Favorite /
★ Favorited button on the album card, ★ row markers, local
search filtering inside the Favorites view, drill-down from
favorites with category "*".

Reviews: @code-reviewer APPROVE (minor non-blocking notes: a
theoretical "favorites" sentinel collision with a portal category
id — portal ids are numeric in practice; Store's decode loop is
covered by inspection rather than a direct unit test, since Store
needs an Android Context). @security-reviewer PASS (no secrets,
no new network surface, sentinel never reaches the portal,
malformed entries skipped safely, no new data-at-rest exposure
class).

Tests: full app compiles clean; pure-JVM suites 79/79 (74
baseline + 5 new VodFavoritesTest: JSON round-trip incl. all
hasFiles states, toggle symmetry, per-provider isolation with
identical movie ids, malformed-entry skipping, browse-params
regression pin). MockWebServer suites fail environmentally on
this VM (HttpFailure -1, JVM TCP denied) with counts identical
to pristine main (65 run / 46 failures, A/B verified).

APK: ~/workspace/777tv-0.14.1-dev.apk, 6,420,136 bytes,
SHA-256 47b50367…. verify-apk.sh: APK GATE: PASS (signer
f693872b…, zipalign OK, resources.arsc Stored, manifest
xyz.billybishop4.fleet.tv.dev, 11,915 defined classes).
App-dex parity 659 → 662 defined classes: +VodFavorite,
+VodFavorite$Companion, +1 VodScreen synthetic lambda (the
favorite button) — every delta explained, no class lost. Only
classes3.dex changed; all other entries byte-identical to the
previous build. Same signing key — installs over the top.

TV check is Karan's: in the VOD tab, favorite a movie and a
show from the album card; Favorites sits first under Categories
and lists both; the show drills into seasons/episodes; search
inside Favorites filters by name; unfavoriting in the Favorites
view removes the row at once; a played favorite stays out of
Continue Watching and there is still no Play button.
