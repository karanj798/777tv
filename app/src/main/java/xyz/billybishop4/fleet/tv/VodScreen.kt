package xyz.billybishop4.fleet.tv

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.os.Parcelable
import android.view.*
import android.widget.*
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.*
import coil.dispose
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Portal VOD for one Stalker provider, laid out like the portal's own
 * video club: categories on the left, a tall-row list in the middle, and
 * an album card on the right that follows the focused row (large poster,
 * title, description). The list mixes movies and shows the way the
 * portal's own list does; selecting a show walks the portal's drill-down
 * (season, then episode, then file — or a flat episode list when the row
 * carries one) in the same list, with Back climbing out one level at a
 * time, before anything plays. Drill levels render from their first
 * page as soon as it lands and append their remaining pages in the
 * background. There is no genre filter: a category
 * opens straight into its full list. A search field over the list,
 * built like Live TV's, searches the current category on the portal
 * (the portal client's own search: the same list call plus its search
 * entry, from three characters); results take over the top-level list
 * and drill exactly like browse rows, and clearing the field returns
 * to the category browse. The screen loads through the
 * repository itself; paging appends as the list nears its end and known
 * page counts are prefetched ahead in the background. Browse state
 * (category, loaded pages, selection, list scroll) is saved so returning
 * from the player lands where the user left off; drill state is
 * transient, like the picker dialogs it replaced.
 */
