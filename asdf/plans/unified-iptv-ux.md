# Plan: Unified IPTV UX — one Live/VOD experience for Stalker + Xtream, Stremio alongside

Status: DRAFT — awaiting Karan's answers to the open questions at the end
Requested by: Karan (2026-11-28) — the app is multi-purpose: IPTV side =
Stalker portal (exists) + Xtream Codes (new); on-demand side = Stremio
add-ons (exists). He asked for UX improvements to Stalker Live TV + VOD
under one unifying idea: the same screens and behavior regardless of
which IPTV source is behind them.

## Settled decisions (not open questions)

- **Per provider (Karan, 2026-11-28).** Content stays per-provider: no
  merged cross-provider channel or VOD lists, ever. One provider is
  active in the IPTV screens at a time; switching providers is an
  explicit user action. "Unified" means identical screens/behavior for
  whichever provider is active.
- Stremio on-demand keeps its own model (add-ons, shelves, stream
  lists). It is **not** forced into the IPTV mold: no provider concept,
  no merging Stremio catalogs into IPTV VOD or vice versa.
- Always-on rules stand: ExoPlayer only, native views, min API 24,
  Kotlin only, no default profiles, user data preserved.

## 1. Current state (from the code, 2026-11-28)

### Provider model

- One `Provider` data class (`Models.kt`) with `kind: String =
  "stalker"` plus fields for both worlds already present: MAC / serial /
  device ids / signature / STB type (Stalker) and `username` /
  `password` (today used only as an optional Stalker portal sign-in).
- All providers live in one list, stored encrypted in `Store`
  (AndroidKeyStore AES-GCM, `providers-encrypted`).
- Every behavior is Stalker-only despite the `kind` field:
  `FleetModel.defaultProfile` / `makeDefaultProfile` filter
  `kind == "stalker"`; `Route.EditProvider` force-writes
  `copy(kind = "stalker")`; `ProfilesScreen` routes a non-stalker
  provider to the edit form with subtitle "Setup required" (dead-end
  placeholder); `ProviderForm` is a Stalker form (Portal URL + MAC
  required, device-identity advanced section); validation is
  `validatedPortal()` in `Stalker.kt` (MAC format, portal address
  discovery).

### Navigation shell

- `MainActivity`: top bar with wordmark, two tabs — **Live TV** and
  **On-Demand** (`Section` enum) — and Settings. Screens are hosted one
  at a time, keyed by route string; the activity keeps per-screen
  saved state (`states`) and focus tokens (`focusStates`), so focus
  memory infrastructure already exists at shell level. Start section
  is a preference.
- Routes (`FleetModel`): `Channels(provider)` and `Vod(provider)` are
  the IPTV routes and already carry the whole `Provider`;
  `Detail`/`Sources` are Stremio routes over `Title`/`Episode`/
  `Stream`. Playback already converges: every source produces a
  `Watch` played by the one `NativePlayback` (ExoPlayer).

### The two IPTV screens today

- **Live** (`ChannelsScreen`, `LiveScreen.kt`): three panes —
  categories rail (20%), channel list with search + count (35%),
  preview/schedule pane (45%). OK on a channel starts an inline
  preview, OK again goes fullscreen. Schedule = per-channel short EPG
  (next 8 programs, auto-refresh 60 s). Favorites (long-press OK),
  hidden-category editor, sort preference (Provider / A–Z), one-way
  wrap navigation. Data: whole channel catalog in one fetch
  (`get_all_channels`) behind the 3-day disk catalog cache, filtered
  client-side (`ChannelIndex`); browse state (group, query, favorites
  filter) lives in `FleetModel`, selection/focus restored by channel
  identity.
- **VOD** (`VodScreen.kt`): three panes — categories rail (18%),
  horizontal genre row over a 4-column poster grid (52%), detail pane
  (30%: poster, meta, genres, description, Play). Server-paged grid
  (portal page size), scroll-triggered append, bounded prefetch,
  session-only in-memory caches. Series use the `VodRowFlow` state
  machine (play in place / flat episode picker / drill-down
  `movie_id → season_id → episode_id`); season/episode/file picking
  happens in **AlertDialogs**. The screen loads through `Repository`
  itself (not `FleetModel`) and saves full browse state (category,
  genre, pages loaded, selection, grid scroll) across player trips.
