# Plan: VOD favorites

Status: APPROVED by Karan 2026-11-28, verbatim: "New feature, we
should allow user to favorite content in VOD and we should have
favorites under the Categories."

## Ground truth (portal's own client, read before design)

`~/workspace/xpcom-compare/mod/zkat-vclub.js` (Ministra 5.6.1 video
club) establishes a **server-side** VOD favorites protocol — branch
(a). No local store is needed and none is built: favorites live on
the portal account, so they match StbEmu/the portal exactly.

- **Favorite a title** — `set_fav(id)` (lines 1507–1521):
  `stb.load({type: "vod", action: "set_fav", video_id: <id>})`.
  Fire-and-forget: the callback is empty.
- **Unfavorite** — `del_fav(id)` (lines 1523–1537): same shape,
  `action: "del_fav"`.
- **Toggle** — `add_del_fav()` (lines 1493–1505) dispatches on the
  row's own `fav` flag; `add_to_fav`/`del_from_fav` (lines
  1471–1491) set `data_items[cur_row].fav = 1/0` **optimistically,
  before** the call, and show/hide the row's fav marker.
- **Favorites list** — the sort menu's "Only favorite" entry (line
  1591) sets `load_params.sortby = 'name'` and
  `load_params.fav = true` and reloads: the favorites list is the
  same `type=vod, action=get_ordered_list` call the app already
  browses with, with the `fav` entry on. It never touches
  `category`/`genre`, so they keep their current values.
- **Row flag** — every list row carries `fav` (the row template's
  block list, line 11, includes `'fav'`); the client renders a fav
  marker from `data_items[i].fav`.
- **Default view's category** — `_show()` (lines 279–287) falls
  back to `{"id": "*", "alias": "*"}` when no category is chosen:
  `*` is the portal's own all-categories value, the same wildcard
  the app already sends for genre.

Encoding: the app already sends `"fav" to "0"` on every browse
call (shipped, TV-verified against Karan's portal), so the
favorites list sends `fav=1` in the same string form — the form
the itv side of the same client family uses (`'fav': 1` in
`load_fav_channels`). No new parameter is invented anywhere in
this plan.

## Goal and user-visible behavior

- The VOD category pane gains a **"Favorites"** entry, first,
  above the portal categories. Selecting it lists the account's
  favorited movies and shows in the same tall-row list + album
  card, paging like browse. Series favorites drill down into
  seasons/episodes/files exactly like browse rows; Back climbs
  back into the favorites list.
- The album card gains a visible, focusable button labeled
  **"Favorite"**, or **"★ Favorited"** when the focused title is
  already a favorite. Activating it toggles the title's favorite
  state on the portal. No long-press, no hidden gesture — the
  user base is 50s–60s.
- Favorited titles show a plain **"★ Favorite"** marker in their
  browse/search/favorites row (the portal's own fav row marker,
  in words).
- An empty favorites list says so plainly: "No favorites yet —
  titles you mark as Favorite will show here."
- Toggling works from browse, from search results, and from the
  Favorites view itself. In the Favorites view the row stays
  visible after unfavoriting (the portal client behaves the same
  way — the marker clears, the row remains until the list is
  reloaded); re-entering the view shows the portal's truth.

## Design decisions (each grounded above)

1. **Server-side only.** `StalkerClient.vodSetFavorite(provider,
   movie, favorite)` issues exactly one session call —
   `type=vod, action=set_fav|del_fav, video_id=<movie.id>` —
   parameters copied from `set_fav`/`del_fav` above. Nothing is
   persisted locally; favorites are the portal account's, shared
   with StbEmu, inherently per-provider.
2. **Favorites list = the browse call with fav on.**
   `vodBrowseParams` gains `fav: Boolean = false` and
   `sortby: String = "added"`; defaults reproduce today's map
   byte-for-byte (same keys, same order, `fav` still `"0"`), so
   browse, search and drill requests are unchanged. A favorites
   request passes `fav=1`, `sortby="name"` (the portal's
   Only-favorite view), `category="*"`, `genre="*"` (the portal
   keeps its current category/genre values under fav; for a
   standalone Favorites entry the all-categories wildcard is the
   portal's own default-view value). Search inside Favorites
   composes the same way the client's load_params do: the
   `search` entry rides along with `fav=1`.
3. **Row flag parsed.** `parseVodPage` reads each row's `fav`
   through the existing `vodFlag` (1/"1"/true), into a new
   `VodMovie.fav: Boolean = false`. Drill-down rows are
   unaffected — favorites are a top-level-title concept, exactly
   as in the client (its fav actions exist only on list rows).
4. **Optimistic toggle, honest failure.** Like the client, the
   screen flips the title's local `fav` state (list copy,
   selection, button label, row marker) immediately, then issues
   the call. On failure it flips back and shows "Couldn't update
   favorites. Try again." in the detail pane's error line. The
   repository clears its session VOD page cache on every toggle,
   so no cached page can resurrect a stale flag or a stale
   favorites list.
5. **Favorites is a screen-level pseudo-category.**
   `VodScreen` prepends `VodCategory("favorites", "Favorites")`
   to the loaded categories. The sentinel id never reaches the
   portal: list fetches for it go through the favorites variant
   (decision 2), and drill-down calls from the Favorites view
   send `category="*"` — the value the portal client's own
   drill-down carries from its default view. Saved state stores
   the sentinel like any category id and restores into the
   Favorites view.
6. **Nothing else moves.** Category switching, search trigger
   rules, drill-down/Back, the Continue Watching exclusion
   (favoriting is not playing; VOD plays still record no
   progress), and the absent Play button are untouched. Live TV
   favorites (a separate itv mechanism) are not touched.

## Tests (pure JVM, existing FakePortal fixture style)

New `VodFavoritesTest`:
- `vodBrowseParams(fav = true, sortby = "name")` is the exact
  pinned map — keys in order, `fav="1"`, `sortby="name"`, no
  `search` key; the default map stays byte-identical (already
  pinned by VodSearchTest).
- End to end over a fake portal: `vodList(favorites = true)`
  issues `get_ordered_list` with `fav=1`, `category=*`,
  `genre=*`, `sortby=name`; returned rows parse their `fav`
  flag (1, "1", true → true; 0, absent → false).
- `vodSetFavorite(true/false)` issues exactly
  `{type: vod, action: set_fav|del_fav, video_id: <id>}` and
  nothing else.
- Repository: a favorites page and a browse page cache under
  different keys (both fetched once, both then served from
  cache); after `vodSetFavorite`, the next browse/favorites
  fetch hits the portal again (cache invalidated).
All existing suites stay green (74/74 baseline).

## Out of scope

- Favoriting individual episodes/files (the client's fav exists
  only on top-level titles).
- A favorites section anywhere but the VOD category pane.
- Local/offline favorites storage — the portal protocol makes
  it unnecessary.