internal class VodScreen(private val a: MainActivity, private val provider: Provider) : NativeScreen {
    private val m = a.model
    // The anonymous root view references drillStack/popLevel, which are
    // declared further down; that is safe only because no key event can
    // be dispatched before the screen is fully constructed and attached.
    override val view = object : LinearLayout(a) {
        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            // While a drill level is open, Back pops one level instead of
            // leaving the screen. Consumption is stateful: a DOWN consumed
            // for a pop also consumes its matching UP, even when the pop
            // emptied the stack, so one press can never both pop a level
            // and leave the screen.
            if (event?.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (drillStack.isNotEmpty()) {
                        if (event.repeatCount == 0) popLevel()
                        backDownConsumed = true
                        return true
                    }
                    backDownConsumed = false
                } else if (event.action == KeyEvent.ACTION_UP && backDownConsumed) {
                    backDownConsumed = false
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
    }.apply { orientation = LinearLayout.VERTICAL }
    /** True between consuming a Back DOWN for a drill pop and its matching UP. */
    private var backDownConsumed = false
    private val status = a.text("", 12f, MUTED)
    private val breadcrumb = a.text("", 13f, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE }
    private val categories = recyclerView("vod-categories")
    private val options = a.action("Options", "VOD options") {
        a.showActions("VOD", listOf("Edit categories" to ::openCategoryVisibility))
    }.quiet().apply { visibility = View.GONE }
    private val list = recyclerView("vod-list")
    private val empty = a.column().apply { gravity = Gravity.CENTER; pad(12); visibility = View.GONE }
    private val emptyProgress = ProgressBar(a).apply { isIndeterminate = true; visibility = View.GONE }
    private val emptyTitle = a.text("", 15f, bold = true).apply { gravity = Gravity.CENTER }
    private val emptyMessage = a.text("", 12f, MUTED).apply { gravity = Gravity.CENTER }
    private val emptyAction = a.action("", "VOD recovery") {}.quiet().apply { visibility = View.GONE }
    private val detailPoster = ImageView(a).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER; clipToOutline = true; background = a.round(PANEL, radius = ThemeState.current.cardRadiusDp)
    }
    private val detailName = a.text("", 18f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val detailMeta = a.text("", 13f, MUTED)
    private val detailGenres = a.text("", 12f, MUTED).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val detailDescription = a.text("", 13f)
    private val detailHint = a.text("Select a movie to see details.", 13f, MUTED)
    private val playError = a.text("", 12f, 0xFFFFC4C4.toInt()).apply { visibility = View.GONE }
    private val favoriteButton = a.action("Favorite", "Add to favorites") { toggleFavorite() }.apply { visibility = View.GONE }
    private lateinit var searchInput: EditText
    private val clearSearch = a.action("Clear", "Clear movie search") { clearSearchQuery() }.quiet().apply { visibility = View.GONE }
    private var closed = false
    private var browseJob: Job? = null
    private var searchJob: Job? = null
    /** The active portal search query; blank means the top level is the plain category browse. */
    private var searchQuery = ""
    /** True while the field's text is set from code, so the text watcher does not treat it as typing. */
    private var applyingQuery = false
    private var playJob: Job? = null
    private var detailJob: Job? = null
    private var pagerJob: Job? = null
    private var prefetchJob: Job? = null
    /** True only while a drill level's first page is in flight; row taps are ignored until it lands, then stay live while tail pages append. */
    private var detailBusy = false
    /** Sequence for drill loads, so a superseded load's cleanup cannot clear a newer load's [detailBusy]. */
    private var detailLoadId = 0
    private var generation = 0
    private var providerCategories = emptyList<VodCategory>()
    private var categoryDialog: AlertDialog? = null
    private var selectedCategory: VodCategory? = null
    private var selectedMovie: VodMovie? = null
    private val movies = mutableListOf<VodMovie>()
    private val byKey = HashMap<String, VodMovie>()
    private var page = 0
    private var total = 0
    private var pageSize = 0
    private var lastPageCount = 0
    private var loadingPage = false
    private var loadId = 0
    private var restoredCategoryId: String? = null
    private var restoredQuery: String? = null
    private var restoredPages = 1
    private var restoredMovieId: String? = null
    private var restoredListState: Parcelable? = null

    /** One row of the browse list: a top-level title, one drill-down row, or one entry of a show's flat episode list. */
    private sealed interface VodRow {
        data class TitleRow(val movie: VodMovie, val fav: Boolean = false) : VodRow
        data class DetailRow(val row: VodDetailRow) : VodRow
        data class FlatEpisodeRow(val movie: VodMovie, val episode: Int) : VodRow
    }

    /**
     * One open drill level. [crumb] is the breadcrumb segment this level
     * adds past the show's name (a season or episode name; null for the
     * seasons level itself and for flat episode lists). [episodeNumber]
     * is the episode whose files a file level lists, 0 when the level is
     * not a file level. [focusTag] remembers where focus sat so Back can
     * restore it.
     */
    private data class DrillLevel(
        val rows: MutableList<VodRow>,
        val crumb: String? = null,
        val seasonId: String = "0",
        val episodeNumber: Int = 0,
        var focusTag: String? = null,
        /** Progressive paging state while this level's portal pages are still arriving; null once complete (or for levels built locally). */
        var pager: DetailPager? = null,
    )

    /**
     * One portal-backed drill level's paging state: the drill query it
     * came from, the kind of rows the level shows, and the accumulator
     * that dedupes pages and decides when the level is complete.
     * [nextPage] is the page to fetch next; paging resumes from it when
     * the level becomes visible again after a deeper level pops.
     */
    private class DetailPager(
        val movieId: String,
        val seasonId: String,
        val episodeId: String,
        val kind: VodDetailKind,
        val acc: VodDetailAccumulator,
        var nextPage: Int,
        var done: Boolean,
    )
    private val drillStack = mutableListOf<DrillLevel>()
    /** The show being drilled into; its album card stays up at every level. */
    private var drillMovie: VodMovie? = null
    /** Focus tag of the top-level list, restored when the last drill level pops. */
    private var topFocusTag: String? = null

    private fun rowKey(row: VodRow): String = when (row) {
        is VodRow.TitleRow -> "t:${row.movie.id}"
        is VodRow.DetailRow -> "d:${row.row.kind}:${row.row.id}:${row.row.seriesNumber}"
        is VodRow.FlatEpisodeRow -> "f:${row.movie.id}:${row.episode}"
    }

    private val categoryAdapter = NativeAdapter<VodCategory>({ "cat:${it.id}" }, { _, _ -> navButton(-1) }, { v, item, _ ->
        (v as Button).apply {
            text = item.title; tag = "vod-category:${item.id}"; contentDescription = item.title
            isSelected = item.id == selectedCategory?.id
            setOnClickListener { selectCategory(item) }
        }
    })
    private val rowAdapter = NativeAdapter<VodRow>(::rowKey, { _, _ -> VodListRow(a) }, { v, row, _ ->
        val item = v as VodListRow
        item.bind(row)
        item.setOnFocusChangeListener { view, focused ->
            if (!focused) return@setOnFocusChangeListener
            val tag = view.tag as? String ?: return@setOnFocusChangeListener
            if (drillStack.isEmpty()) topFocusTag = tag else drillStack.last().focusTag = tag
            // Selection follows focus at the top level: the album card
            // always describes the focused title, like Live's preview.
            if (row is VodRow.TitleRow && row.movie.id != selectedMovie?.id) selectMovie(row.movie)
        }
        item.setOnClickListener { onRowClick(row) }
    }, recycle = { (it as VodListRow).release() })

    init {
        val showProviderName = m.preferences.showVodProviderName
        val heading = if (showProviderName) a.text("${provider.name} · VOD", 22f, bold = true).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        } else breadcrumb
        view.add(a.row().apply {
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
            addView(status, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = a.dp(12)
                marginEnd = a.dp(12)
            })
            add(options, width = -2)
        })
        if (showProviderName) {
            view.gap(8)
            view.add(breadcrumb)
        }
        view.gap(10)
        val body = a.row().apply { gravity = Gravity.TOP }
        val categoryPane = a.column().apply {
            add(a.text("Categories", 11f, MUTED)); gap(12)
            categories.adapter = categoryAdapter; categories.layoutManager = LinearLayoutManager(a)
            addView(categories, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val browsePane = a.column().apply {
            // Live TV's search construction, same shape: the field's
            // label and spacer are hidden, the input keeps the row.
            val field = a.field("Search", "") { onSearchText(it) }
            field.getChildAt(0).visibility = View.GONE; field.getChildAt(1).visibility = View.GONE
            searchInput = (field.findTag("field:Search") as EditText).apply {
                id = View.generateViewId(); hint = "Search movies and shows"; textSize = 13f; layoutParams.height = a.dp(38)
            }
            add(a.row().apply {
                addView(field, LinearLayout.LayoutParams(0, -2, 1f)); add(clearSearch, width = -2)
            }); gap(6)
            empty.add(emptyProgress, width = a.dp(28), height = a.dp(28)); empty.gap(10)
            empty.add(emptyTitle); empty.gap(8); empty.add(emptyMessage); empty.gap(10); empty.add(emptyAction, width = -2)
            val lists = FrameLayout(a).apply {
                list.adapter = rowAdapter
                list.layoutManager = LinearLayoutManager(a)
                addView(list, FrameLayout.LayoutParams(-1, -1))
                addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }
            addView(lists, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val detailPane = a.column().apply {
            addView(detailPoster, LinearLayout.LayoutParams(a.dp(DETAIL_POSTER_WIDTH_DP), a.dp(DETAIL_POSTER_HEIGHT_DP)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
            gap(10)
            add(detailName); gap(6); add(detailMeta); gap(4); add(detailGenres); gap(8)
            addView(ScrollView(a).apply { isFocusable = false; addView(detailDescription) }, LinearLayout.LayoutParams(-1, 0, 1f))
            gap(10); add(favoriteButton); gap(10); add(playError); gap(6); add(detailHint)
        }
        fun pane(v: View, weight: Float, gap: Int) {
            body.addView(v, LinearLayout.LayoutParams(0, -1, weight).apply { marginEnd = a.dp(gap) })
        }
        pane(categoryPane, .27f, 14); pane(browsePane, .47f, 18); pane(detailPane, .26f, 0)
        view.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || drillStack.isNotEmpty()) return
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (manager.findLastVisibleItemPosition() >= rowAdapter.itemCount - 6) loadNextPage()
            }
        })
        loadCategories()
    }

    private fun recyclerView(tag: String) = RecyclerView(a).apply { this.tag = tag; tune(6) }
    /** Category list button in the same style as the Live TV group list. */
    private fun navButton(width: Int) = a.action("") {}.apply {
        layoutParams = RecyclerView.LayoutParams(width, a.dp(46)).apply { bottomMargin = a.dp(ThemeState.current.rowGapDp); marginEnd = a.dp(6) }
        gravity = Gravity.START or Gravity.CENTER_VERTICAL; maxLines = 2
        includeFontPadding = false
        setPadding(a.dp(16), a.dp(4), a.dp(16), a.dp(4))
        ellipsize = android.text.TextUtils.TruncateAt.END; textSize = 13f
        background = a.listFocusBackground(PANEL, Color.TRANSPARENT)
    }

    private fun loadCategories() {
        val g = ++generation
        showEmpty("Loading VOD…", busy = true)
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            try {
                val result = m.repository.vodCategories(provider)
                ensureActive(); if (closed || g != generation) return@launch
                providerCategories = result
                // First load for this provider after the group migration:
                // translate its legacy id-keyed hidden set into the group store.
                m.migrateLegacyVodHidden(provider, result)
                if (result.isEmpty()) showEmpty("No VOD on this provider", "This portal does not offer a movie library.")
                else {
                    options.visibility = View.VISIBLE
                    applyCategoryVisibility()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed && g == generation) showEmpty("Couldn't load VOD", (e as? UserMessage)?.message ?: "Check the provider or try again.", "Try again") { loadCategories() }
            }
        }
    }
    private fun openCategoryVisibility() {
        if (providerCategories.isEmpty() || categoryDialog != null) return
        val hidden = m.hiddenVodCategories[providerGroupKey(provider)].orEmpty()
        categoryDialog = a.showCategoryVisibility(
            providerCategories.map { it.title },
            BooleanArray(providerCategories.size) { normalizeCategoryTitle(providerCategories[it].title) !in hidden },
            setVisible = { index, visible -> m.setVodCategoryVisible(provider, providerCategories[index].title, visible) },
            showAll = { m.showAllVodCategories(provider) },
            onDismiss = {
                categoryDialog = null
                if (!closed && m.hiddenVodCategories[providerGroupKey(provider)].orEmpty() != hidden) applyCategoryVisibility()
            },
        )
    }
    private fun applyCategoryVisibility() {
        val hidden = m.hiddenVodCategories[providerGroupKey(provider)].orEmpty()
        val visible = providerCategories.filterNot { normalizeCategoryTitle(it.title) in hidden }
        val favorites = VodCategory(FAVORITES_CATEGORY_ID, "Favorites")
        val categories = listOf(favorites) + visible
        categoryAdapter.submitList(categories)
        val current = selectedCategory?.id
        if (categories.any { it.id == current }) return
        val restored = categories.firstOrNull { it.id == restoredCategoryId }
        selectCategory(restored ?: visible.firstOrNull() ?: favorites, restore = restored != null)
    }
    /**
     * The portal client's own search rule, driven by the field: three
     * or more characters run a search of the current category, one or
     * two leave the list alone (the client never searches below
     * three), and an empty field is the clear — it exits back to the
     * category browse at once. Real queries debounce briefly because
     * each one is a portal call, unlike Live's in-memory filter.
     */
    private fun onSearchText(text: String) {
        if (applyingQuery || closed || drillStack.isNotEmpty()) return
        clearSearch.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        val query = text.trim()
        searchJob?.cancel()
        if (query.isEmpty()) {
            if (searchQuery.isNotEmpty()) applySearch("")
            return
        }
        if (query.length < 3 || query == searchQuery) return
        searchJob = a.lifecycleScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            if (!closed) applySearch(query)
        }
    }
    /** Resets the field text to the active query, so field, breadcrumb and the loaded list cannot diverge. */
    private fun resetFieldToQuery() {
        if (searchInput.text?.toString()?.trim().orEmpty() != searchQuery) {
            applyingQuery = true
            searchInput.setText(searchQuery)
            applyingQuery = false
        }
        clearSearch.visibility = if (searchQuery.isBlank()) View.GONE else View.VISIBLE
    }
    /**
     * Brings the active query in line with the field before a category
     * fetch reads it: a typed query still inside its debounce becomes
     * the search (the switch then makes exactly one fetch, with the
     * query the user sees), an emptied field ends the search, and a
     * partial one-or-two characters — which never search — reset to
     * the active query.
     */
    private fun syncQueryFromField() {
        val typed = searchInput.text?.toString()?.trim().orEmpty()
        when {
            typed.length >= 3 -> searchQuery = typed
            typed.isEmpty() -> searchQuery = ""
            else -> resetFieldToQuery()
        }
    }
    /** Search belongs to the top level: while a drill level is open the field and Clear leave the focus chain. */
    private fun updateSearchFocusability() {
        val top = drillStack.isEmpty()
        if (::searchInput.isInitialized) {
            searchInput.isEnabled = top
            searchInput.isFocusable = top
        }
        clearSearch.isEnabled = top
        clearSearch.isFocusable = top
    }
    private fun clearSearchQuery() {
        applyingQuery = true
        searchInput.setText("")
        applyingQuery = false
        clearSearch.visibility = View.GONE
        searchJob?.cancel()
        if (searchQuery.isNotEmpty()) applySearch("")
        searchInput.requestFocus()
    }
    /**
     * Starts (or, for a blank query, ends) a search: the top level
     * reloads from page 1 with the new query. Results and browse
     * share the paging state, so scrolling, prefetch, drill and Back
     * all behave the same in both. Search is a top-level action —
     * while a drill level is open the field is frozen (see
     * [pushLevel]) — so this only ever runs at the top level.
     */
    private fun applySearch(query: String) {
        // No category yet (the field is live while categories load):
        // applying would bump the generation, silently kill the
        // categories job, and strand the screen on its loading state.
        // The typed query is not lost — the first category selection
        // syncs it from the field. A drill load in flight likewise
        // outranks a search: entering a level discards pending typing
        // (startDetailLoad), so a search never aborts a drill.
        if (closed || query == searchQuery || drillStack.isNotEmpty() || detailBusy || selectedCategory == null) return
        searchQuery = query
        loadFirstPage(++generation)
        updateBreadcrumb()
    }
    private fun selectCategory(category: VodCategory, restore: Boolean = false) {
        if (closed) return
        // A pending debounce never survives a switch: the switch syncs
        // the query from the field and makes the one fetch itself.
        searchJob?.cancel()
        // A restored screen re-applies its saved query before the first
        // fetch, so the restore replays the search's pages, not browse.
        val hadSavedQuery = restoredQuery != null
        restoredQuery?.let { saved ->
            restoredQuery = null
            searchQuery = saved
            applyingQuery = true
            searchInput.setText(saved)
            applyingQuery = false
            clearSearch.visibility = if (saved.isBlank()) View.GONE else View.VISIBLE
        }
        if (!hadSavedQuery) syncQueryFromField()
        val query = searchQuery
        selectedCategory = category
        drillStack.clear(); drillMovie = null; topFocusTag = null
        updateSearchFocusability()
        updateBreadcrumb()
        for (i in 0 until categories.childCount) (categories.getChildAt(i) as? Button)?.let {
            it.isSelected = it.tag == "vod-category:${category.id}"
        }
        val g = ++generation
        // One fetch per switch: page 1 of the category's full list. The
        // list renders the moment it lands.
        prefetchJob?.cancel(); detailJob?.cancel(); pagerJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; pageSize = 0; lastPageCount = 0
        rowAdapter.submitList(emptyList())
        selectMovie(null)
        showEmpty("Loading movies…", busy = true); status.text = "Loading…"
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            try {
                val first = listPage(category, 1, query)
                ensureActive(); if (closed || g != generation) return@launch
                applyPage(first, 1)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed && g == generation) {
                    status.text = ""
                    showEmpty("Couldn't load movies", (e as? UserMessage)?.message ?: "Check the provider or try again.", "Try again") { selectCategory(category, restore) }
                }
                return@launch
            }
            if (restore) {
                val pages = restoredPages; val movieId = restoredMovieId; val listState = restoredListState
                restoredCategoryId = null; restoredMovieId = null; restoredListState = null; restoredPages = 1
                // Page 1 above came from this same fetch or the page cache;
                // restorePages re-reads it from the cache, no new portal call.
                restorePages(g, pages, movieId, listState)
            }
        }
    }
    private fun loadFirstPage(g: Int) {
        // Invalidate any in-flight page load so its completion cannot clear
        // the new load's flag or append stale rows.
        prefetchJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; lastPageCount = 0
        rowAdapter.submitList(emptyList())
        selectMovie(null)
        loadPage(1, g)
    }
    /** Reloads pages 1..upto in one job after a state restore, then re-applies scroll and selection. */
    private fun restorePages(g: Int, upto: Int, movieId: String?, listState: Parcelable?) {
        val category = selectedCategory ?: return
        val query = searchQuery
        prefetchJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; lastPageCount = 0
        rowAdapter.submitList(emptyList())
        selectMovie(null)
        val id = ++loadId
        loadingPage = true
        showEmpty("Loading movies…", busy = true); status.text = "Loading…"
        browseJob?.cancel()
        browseJob = a.lifecycleScope.launch {
            try {
                for (n in 1..upto.coerceIn(1, 50)) {
                    val result = listPage(category, n, query)
                    ensureActive(); if (closed || g != generation) return@launch
                    applyPage(result, n, armPrefetch = false)
                    if (result.movies.isEmpty()) break
                }
                armPrefetch()
                listState?.let { list.layoutManager?.onRestoreInstanceState(it) }
                movieId?.let { wanted -> movies.firstOrNull { it.id == wanted }?.let { selectMovie(it) } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed && g == generation && movies.isEmpty()) {
                    status.text = ""
                    showEmpty("Couldn't load movies", (e as? UserMessage)?.message ?: "Check the provider or try again.", "Try again") { loadFirstPage(++generation) }
                }
            } finally { if (id == loadId) loadingPage = false }
        }
    }
    private fun loadNextPage() {
        if (loadingPage || lastPageCount == 0) return
        if (pageSize > 0 && lastPageCount < pageSize) return
        if (total >= 0 && movies.size >= total) return
        loadPage(page + 1, generation)
    }
    /** True when [movie] is in this provider group's local favorites store. */
    private fun isFavorite(movie: VodMovie): Boolean =
        m.vodFavorites.any { it.providerId == providerGroupKey(provider) && it.movie.id == movie.id }

    /** Top-level rows for the current movies, each carrying its favorite flag so a toggle rebinds the changed row's marker. */
    private fun titleRows(): List<VodRow> = movies.map { VodRow.TitleRow(it, isFavorite(it)) }

    /**
     * The Favorites view's single page, built from the local store —
     * no portal data is loaded for it. An active search query filters
     * the snapshots by name, Live-style.
     */
    private fun favoritesPage(): VodPage {
        var list = vodFavoritesFor(m.vodFavorites, providerGroupKey(provider))
        if (searchQuery.isNotBlank()) list = list.filter { it.name.contains(searchQuery, ignoreCase = true) }
        return VodPage(list, list.size, list.size)
    }

    /**
     * One top-level list page for [category]: the Favorites
     * pseudo-category serves the local store page, every real
     * category fetches from the portal exactly as it always has.
     * The sentinel id never leaves the device.
     */
    private suspend fun listPage(category: VodCategory, page: Int, query: String): VodPage =
        if (category.id == FAVORITES_CATEGORY_ID) favoritesPage()
        else m.repository.vodMovies(provider, category.id, "*", page, query)

    /** The category id drill-down calls carry: "*" (all categories) from the Favorites view — a snapshot has no home category — the real category otherwise. */
    private fun drillCategoryId(): String =
        selectedCategory?.takeIf { it.id != FAVORITES_CATEGORY_ID }?.id ?: "*"

    private fun loadPage(next: Int, g: Int) {
        val category = selectedCategory ?: return
        val query = searchQuery
        if (loadingPage) return
        val id = ++loadId
        loadingPage = true
        if (next == 1) showEmpty("Loading movies…", busy = true)
        status.text = "Loading…"
        browseJob?.cancel()
        browseJob = a.lifecycleScope.launch {
            try {
                val result = listPage(category, next, query)
                ensureActive(); if (closed || g != generation) return@launch
                applyPage(result, next)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed && g == generation) {
                    status.text = ""
                    if (next == 1) showEmpty("Couldn't load movies", (e as? UserMessage)?.message ?: "Check the provider or try again.", "Try again") { loadFirstPage(++generation) }
                }
            } finally { if (id == loadId) loadingPage = false }
        }
    }
    private fun applyPage(result: VodPage, next: Int, armPrefetch: Boolean = true) {
        page = next; total = result.totalItems; pageSize = result.pageSize; lastPageCount = result.movies.size
        for (movie in result.movies) if (byKey.put(movie.asTitle().key, movie) == null) movies += movie
        if (drillStack.isEmpty()) rowAdapter.submitList(titleRows())
        updateCountStatus()
        if (movies.isEmpty()) showTopEmpty()
        else hideEmpty()
        if (armPrefetch) armPrefetch()
    }
    /** The top level's empty state: a fruitless search says so and points at the clear, like Live's "No channels found". */
    private fun showTopEmpty() {
        when {
            searchQuery.isNotBlank() -> showEmpty("No results for \"$searchQuery\"", "Try another search or clear it.")
            selectedCategory?.id == FAVORITES_CATEGORY_ID -> showEmpty("No favorites yet", "Titles you mark as Favorite will show here.")
            else -> showEmpty("No movies here", "This category has no movies to show.")
        }
    }
    private fun updateCountStatus() {
        val favoritesView = selectedCategory?.id == FAVORITES_CATEGORY_ID
        status.text = when {
            searchQuery.isNotBlank() && total > movies.size -> "${movies.size} of $total results"
            searchQuery.isNotBlank() && movies.isNotEmpty() -> "${movies.size} ${if (movies.size == 1) "result" else "results"}"
            total > movies.size -> "${movies.size} of $total ${if (favoritesView) "favorites" else "movies"}"
            movies.isNotEmpty() -> "${movies.size} ${if (movies.size == 1) (if (favoritesView) "favorite" else "movie") else (if (favoritesView) "favorites" else "movies")}"
            else -> ""
        }
    }
    /**
     * Warms the repository page cache ahead of the list: a sliding window
     * of [PREFETCH_AHEAD_PAGES] pages past the highest loaded one — the
     * highest loaded page plus the warmed pages form a 3-page window in
     * hand — at most [PREFETCH_CONCURRENCY] in flight, only when the
     * portal reported a usable total and page size. Failures are silent
     * (the page simply loads on demand later), and the job is cancelled
     * whenever the category or the search query changes, so prefetch
     * never crosses categories or queries.
     */
    private fun armPrefetch() {
        if (closed) return
        val category = selectedCategory ?: return
        val query = searchQuery
        val count = vodPageCount(total, pageSize) ?: return
        val highest = page
        if (highest >= count) return
        val last = minOf(count, highest + PREFETCH_AHEAD_PAGES)
        prefetchJob?.cancel()
        prefetchJob = a.lifecycleScope.launch {
            val gate = Semaphore(PREFETCH_CONCURRENCY)
            val jobs = (highest + 1..last).map { n ->
                async {
                    gate.withPermit {
                        try { listPage(category, n, query) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { }
                    }
                }
            }
            jobs.forEach { it.await() }
        }
    }
    private fun selectMovie(movie: VodMovie?) {
        selectedMovie = movie
        playError.visibility = View.GONE
        if (movie == null) {
            detailName.text = ""; detailMeta.text = ""; detailGenres.text = ""; detailDescription.text = ""
            a.artwork.show(detailPoster, "", a.dp(DETAIL_POSTER_WIDTH_DP), a.dp(DETAIL_POSTER_HEIGHT_DP))
            detailHint.visibility = View.VISIBLE
            favoriteButton.visibility = View.GONE
            return
        }
        detailName.text = movie.name
        detailMeta.text = listOf(if (movie.isSeries) "Series" else null, movie.year, movie.rating.takeIf { it.isNotBlank() }, movie.duration.takeIf { it.isNotBlank() }?.let { "$it min" })
            .filter { !it.isNullOrBlank() }.joinToString(" · ")
        detailGenres.text = movie.genres
        detailDescription.text = movie.description
        a.artwork.show(detailPoster, m.repository.artwork(movie.poster), a.dp(DETAIL_POSTER_WIDTH_DP), a.dp(DETAIL_POSTER_HEIGHT_DP))
        detailHint.visibility = View.GONE
        refreshFavoriteButton()
    }
    /** The album card's favorite button mirrors the selected title's state in the local store. */
    private fun refreshFavoriteButton() {
        val movie = selectedMovie ?: return
        favoriteButton.visibility = View.VISIBLE
        val favorite = isFavorite(movie)
        favoriteButton.text = if (favorite) "Favorited" else "Favorite"
        favoriteButton.contentDescription = if (favorite) "Remove from favorites" else "Add to favorites"
        // The state star is the vector icon, tinted like the button's label.
        val theme = ThemeState.current
        // Tint the icon itself: TextView.compoundDrawableTintList is API 23+.
        val star = a.appIcon(if (favorite) "star-filled" else "star-outline").apply {
            setTintList(android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(theme.focusText, theme.focusText, theme.text)))
            setBounds(0, 0, a.dp(16), a.dp(16))
        }
        favoriteButton.setCompoundDrawablesRelative(star, null, null, null)
        favoriteButton.compoundDrawablePadding = a.dp(8)
    }
    /**
     * Toggles the selected title in the local favorites store. The
     * store persists synchronously, so there is no async state to
     * unwind: the button and row markers refresh, and in the
     * Favorites view the list rebuilds from the store at once.
     */
    private fun toggleFavorite() {
        if (closed) return
        val movie = selectedMovie ?: return
        m.toggleVodFavorite(provider, movie)
        refreshFavoriteButton()
        if (selectedCategory?.id != FAVORITES_CATEGORY_ID) {
            if (drillStack.isEmpty()) rowAdapter.submitList(titleRows())
            return
        }
        // Favorites view: rebuild the backing list from the store. A
        // drill in progress keeps its level; Back lands on the
        // rebuilt list.
        val removedIndex = movies.indexOfFirst { it.id == movie.id }
        val fresh = favoritesPage()
        movies.clear(); byKey.clear()
        for (entry in fresh.movies) if (byKey.put(entry.asTitle().key, entry) == null) movies += entry
        page = 1; total = fresh.totalItems; pageSize = fresh.pageSize; lastPageCount = fresh.movies.size
        if (drillStack.isNotEmpty()) return
        if (movies.isEmpty()) {
            rowAdapter.submitList(emptyList())
            selectMovie(null)
            showTopEmpty(); updateCountStatus()
            return
        }
        hideEmpty(); rowAdapter.submitList(titleRows()); updateCountStatus()
        // The toggled title was the selection and just left the list:
        // land the album card on the nearest remaining row.
        if (selectedMovie == null || movies.none { it.id == selectedMovie?.id }) {
            selectMovie(movies[minOf(removedIndex.coerceAtLeast(0), movies.lastIndex)])
        }
    }
    private fun updateBreadcrumb() {
        val parts = mutableListOf<String>()
        selectedCategory?.title?.takeIf { it.isNotBlank() }?.let { parts += it }
        // The portal's header path shows the quoted search at the top
        // level and drops it once a drill level opens; mirror that.
        if (drillStack.isEmpty() && searchQuery.isNotBlank()) parts += "\"$searchQuery\""
        if (drillStack.isNotEmpty()) {
            drillMovie?.name?.takeIf { it.isNotBlank() }?.let { parts += it }
            parts += drillStack.drop(1).mapNotNull { it.crumb }
        }
        breadcrumb.text = parts.joinToString(" · ")
        breadcrumb.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
    }
    /** Shows one drill level's rows and moves focus to its first row. */
    private fun showLevel(level: DrillLevel) {
        hideEmpty()
        rowAdapter.submitList(level.rows.toList()) {
            level.rows.firstOrNull()?.let { focusListTag(rowTag(it)) }
        }
        updateBreadcrumb()
    }
    private fun rowTag(row: VodRow): String = when (row) {
        is VodRow.TitleRow -> "title:${row.movie.asTitle().key}"
        is VodRow.DetailRow -> "vod-detail:${row.row.kind}:${row.row.id}:${row.row.seriesNumber}"
        is VodRow.FlatEpisodeRow -> "vod-flat:${row.movie.id}:${row.episode}"
    }
    private fun pushLevel(level: DrillLevel) {
        drillStack += level
        // Search belongs to the browse layer (the portal's search box
        // is a top-level control): entering a level cancels any pending
        // search typing, freezes the field on the active query, and
        // takes search out of the focus chain until Back returns to
        // the top level.
        searchJob?.cancel()
        resetFieldToQuery()
        updateSearchFocusability()
        showLevel(level)
    }
    /** Back from a drill level: restore the rows and focus of the level below (or the top-level list). */
    private fun popLevel() {
        if (drillStack.isEmpty()) return
        // Back also aborts a deeper level's first-page load still in
        // flight, so it cannot land afterwards and undo the pop; the
        // load id guard keeps the cancelled load's cleanup from
        // clearing a newer load's busy flag.
        if (detailBusy) { detailJob?.cancel(); detailBusy = false }
        val popped = drillStack.removeAt(drillStack.lastIndex)
        // Stop the popped level's background appends; the level below
        // restarts its own pump below if it still has pages coming.
        if (popped.pager?.done == false) pagerJob?.cancel()
        playError.visibility = View.GONE
        if (drillStack.isEmpty()) {
            drillMovie = null
            val rows = titleRows()
            rowAdapter.submitList(rows) { restoreLevelFocus(topFocusTag, rows) }
            updateCountStatus()
            if (movies.isEmpty()) showTopEmpty() else hideEmpty()
        } else {
            val level = drillStack.last()
            // An aborted load (above) never runs its status cleanup.
            status.text = ""
            rowAdapter.submitList(level.rows.toList()) { restoreLevelFocus(level.focusTag, level.rows) }
            // A level whose paging was interrupted by drilling deeper
            // picks up where it left off now that it is visible again.
            level.pager?.takeIf { !it.done }?.let { pumpPager(level) }
        }
        updateSearchFocusability()
        updateBreadcrumb()
    }
    /** Focus the row a level remembers, or its first row when the remembered tag is gone or stale. */
    private fun restoreLevelFocus(tag: String?, rows: List<VodRow>) {
        if (tag != null && focusListTag(tag)) return
        rows.firstOrNull()?.let { focusListTag(rowTag(it)) }
    }
    /** Scrolls the row carrying [tag] into view and focuses it once it is laid out, mirroring restoreFocus. False when no row carries the tag. */
    private fun focusListTag(tag: String): Boolean {
        val position = rowAdapter.currentList.indexOfFirst { rowTag(it) == tag }
        if (position < 0) return false
        list.scrollToPosition(position)
        val inputGeneration = a.focusInputGeneration
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (closed || a.focusInputGeneration != inputGeneration || !list.isShown) {
                    if (list.viewTreeObserver.isAlive) list.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
                val row = list.findViewHolderForAdapterPosition(position)?.itemView
                if (row != null && row.tag == tag) { list.viewTreeObserver.removeOnPreDrawListener(this); row.requestFocus() }
                return true
            }
        }
        list.viewTreeObserver.addOnPreDrawListener(listener); list.invalidate()
        return true
    }
    private fun onRowClick(row: VodRow) {
        when (row) {
            is VodRow.TitleRow -> startPlayback(row.movie)
            is VodRow.FlatEpisodeRow -> playMovie(row.movie, row.episode)
            is VodRow.DetailRow -> {
                val movie = drillMovie ?: return
                when (row.row.kind) {
                    VodDetailKind.SEASON -> loadEpisodes(movie, row.row)
                    VodDetailKind.EPISODE -> loadFiles(movie, row.row, drillStack.lastOrNull()?.seasonId ?: "0")
                    VodDetailKind.FILE -> playMovie(
                        movie.copy(id = row.row.id, command = row.row.command),
                        drillStack.lastOrNull()?.episodeNumber ?: 0,
                    )
                }
            }
        }
    }
    /**
     * Entry point for playing a list title, following the same branches
     * the portal's own client takes: play in place, pick from the row's
     * flat episode list, or walk the drill-down the server returns for
     * the show (seasons when it has them, episodes directly when it does
     * not). The picks happen in this list now, not in dialogs.
     */
    private fun startPlayback(movie: VodMovie) {
        if (playJob?.isActive == true) return
        // A drill level's first page is in flight: ignore the tap and let
        // the load land, exactly as the play-job guard did before
        // progressive paging. (Cancelling here would strand the drill:
        // the re-dispatched drillInto refuses on detailBusy, whose
        // clearing finally cannot run until this handler returns.)
        if (detailBusy) return
        // Defense in depth: while a drill level is open, starting over
        // would push a duplicate level. Title rows are not in the list
        // while drilling, so this only guards re-entry.
        if (drillStack.isNotEmpty()) return
        // A tap to play outranks background page warming, drill paging
        // and any search typing still inside its debounce.
        prefetchJob?.cancel(); detailJob?.cancel(); pagerJob?.cancel(); searchJob?.cancel()
        playError.visibility = View.GONE
        when (vodRowFlow(movie)) {
            VodRowFlow.PLAY -> playMovie(movie, 0)
            VodRowFlow.EPISODE_PICKER -> {
                drillMovie = movie
                pushLevel(DrillLevel(movie.series.map { VodRow.FlatEpisodeRow(movie, it) }.toMutableList()))
            }
            VodRowFlow.DRILL -> drillInto(movie)
        }
    }
    /**
     * Loads page 1 of one drill level and hands it to [onFirst] as soon
     * as it lands, so the level renders without waiting for its
     * remaining pages. [onFirst] receives the level's accumulator (page
     * 1 already added) and whether more pages may follow; it is a
     * suspend block inside the load job, so a step that must see further
     * pages before it can decide (an episode whose files have not
     * appeared yet) can keep paging there through the same accumulator.
     * Taps stay ignored ([detailBusy]) only until [onFirst] returns.
     * A page-1 failure goes to [onError]; nothing has rendered yet.
     */
    private fun startDetailLoad(
        movie: VodMovie,
        seasonId: String = "0",
        episodeId: String = "0",
        onError: (Exception) -> Unit,
        onFirst: suspend (VodDetailAccumulator, Boolean) -> Unit,
    ) {
        val category = selectedCategory ?: return
        // A drill begins here, not at pushLevel: pending search typing
        // is discarded now, so its debounce cannot fire mid-load and
        // abort the drill it raced.
        searchJob?.cancel(); resetFieldToQuery()
        detailJob?.cancel(); pagerJob?.cancel()
        val id = ++detailLoadId
        detailBusy = true
        val g = generation
        val acc = VodDetailAccumulator()
        detailJob = a.lifecycleScope.launch {
            try {
                val first = try {
                    m.repository.vodSeriesDetailPage(provider, drillCategoryId(), "*", movie.id, seasonId, episodeId, 1)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (!closed && g == generation && drillMovie?.id == movie.id) onError(e)
                    return@launch
                }
                ensureActive()
                if (closed || g != generation || drillMovie?.id != movie.id) return@launch
                val hasMore = acc.add(first) && StalkerClient.MAX_DETAIL_PAGES > 1
                onFirst(acc, hasMore)
            } finally {
                if (id == detailLoadId) detailBusy = false
            }
        }
    }
    /** Builds the pager for a level whose first page is already in [acc], or null when the level is complete. */
    private fun pagerFor(movie: VodMovie, seasonId: String, episodeId: String, kind: VodDetailKind, acc: VodDetailAccumulator, hasMore: Boolean, nextPage: Int = 2): DetailPager? =
        if (hasMore) DetailPager(movie.id, seasonId, episodeId, kind, acc, nextPage = nextPage, done = false) else null
    /** Pushes a portal-backed drill level built from its first page and starts appending its remaining pages. */
    private fun pushDetailLevel(rows: List<VodRow>, crumb: String?, seasonId: String, episodeNumber: Int, pager: DetailPager?) {
        val level = DrillLevel(rows.toMutableList(), crumb = crumb, seasonId = seasonId, episodeNumber = episodeNumber, pager = pager)
        pushLevel(level)
        pager?.let { pumpPager(level) }
    }
    /**
     * Fetches a pushed level's remaining pages one at a time, appending
     * rows of the level's kind as they land; only the visible (top)
     * level's appends reach the adapter. A failed page ends the level's
     * paging quietly — the rows already shown stay usable, the same
     * contract as movie-list prefetch.
     */
    private fun pumpPager(level: DrillLevel) {
        val pager = level.pager ?: return
        if (pager.done || closed) return
        val category = selectedCategory ?: return
        // The pump runs in its own job: pushDetailLevel calls this from
        // inside the first-page load job, and cancelling that job from
        // here would silently kill any step the load takes after the push.
        pagerJob?.cancel()
        val g = generation
        pagerJob = a.lifecycleScope.launch {
            while (!pager.done) {
                if (closed || g != generation || drillMovie?.id != pager.movieId || drillStack.none { it === level }) break
                val result = try {
                    m.repository.vodSeriesDetailPage(provider, drillCategoryId(), "*", pager.movieId, pager.seasonId, pager.episodeId, pager.nextPage)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { pager.done = true; break }
                val before = pager.acc.rows.size
                val hasMore = pager.acc.add(result)
                pager.nextPage++
                if (!hasMore || pager.nextPage > StalkerClient.MAX_DETAIL_PAGES) pager.done = true
                val fresh = pager.acc.rows.drop(before).filter { it.kind == pager.kind }
                if (fresh.isNotEmpty()) {
                    level.rows += fresh.map { VodRow.DetailRow(it) }
                    if (drillStack.lastOrNull() === level) rowAdapter.submitList(level.rows.toList())
                }
            }
            if (pager.done) level.pager = null
        }
    }
    /**
     * File step of a drill: when the level is complete and holds exactly
     * one file, the file plays at once (the portal client does the same)
     * through [launchWatch] directly — this runs inside a load job, so
     * re-entering the guarded [playMovie] would silently do nothing.
     * Otherwise the files become a drill level whose rows play through
     * the guarded entry, and any remaining pages append to it. The
     * file's own command is what plays, with the episode number passed
     * along for portals that remap it.
     */
    private suspend fun openFiles(movie: VodMovie, files: List<VodDetailRow>, acc: VodDetailAccumulator, hasMore: Boolean, crumb: String?, episode: Int, seasonId: String, episodeId: String, nextPage: Int = 2) {
        if (!hasMore && files.size == 1) {
            val file = files.single()
            launchWatch(movie.copy(id = file.id, command = file.command), episode)
            return
        }
        pushDetailLevel(
            files.map { VodRow.DetailRow(it) },
            crumb = crumb,
            seasonId = seasonId,
            episodeNumber = episode,
            pager = pagerFor(movie, seasonId, episodeId, VodDetailKind.FILE, acc, hasMore, nextPage),
        )
    }
    private fun drillInto(movie: VodMovie) {
        if (playJob?.isActive == true || detailBusy) return
        selectedCategory ?: return
        drillMovie = movie
        status.text = "Loading…"
        startDetailLoad(movie, onError = { e ->
            status.text = ""; updateCountStatusIfTop(); showPlayError(e)
        }) { acc, hasMore ->
            updateCountStatusIfTop()
            val rows = acc.rows
            val seasons = rows.filter { it.kind == VodDetailKind.SEASON }
            val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
            val files = rows.filter { it.kind == VodDetailKind.FILE }
            when {
                seasons.isNotEmpty() -> pushDetailLevel(
                    seasons.map { VodRow.DetailRow(it) }, crumb = null, seasonId = "0", episodeNumber = 0,
                    pager = pagerFor(movie, "0", "0", VodDetailKind.SEASON, acc, hasMore))
                episodes.isNotEmpty() -> pushDetailLevel(
                    episodes.map { VodRow.DetailRow(it) }, crumb = null, seasonId = "0", episodeNumber = 0,
                    pager = pagerFor(movie, "0", "0", VodDetailKind.EPISODE, acc, hasMore))
                files.isNotEmpty() -> openFiles(movie, files, acc, hasMore, crumb = null, episode = 0, seasonId = "0", episodeId = "0")
                movie.series.isNotEmpty() -> pushLevel(DrillLevel(movie.series.map { VodRow.FlatEpisodeRow(movie, it) }.toMutableList()))
                else -> launchWatch(movie, 0)
            }
        }
    }
    private fun loadEpisodes(movie: VodMovie, season: VodDetailRow) {
        if (closed || playJob?.isActive == true || detailBusy) return
        selectedCategory ?: return
        status.text = "Loading…"
        startDetailLoad(movie, seasonId = season.id, onError = { e ->
            status.text = ""; showPlayError(e)
        }) { acc, hasMore ->
            status.text = ""
            val rows = acc.rows
            val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
            val files = rows.filter { it.kind == VodDetailKind.FILE }
            when {
                episodes.isNotEmpty() -> pushDetailLevel(
                    episodes.map { VodRow.DetailRow(it) }, crumb = season.name, seasonId = season.id, episodeNumber = 0,
                    pager = pagerFor(movie, season.id, "0", VodDetailKind.EPISODE, acc, hasMore))
                files.isNotEmpty() -> openFiles(movie, files, acc, hasMore, crumb = season.name, episode = 0, seasonId = season.id, episodeId = "0")
                else -> launchWatch(movie, 0)
            }
        }
    }
    private fun loadFiles(movie: VodMovie, episode: VodDetailRow, seasonId: String) {
        if (closed || playJob?.isActive == true || detailBusy) return
        val category = selectedCategory ?: return
        val g = generation
        status.text = "Loading…"
        startDetailLoad(movie, seasonId = seasonId, episodeId = episode.id, onError = { e ->
            status.text = ""; showPlayError(e)
        }) { acc, hasMore ->
            status.text = ""
            var files = acc.rows.filter { it.kind == VodDetailKind.FILE }
            var more = hasMore
            var page = 2
            var failure: Exception? = null
            // The episode's files may sit past page 1 on a portal whose
            // early pages parse to no file rows; keep paging — bounded
            // by the accumulator's stops, so a portal repeating pages
            // resolves in a couple of fetches — until a file appears or
            // the level ends, then decide exactly as a complete load did.
            while (files.isEmpty() && more) {
                val result = try {
                    m.repository.vodSeriesDetailPage(provider, drillCategoryId(), "*", movie.id, seasonId, episode.id, page)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failure = e; break }
                if (closed || g != generation || drillMovie?.id != movie.id) return@startDetailLoad
                more = acc.add(result) && page < StalkerClient.MAX_DETAIL_PAGES
                page++
                files = acc.rows.filter { it.kind == VodDetailKind.FILE }
            }
            // Direct play is only for a level that truly has no files; a
            // fetch failure mid-loop surfaces like a page-1 failure does.
            if (files.isNotEmpty()) openFiles(movie, files, acc, more, crumb = episode.name, episode = episode.seriesNumber, seasonId = seasonId, episodeId = episode.id, nextPage = page)
            else if (failure != null) { status.text = ""; showPlayError(failure) }
            else launchWatch(movie, episode.seriesNumber)
        }
    }
    private fun updateCountStatusIfTop() { if (drillStack.isEmpty()) updateCountStatus() }
    /** Guarded entry for plays started outside a play job (row clicks). Steps already inside a job call [launchWatch] instead. */
    private fun playMovie(movie: VodMovie, episode: Int) {
        if (closed || playJob?.isActive == true) return
        prefetchJob?.cancel(); detailJob?.cancel(); pagerJob?.cancel(); searchJob?.cancel()
        playError.visibility = View.GONE
        playJob = a.lifecycleScope.launch { launchWatch(movie, episode) }
    }
    /** Resolves the portal link for one concrete play and opens the player; the terminal step of every playback path. */
    private suspend fun launchWatch(movie: VodMovie, episode: Int) {
        try {
            val watch = m.repository.vodWatch(provider, movie, episode)
            currentCoroutineContext().ensureActive()
            if (!closed) m.open(Route.Player(watch))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { showPlayError(e) }
    }
    private fun showPlayError(e: Exception) {
        if (!closed) {
            playError.text = (e as? UserMessage)?.message ?: "Couldn't play this title. Try again."
            playError.visibility = View.VISIBLE
        }
    }
    private fun showEmpty(title: String, message: String = "", action: String? = null, busy: Boolean = false, run: () -> Unit = {}) {
        empty.visibility = View.VISIBLE; list.visibility = View.INVISIBLE
        emptyTitle.text = title; emptyMessage.text = message; emptyMessage.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        emptyProgress.visibility = if (busy) View.VISIBLE else View.GONE
        emptyAction.visibility = if (action == null) View.GONE else View.VISIBLE
        if (action != null) { emptyAction.text = action; emptyAction.contentDescription = action; emptyAction.setOnClickListener { run() } }
    }
    private fun hideEmpty() { empty.visibility = View.GONE; list.visibility = View.VISIBLE }
    override fun update() {}
    override fun focusTarget(): View? {
        // Live's order for the empty states: nothing while busy, the
        // state's own action when it has one, then — for a search
        // showing no results — the field, where the user needs to be.
        if (empty.isShown) {
            if (emptyProgress.isShown) return null
            emptyAction.takeIf { it.isShown }?.let { return it }
            if (searchQuery.isNotBlank()) return searchInput
        }
        if (categoryAdapter.itemCount > 0) categories.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        if (rowAdapter.itemCount > 0) list.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        return emptyAction.takeIf { it.isShown }
    }
    override fun restoreFocus(tag: String, parentTag: String?): Boolean {
        if (tag == "field:Search") return searchInput.isShown && searchInput.requestFocus()
        if (tag == "button:VOD options") return options.isShown && options.requestFocus()
        if (tag == "button:Clear movie search") return clearSearch.isShown && clearSearch.requestFocus()
        // The button's tag keeps its creation-time description, so it
        // stays "button:Add to favorites" even in the Favorited state.
        if (tag == "button:Add to favorites") return favoriteButton.isShown && favoriteButton.requestFocus()
        val targetList: RecyclerView
        val position: Int
        when {
            tag.startsWith("vod-category:") -> { targetList = categories; position = categoryAdapter.currentList.indexOfFirst { "vod-category:${it.id}" == tag } }
            tag.startsWith("title:") -> { targetList = list; position = rowAdapter.currentList.indexOfFirst { (it as? VodRow.TitleRow)?.let { r -> "title:${r.movie.asTitle().key}" } == tag } }
            tag.startsWith("vod-detail:") || tag.startsWith("vod-flat:") -> { targetList = list; position = rowAdapter.currentList.indexOfFirst { rowTag(it) == tag } }
            else -> return false
        }
        if (position < 0) return false
        targetList.scrollToPosition(position)
        val inputGeneration = a.focusInputGeneration
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (closed || a.focusInputGeneration != inputGeneration || !targetList.isShown) {
                    if (targetList.viewTreeObserver.isAlive) targetList.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
                val row = targetList.findViewHolderForAdapterPosition(position)?.itemView
                if (row != null && row.tag == tag) { targetList.viewTreeObserver.removeOnPreDrawListener(this); row.requestFocus() }
                return true
            }
        }
        targetList.viewTreeObserver.addOnPreDrawListener(listener); targetList.invalidate()
        return true
    }
    override fun saveState(): Parcelable = Bundle().apply {
        putString("category", selectedCategory?.id)
        putString("query", searchQuery)
        putInt("pages", page.coerceAtLeast(1))
        putString("movie", selectedMovie?.id)
        putParcelable("list", list.layoutManager?.onSaveInstanceState())
    }
    @Suppress("DEPRECATION") override fun restoreState(state: Parcelable?) {
        if (state is Bundle) {
            restoredCategoryId = state.getString("category")
            restoredQuery = state.getString("query")
            restoredPages = state.getInt("pages", 1).coerceIn(1, 50)
            restoredMovieId = state.getString("movie")
            restoredListState = state.getParcelable("list")
        }
    }
    override fun close() {
        closed = true; generation++; browseJob?.cancel(); searchJob?.cancel(); playJob?.cancel(); detailJob?.cancel(); pagerJob?.cancel(); prefetchJob?.cancel()
        categoryDialog?.dismiss()
        categories.adapter = null; list.adapter = null
    }

    /**
     * One browse-list row: small cover at the left for titles, then the
     * name in large text over one secondary line (year · genres, with a
     * plain "Series" marker for shows; the kind word for drill rows).
     * Focus is the app's unmissable treatment — raised fill with a white
     * stroke — sized for viewers reading from across the room.
     */
    private class VodListRow(private val a: MainActivity) : LinearLayout(a) {
        private val thumb = ImageView(a).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = a.round(PANEL, radius = ThemeState.current.cardRadiusDp)
        }
        private val name = a.text("", ThemeState.current.vodRowTitleSp, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; focusAwareText() }
        private val meta = a.text("", 13f, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; focusAwareText(muted = true) }
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; pad(8)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true
            layoutParams = RecyclerView.LayoutParams(-1, a.dp(88)).apply { bottomMargin = a.dp(ThemeState.current.listGapDp) }
            background = a.listFocusBackground(ThemeState.current.selectedFill, Color.TRANSPARENT)
            addView(thumb, LayoutParams(a.dp(THUMB_WIDTH_DP), a.dp(THUMB_HEIGHT_DP)).apply { marginEnd = a.dp(14) })
            addView(a.column().apply { setDuplicateParentStateEnabled(true); add(name); gap(5); add(meta) }, LayoutParams(0, -2, 1f))
        }
        fun bind(row: VodRow) {
            when (row) {
                is VodRow.TitleRow -> {
                    val movie = row.movie
                    tag = "title:${movie.asTitle().key}"
                    contentDescription = movie.name
                    thumb.visibility = View.VISIBLE
                    name.text = movie.name
                    meta.text = listOf(if (row.fav) "Favorite" else null, if (movie.isSeries) "Series" else null, movie.year, movie.genres)
                        .filter { !it.isNullOrBlank() }.joinToString(" · ")
                    a.artwork.show(thumb, a.model.repository.artwork(movie.poster), a.dp(THUMB_WIDTH_DP), a.dp(THUMB_HEIGHT_DP))
                }
                is VodRow.DetailRow -> {
                    tag = "vod-detail:${row.row.kind}:${row.row.id}:${row.row.seriesNumber}"
                    contentDescription = row.row.name
                    thumb.visibility = View.GONE
                    name.text = row.row.name
                    meta.text = when (row.row.kind) {
                        VodDetailKind.SEASON -> "Season"
                        VodDetailKind.EPISODE -> "Episode"
                        VodDetailKind.FILE -> "File"
                    }
                    releaseThumb()
                }
                is VodRow.FlatEpisodeRow -> {
                    tag = "vod-flat:${row.movie.id}:${row.episode}"
                    contentDescription = "Episode ${row.episode}"
                    thumb.visibility = View.GONE
                    name.text = "Episode ${row.episode}"
                    meta.text = "Episode"
                    releaseThumb()
                }
            }
        }
        private fun releaseThumb() { thumb.dispose(); thumb.setImageDrawable(null); thumb.tag = null }
        fun release() { releaseThumb() }
    }

    private companion object {
        const val THUMB_WIDTH_DP = 52
        const val THUMB_HEIGHT_DP = 72
        const val DETAIL_POSTER_WIDTH_DP = THUMB_WIDTH_DP * 3
        const val DETAIL_POSTER_HEIGHT_DP = THUMB_HEIGHT_DP * 3
        /** Id of the screen-level Favorites pseudo-category, backed by the local store; it is never sent anywhere. */
        const val FAVORITES_CATEGORY_ID = "favorites"
        /** Typing pause before a search fires; each search is a portal call, so it waits longer than Live's in-memory filter. */
        const val SEARCH_DEBOUNCE_MS = 400L
        /**
         * Pages prefetched past the highest loaded page: the highest loaded
         * page plus these warmed pages form a 3-page window in hand.
         */
        const val PREFETCH_AHEAD_PAGES = 2
        /** Portal-polite ceiling on simultaneous prefetch requests. */
        const val PREFETCH_CONCURRENCY = 2
    }
}