- **Repository** says it in its own doc comment: "On-demand requests
  go to installed addons; Stalker remains an independent Live TV
  source." There is no catalog interface: `channels()`, `guide()`,
  `vodCategories/Genres/Movies/SeriesDetail/Watch()` all take a
  `Provider` and call `StalkerClient` directly.

### What Live and VOD share vs duplicate

- Shared: `NativeAdapter`, `PosterCard` (VOD grid + Stremio browse),
  shell focus memory, the `Watch`/player path, watch-progress store
  (VOD rows already bridge to Stremio's `Title` via
  `VodMovie.asTitle()`).
- Duplicated, separately implemented in each screen: the three-pane
  scaffold, the rail-button style (`VodScreen.navButton` copies the
  Live group-button style), the empty/loading/error pane
  (`showEmpty`), generation/job staleness guards, focus-restore
  plumbing. The VOD models (`VodMovie`, `VodDetailRow`, `VodPage`)
  are Stalker-shaped (opaque `command`, drill ids), parallel to —
  not shared with — the Stremio `Title`/`Episode` models.

### Stremio side (for shell context)

- `SearchScreen` = home (add-on catalog shelves + type/genre filter
  chips) and search; `DetailScreen` = title detail with season/episode
  chooser and inline stream list; `SourcesScreen` = stream list.
  These stay as they are; the only touch-points are shared components.

### Where an Xtream provider plugs in

`Provider.kind = "xtream"` + a form variant; an `XtreamClient` beside
`StalkerClient`; `Repository` dispatching by kind behind a common
interface. The routes and screens can stay — *if* the screens stop
consuming Stalker-shaped types (`VodMovie.command`, drill ids) and
consume interface types instead. Favorites/hidden-categories are
already keyed by provider id, so they carry over unchanged.

## 2. Target UX

### The common catalog interface (working name `IptvCatalog`)

One interface, one implementation per kind, all methods taking the
active `Provider`:

- `liveCategories()` → category id/title list (Stalker genres;
  Xtream `get_live_categories`)
- `liveChannels()` → `List<Channel>` whole catalog, as today
  (Stalker `get_all_channels` + disk cache; Xtream `get_live_streams`)
- `liveWatch(channel)` → `Watch` (Stalker: `create_link` exchange at
  play time; Xtream: constructed URL — also at play time, see §3)
- `guide(channel)` → `List<GuideProgram>` (both protocols have a
  per-channel short EPG — a rare free parity)
- `vodSections()` → labeled sections, e.g. `Movies`, `Series`
  (Stalker: one mixed section, preserving portal parity and the
  SERIES grid tag; Xtream: two sections, matching the panel)
- `vodCategories(section)`, `vodGenres(section, category)` —
  genres exist only where the source has them (capability flag;
  Xtream VOD has categories only)
- `vodPage(section, category, genre, page)` → paged grid rows
  (Stalker: server-paged as today; Xtream: client-windowed over a
  cached full list, §3)
- `vodDetail(row)` → unified seasons/episodes/files model
  (Stalker: paged drill-down calls; Xtream: one `get_series_info`)
- `vodWatch(row, episode)` → `Watch`, resolved at play time
- Capability flags the UI keys off: `hasGenres`, `serverPaged`,
  `hasSeriesSection`, `accountInfo` (expiry/status where the source
  reports it)

### Unified Live experience

The shipped `ChannelsScreen` layout *becomes* the Live screen for
both kinds — it is TV-verified (wrap nav, preview, schedule,
favorites, hidden categories, search, sort). No visual redesign in
the unification phase; the work is feeding it from `IptvCatalog`
instead of Stalker calls. Header shows active provider name + kind
badge (Stalker / Xtream).

### Unified VOD experience

`VodScreen` layout becomes the VOD screen for both kinds, with three
structural adjustments:

1. A **sections row** (Movies / Series) appears only when the source
   separates them (Xtream); Stalker keeps its single mixed grid.
2. The **genre row renders only when `hasGenres`** (Stalker today;
   Xtream hides it rather than showing a dead control).
3. Series drill-down becomes **in-screen levels** (grid/detail swap
   with a breadcrumb: Show › Season › Episode) instead of
   AlertDialogs — see polish item P1; the unified detail model makes
   this the same code path for both sources.

### Provider picking / switching

- Startup: default profile opens Live, as today (any kind can be
  default once Phase 2 lands).
- `ProfilesScreen` becomes kind-aware: card subtitle shows kind and,
  for Xtream, account expiry from `user_info`; tapping a card opens
  that provider's Live screen. "Set as default", edit, delete as
  today.
