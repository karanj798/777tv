package xyz.billybishop4.fleet.tv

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
 * title, description, Play). The list mixes movies and shows the way the
 * portal's own list does; selecting a show walks the portal's drill-down
 * (season, then episode, then file — or a flat episode list when the row
 * carries one) in the same list, with Back climbing out one level at a
 * time, before anything plays. There is no genre filter: a category
 * opens straight into its full list. The screen loads through the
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
    private val list = recyclerView("vod-list")
    private val empty = a.column().apply { gravity = Gravity.CENTER; pad(12); visibility = View.GONE }
    private val emptyProgress = ProgressBar(a).apply { isIndeterminate = true; visibility = View.GONE }
    private val emptyTitle = a.text("", 15f, bold = true).apply { gravity = Gravity.CENTER }
    private val emptyMessage = a.text("", 12f, MUTED).apply { gravity = Gravity.CENTER }
    private val emptyAction = a.action("", "VOD recovery") {}.quiet().apply { visibility = View.GONE }
    private val detailPoster = ImageView(a).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = a.round(PANEL)
    }
    private val detailName = a.text("", 18f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val detailMeta = a.text("", 13f, MUTED)
    private val detailGenres = a.text("", 12f, MUTED).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val detailDescription = a.text("", 13f)
    private val detailHint = a.text("Select a movie to see details.", 13f, MUTED)
    private val playError = a.text("", 12f, 0xFFFFC4C4.toInt()).apply { visibility = View.GONE }
    private val play = a.action("Play", "Play movie", prominent = true) { selectedMovie?.let(::startPlayback) }.apply { visibility = View.GONE }
    private var closed = false
    private var browseJob: Job? = null
    private var playJob: Job? = null
    private var prefetchJob: Job? = null
    private var generation = 0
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
    private var restoredPages = 1
    private var restoredMovieId: String? = null
    private var restoredListState: Parcelable? = null

    /** One row of the browse list: a top-level title, one drill-down row, or one entry of a show's flat episode list. */
    private sealed interface VodRow {
        data class TitleRow(val movie: VodMovie) : VodRow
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
        val rows: List<VodRow>,
        val crumb: String? = null,
        val seasonId: String = "0",
        val episodeNumber: Int = 0,
        var focusTag: String? = null,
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
        view.add(a.row().apply {
            addView(a.text("${provider.name} · VOD", 22f, bold = true).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(status)
        }); view.gap(8)
        view.add(breadcrumb); view.gap(10)
        val body = a.row().apply { gravity = Gravity.TOP }
        val categoryPane = a.column().apply {
            add(a.text("Categories", 11f, MUTED)); gap(12)
            categories.adapter = categoryAdapter; categories.layoutManager = LinearLayoutManager(a)
            addView(categories, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val browsePane = a.column().apply {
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
            add(detailPoster, height = a.dp(250)); gap(10)
            add(detailName); gap(6); add(detailMeta); gap(4); add(detailGenres); gap(8)
            addView(ScrollView(a).apply { isFocusable = false; addView(detailDescription) }, LinearLayout.LayoutParams(-1, 0, 1f))
            gap(10); add(playError); gap(6); add(play, width = -2); add(detailHint)
        }
        fun pane(v: View, weight: Float, gap: Int) {
            body.addView(v, LinearLayout.LayoutParams(0, -1, weight).apply { marginEnd = a.dp(gap) })
        }
        pane(categoryPane, .18f, 14); pane(browsePane, .52f, 18); pane(detailPane, .30f, 0)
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
        layoutParams = RecyclerView.LayoutParams(width, a.dp(43)).apply { bottomMargin = a.dp(3); marginEnd = a.dp(6) }
        gravity = Gravity.START or Gravity.CENTER_VERTICAL; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END; textSize = 13f
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), a.round(RAISED, WHITE))
            addState(intArrayOf(android.R.attr.state_selected), a.round(PANEL))
            addState(intArrayOf(), a.round(Color.TRANSPARENT))
        }
    }

    private fun loadCategories() {
        val g = ++generation
        showEmpty("Loading VOD…", busy = true)
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            try {
                val result = m.repository.vodCategories(provider)
                ensureActive(); if (closed || g != generation) return@launch
                categoryAdapter.submitList(result)
                if (result.isEmpty()) showEmpty("No VOD on this provider", "This portal does not offer a movie library.")
                else {
                    val target = restoredCategoryId?.let { id -> result.firstOrNull { it.id == id } }
                    if (target != null) selectCategory(target, restore = true) else selectCategory(result.first())
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed && g == generation) showEmpty("Couldn't load VOD", (e as? UserMessage)?.message ?: "Check the provider or try again.", "Try again") { loadCategories() }
            }
        }
    }
    private fun selectCategory(category: VodCategory, restore: Boolean = false) {
        if (closed) return
        selectedCategory = category
        drillStack.clear(); drillMovie = null; topFocusTag = null
        play.isEnabled = true
        updateBreadcrumb()
        for (i in 0 until categories.childCount) (categories.getChildAt(i) as? Button)?.let {
            it.isSelected = it.tag == "vod-category:${category.id}"
        }
        val g = ++generation
        // One fetch per switch: page 1 of the category's full list. The
        // list renders the moment it lands.
        prefetchJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; pageSize = 0; lastPageCount = 0
        rowAdapter.submitList(emptyList())
        selectMovie(null)
        showEmpty("Loading movies…", busy = true); status.text = "Loading…"
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            try {
                val first = m.repository.vodMovies(provider, category.id, "*", 1)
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
                    val result = m.repository.vodMovies(provider, category.id, "*", n)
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
    private fun loadPage(next: Int, g: Int) {
        val category = selectedCategory ?: return
        if (loadingPage) return
        val id = ++loadId
        loadingPage = true
        if (next == 1) showEmpty("Loading movies…", busy = true)
        status.text = "Loading…"
        browseJob?.cancel()
        browseJob = a.lifecycleScope.launch {
            try {
                val result = m.repository.vodMovies(provider, category.id, "*", next)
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
        if (drillStack.isEmpty()) rowAdapter.submitList(movies.map { VodRow.TitleRow(it) })
        updateCountStatus()
        if (movies.isEmpty()) showEmpty("No movies here", "This category has no movies to show.")
        else hideEmpty()
        if (armPrefetch) armPrefetch()
    }
    private fun updateCountStatus() {
        status.text = when {
            total > movies.size -> "${movies.size} of $total movies"
            movies.isNotEmpty() -> "${movies.size} ${if (movies.size == 1) "movie" else "movies"}"
            else -> ""
        }
    }
    /**
     * Warms the repository page cache ahead of the list: a sliding window
     * of pages past the highest loaded one, at most [PREFETCH_CONCURRENCY]
     * in flight, only when the portal reported a usable total and page
     * size. Failures are silent (the page simply loads on demand later),
     * and the job is cancelled whenever the category changes, so prefetch
     * never crosses categories.
     */
    private fun armPrefetch() {
        if (closed) return
        val category = selectedCategory ?: return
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
                        try { m.repository.vodMovies(provider, category.id, "*", n) }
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
            a.artwork.show(detailPoster, "", a.dp(200), a.dp(250))
            play.visibility = View.GONE; detailHint.visibility = View.VISIBLE
            return
        }
        detailName.text = movie.name
        detailMeta.text = listOf(if (movie.isSeries) "Series" else null, movie.year, movie.rating.takeIf { it.isNotBlank() }?.let { "★ $it" }, movie.duration.takeIf { it.isNotBlank() }?.let { "$it min" })
            .filter { !it.isNullOrBlank() }.joinToString(" · ")
        detailGenres.text = movie.genres
        detailDescription.text = movie.description
        a.artwork.show(detailPoster, m.repository.artwork(movie.poster), a.dp(200), a.dp(250))
        play.visibility = View.VISIBLE; detailHint.visibility = View.GONE
    }
    private fun updateBreadcrumb() {
        val parts = mutableListOf<String>()
        selectedCategory?.title?.takeIf { it.isNotBlank() }?.let { parts += it }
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
        rowAdapter.submitList(level.rows) {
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
        // The album card stays up while drilling, but its Play button must
        // not re-enter startPlayback for the show and stack a duplicate
        // level; it re-enables when the last level pops.
        play.isEnabled = false
        showLevel(level)
    }
    /** Back from a drill level: restore the rows and focus of the level below (or the top-level list). */
    private fun popLevel() {
        if (drillStack.isEmpty()) return
        drillStack.removeAt(drillStack.lastIndex)
        playError.visibility = View.GONE
        play.isEnabled = drillStack.isEmpty()
        if (drillStack.isEmpty()) {
            drillMovie = null
            val rows = movies.map { VodRow.TitleRow(it) }
            rowAdapter.submitList(rows) { restoreLevelFocus(topFocusTag, rows) }
            updateCountStatus()
            if (movies.isEmpty()) showEmpty("No movies here", "This category has no movies to show.") else hideEmpty()
        } else {
            val level = drillStack.last()
            rowAdapter.submitList(level.rows) { restoreLevelFocus(level.focusTag, level.rows) }
        }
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
        // Defense in depth for the Play button: while a drill level is
        // open, starting over would push a duplicate level. Title rows
        // (the other caller) are not in the list while drilling.
        if (drillStack.isNotEmpty()) return
        // A tap to play outranks background page warming.
        prefetchJob?.cancel()
        playError.visibility = View.GONE
        when (vodRowFlow(movie)) {
            VodRowFlow.PLAY -> playMovie(movie, 0)
            VodRowFlow.EPISODE_PICKER -> {
                drillMovie = movie
                pushLevel(DrillLevel(movie.series.map { VodRow.FlatEpisodeRow(movie, it) }))
            }
            VodRowFlow.DRILL -> drillInto(movie)
        }
    }
    private fun drillInto(movie: VodMovie) {
        if (playJob?.isActive == true) return
        val category = selectedCategory ?: return
        drillMovie = movie
        val g = generation
        status.text = "Loading…"
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, category.id, "*", movie.id)
                ensureActive(); if (closed || g != generation || drillMovie?.id != movie.id) return@launch
                updateCountStatusIfTop()
                val seasons = rows.filter { it.kind == VodDetailKind.SEASON }
                val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                when {
                    seasons.isNotEmpty() -> pushLevel(DrillLevel(seasons.map { VodRow.DetailRow(it) }))
                    episodes.isNotEmpty() -> pushLevel(DrillLevel(episodes.map { VodRow.DetailRow(it) }))
                    files.isNotEmpty() -> pushFilesOrPlay(movie, files, crumb = null, episode = 0)
                    movie.series.isNotEmpty() -> pushLevel(DrillLevel(movie.series.map { VodRow.FlatEpisodeRow(movie, it) }))
                    else -> launchWatch(movie, 0)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = ""; updateCountStatusIfTop(); showPlayError(e) }
        }
    }
    private fun loadEpisodes(movie: VodMovie, season: VodDetailRow) {
        if (closed || playJob?.isActive == true) return
        val category = selectedCategory ?: return
        val g = generation
        status.text = "Loading…"
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, category.id, "*", movie.id, seasonId = season.id)
                ensureActive(); if (closed || g != generation || drillMovie?.id != movie.id) return@launch
                status.text = ""
                val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                when {
                    episodes.isNotEmpty() -> pushLevel(DrillLevel(episodes.map { VodRow.DetailRow(it) }, crumb = season.name, seasonId = season.id))
                    files.isNotEmpty() -> pushFilesOrPlay(movie, files, crumb = season.name, episode = 0)
                    else -> launchWatch(movie, 0)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = ""; showPlayError(e) }
        }
    }
    private fun loadFiles(movie: VodMovie, episode: VodDetailRow, seasonId: String) {
        if (closed || playJob?.isActive == true) return
        val category = selectedCategory ?: return
        val g = generation
        status.text = "Loading…"
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, category.id, "*", movie.id, seasonId = seasonId, episodeId = episode.id)
                ensureActive(); if (closed || g != generation || drillMovie?.id != movie.id) return@launch
                status.text = ""
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                if (files.isNotEmpty()) pushFilesOrPlay(movie, files, crumb = episode.name, episode = episode.seriesNumber)
                else launchWatch(movie, episode.seriesNumber)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = ""; showPlayError(e) }
        }
    }
    /**
     * File step reached from inside a play job: a single file plays at
     * once (the portal client does the same) through [launchWatch]
     * directly — re-entering the guarded [playMovie] from inside its own
     * job would silently do nothing. Several files become a drill level
     * whose rows play through the guarded entry. The file's own command
     * is what plays, with the episode number passed along for portals
     * that remap it.
     */
    private suspend fun pushFilesOrPlay(movie: VodMovie, files: List<VodDetailRow>, crumb: String?, episode: Int) {
        if (files.size == 1) {
            val file = files.single()
            launchWatch(movie.copy(id = file.id, command = file.command), episode)
            return
        }
        pushLevel(DrillLevel(files.map { VodRow.DetailRow(it) }, crumb = crumb, episodeNumber = episode))
    }
    private fun updateCountStatusIfTop() { if (drillStack.isEmpty()) updateCountStatus() }
    /** Guarded entry for plays started outside a play job (Play button, row clicks). Steps already inside a job call [launchWatch] instead. */
    private fun playMovie(movie: VodMovie, episode: Int) {
        if (closed || playJob?.isActive == true) return
        prefetchJob?.cancel()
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
        if (categoryAdapter.itemCount > 0) categories.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        if (rowAdapter.itemCount > 0) list.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        return emptyAction.takeIf { it.isShown }
    }
    override fun restoreFocus(tag: String, parentTag: String?): Boolean {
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
        putInt("pages", page.coerceAtLeast(1))
        putString("movie", selectedMovie?.id)
        putParcelable("list", list.layoutManager?.onSaveInstanceState())
    }
    @Suppress("DEPRECATION") override fun restoreState(state: Parcelable?) {
        if (state is Bundle) {
            restoredCategoryId = state.getString("category")
            restoredPages = state.getInt("pages", 1).coerceIn(1, 50)
            restoredMovieId = state.getString("movie")
            restoredListState = state.getParcelable("list")
        }
    }
    override fun close() {
        closed = true; generation++; browseJob?.cancel(); playJob?.cancel(); prefetchJob?.cancel()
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
            scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = a.round(PANEL)
        }
        private val name = a.text("", 17f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        private val meta = a.text("", 13f, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; pad(8)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true
            layoutParams = RecyclerView.LayoutParams(-1, a.dp(88)).apply { bottomMargin = a.dp(6) }
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), a.round(RAISED, WHITE))
                addState(intArrayOf(android.R.attr.state_selected), a.round(RAISED))
                addState(intArrayOf(), a.round(Color.TRANSPARENT))
            }
            addView(thumb, LayoutParams(a.dp(52), a.dp(72)).apply { marginEnd = a.dp(14) })
            addView(a.column().apply { add(name); gap(5); add(meta) }, LayoutParams(0, -2, 1f))
        }
        fun bind(row: VodRow) {
            when (row) {
                is VodRow.TitleRow -> {
                    val movie = row.movie
                    tag = "title:${movie.asTitle().key}"
                    contentDescription = movie.name
                    thumb.visibility = View.VISIBLE
                    name.text = movie.name
                    meta.text = listOf(if (movie.isSeries) "Series" else null, movie.year, movie.genres)
                        .filter { !it.isNullOrBlank() }.joinToString(" · ")
                    a.artwork.show(thumb, a.model.repository.artwork(movie.poster), a.dp(52), a.dp(72))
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
        /** Pages prefetched past the highest loaded page. */
        const val PREFETCH_AHEAD_PAGES = 8
        /** Portal-polite ceiling on simultaneous prefetch requests. */
        const val PREFETCH_CONCURRENCY = 2
    }
}