- Switching mid-browse is the profiles round-trip (Back → profiles →
  pick) unless Karan wants an in-header switcher — open question Q4.
  Per-provider browse state is kept per provider id (Live already
  keys by `browsingProvider`; VOD state keyed the same way), so
  switching back returns to where that provider was left.

### Stremio in the same shell

Unchanged tabs and screens. Shared: player, `PosterCard`, shell
focus memory, My List / history over `Title`. Explicit non-goals:
no Stremio content inside IPTV screens, no IPTV content inside
On-Demand shelves, no unified search across the two worlds in this
plan.

### Polish backlog (separate from unification; each item code-grounded)

- **P1. Kill the VOD picker dialogs.** Season/episode/file selection
  as modal AlertDialogs breaks the screen's own focus-memory model
  and looks foreign next to every other screen. Replace with
  in-screen drill levels (see above).
- **P2. VOD grid ignores `largePosters`.** The preference exists and
  Stremio browse honors it; `VodScreen` hardcodes 4 columns and a
  fixed card size. Honor it.
- **P3. VOD detail description can't be scrolled.** The description
  sits in a non-focusable `ScrollView`; long plots are unreadable
  past the fold. Make the pane DPAD-scrollable when focused.
- **P4. No VOD search.** Live has channel search, On-Demand has title
  search, VOD has none. Stalker's own client sends a `search` param
  in the same `get_ordered_list` call (seen in `vclub.js`
  load_params); Xtream filters client-side over its cached list.
- **P5. Rail inconsistency.** Live uses one left rail (categories);
  VOD splits navigation between the left rail (categories) and a top
  row (genres). Candidate: stack genres under categories in the
  rail for one navigation model. (Do only if it survives a TV check
  — the top row is thumb-cheap on a remote.)
- **P6. Extract the duplicated scaffold.** Shared three-pane /
  rail-button / empty-state components for Live + VOD, so the two
  screens can't drift apart again. Invisible to the user; it is
  what makes "one UX" durable.

## 3. Xtream Codes client scope (protocol, only as it affects UX)

Grounded in public Xtream Codes API documentation (Xtream-Masters
player_api reference, SMART OTT API docs, xtreamiptv.codes reference;
no live panel calls, no credentials anywhere in this plan).

- **Endpoint/auth:** every call is a GET to
  `{server}/player_api.php?username=…&password=…` — credentials ride
  on *every* request; there is no token/session (contrast Stalker's
  handshake + Bearer + throttled re-auth). Login = same URL with no
  `action`; response carries `user_info` (auth, status, exp_date,
  max/active connections, allowed_output_formats) and `server_info`
  (url, ports, protocol, timezone). "Test connection" in the form =
  login call + `auth == 1` check.
- **Actions needed for Stalker parity:**
  - Live: `get_live_categories`, `get_live_streams` (optional
    `category_id`; we take the whole list like Stalker's
    `get_all_channels`)
  - VOD: `get_vod_categories`, `get_vod_streams`,
    `get_vod_info&vod_id=` (rich per-title detail)
  - Series: `get_series_categories`, `get_series`,
    `get_series_info&series_id=` (one response: all seasons +
    episodes, no per-level paging)
  - EPG: `get_short_epg&stream_id=&limit=` per channel (maps to the
    existing schedule pane); `xmltv.php` full guide is **out of
    scope** (huge, and the app's guide model is per-channel short
    EPG on both sides)
- **Stream URLs are constructed, never returned:**
  `{server}/live/{user}/{pass}/{stream_id}.ts|.m3u8` (format from
  `allowed_output_formats`), `/movie/{user}/{pass}/{id}.{container_extension}`,
  `/series/{user}/{pass}/{episode_id}.{ext}`. Construction happens
  at play time inside `liveWatch`/`vodWatch`, mirroring Stalker's
  play-time `create_link` — so a credentialed URL is never cached,
  listed, or written into history (progress stores title + position
  only; the URL is rebuilt on resume).
- **Data mapping onto the interface:** categories → the same
  category model (Xtream category ids are per-section: live/VOD/
  series namespaces are separate, so interface category ids must be
  section-scoped); streams → `Channel` (name, stream_icon → logo,
  epg_channel_id kept for any future XMLTV join); VOD rows → the
  grid row model (stream_icon poster, rating, year);
  `get_series_info` seasons/episodes → the unified detail model
  (episode id + container_extension are what `vodWatch` needs).
- **The big shape difference:** Xtream lists are **unpaged** —
  `get_vod_streams` / `get_series` return the entire catalog in one
  response (the mirror image of Stalker's server paging, and of the
  "can't fetch All" problem Karan already hit). The interface's
  paging contract therefore has to be *windowing over a cached full
  list* on the Xtream side, with a disk cache in the spirit of
  `StalkerCatalog` (whole-snapshot JSON, TTL) rather than the
  session-only VOD page cache Stalker uses.
- **Security note for the form/UX:** because credentials are inside
  every URL, the client must never log request URLs (the Stalker
  client already treats its `cmd` strings as data-only; Xtream URLs
  get the same discipline), and HTTPS should be preferred in the
  form's guidance text where the panel supports it.

## 4. Phasing

- **Phase 1 — Abstraction + unified screens, Stalker only.**
  Extract `IptvCatalog`; `StalkerClient` implements it; `Repository`
  dispatches by `kind`; `ChannelsScreen`/`VodScreen` consume the
  interface + capability flags; P6 scaffold extraction; kind badge
  in headers; `ProfilesScreen`/form learn to *display* kind without
  breaking existing saved providers (all are Stalker today).
  Behavior-preserving by design. **TV test:** Karan re-runs his
  verified checks — wrap nav, preview/fullscreen, VOD parity vs
  StbEmu, series drill-down, category-switch speed — and sees no
  change.
- **Phase 2 — Xtream client into the same interface.**
  `ProviderForm` kind picker (Server URL + username + password for
  Xtream; MAC form stays for Stalker); `XtreamClient` (login/test,
  categories, streams, info, series, short EPG); whole-list disk
  cache + client windowing; sections row in VOD; profile cards show
  kind + expiry. **TV test:** add an Xtream line, browse Live and
  VOD, open a series to an episode, play all three content types,
  check the schedule pane, switch Stalker ⇄ Xtream and back, set
  the Xtream line as default and relaunch.
- **Phase 3 — Polish.** P1 in-screen drill-down (replacing dialogs),
  P2 large posters in VOD, P3 scrollable detail description,
  P4 VOD search, P5 rail unification if it earns its place.
  **TV test:** one focused check per item as it lands.

### Riskiest assumptions

1. **Xtream catalog size.** An unpaged VOD/series list on a large
   panel can be multiple MB of JSON and thousands of rows; first
   paint and memory on a TV box are unproven. Mitigation is in the
   design (disk cache + windowing), but Phase 2 needs a large
   synthetic fixture (10k+ rows) before the windowing approach is
   committed to.
2. **Panel variance.** "Xtream-compatible" panels (Xtream UI,
   XUI.ONE, reseller panels) differ in the small print: numbers as
   strings, missing `container_extension`, EPG text encoding in
   `get_short_epg`, HTTPS availability, extra/missing actions.
   The plan assumes the documented core only; parsers must be as
   tolerant as the Stalker parsers are, and fixtures must cover the
   variants we claim to support.
3. **Credentialed URLs.** Xtream puts the password in stream and
   API URLs. Any future logging, crash reporting, or share feature
   that touches a URL leaks the line. The play-time construction
   rule (§3) is the mitigation; it must survive code review in
   Phase 2, not just this plan.
4. **Stalker section model.** Presenting Stalker VOD as one mixed
   section while Xtream gets Movies/Series sections assumes Karan
   prefers portal parity on the Stalker side over identical section
   structure on both. Cheap to flip in Phase 1 if not (split
   Stalker's list by its existing `isSeries` flag) — flagged, not
   asked, because Phase 1 is behavior-preserving by default.

## 5. Open questions for Karan

- **Q1.** Is Xtream wanted *now* (Phase 2 immediately after the
  abstraction), or design-for-only (Phase 1 + Phase 3 polish first,
  Xtream when you actually have a line to use)?
- **Q2.** Xtream VOD presentation: two sections (Movies / Series,
  matching the panel) as planned, or one mixed grid like Stalker?
- **Q3.** Do you have an Xtream line available for the Phase 2 TV
  check, or does Phase 2 ship fixture-tested until you do? (ASDF
  rules: a behavioral change isn't "done" without a TV/manual
  check.)
- **Q4.** Provider switching: is the Profiles round-trip acceptable,
  or should the Live/VOD headers get an in-place provider switcher
  in Phase 1?
