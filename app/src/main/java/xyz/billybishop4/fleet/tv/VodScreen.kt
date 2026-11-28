package xyz.billybishop4.fleet.tv

import android.graphics.Color
import android.os.Bundle
import android.os.Parcelable
import android.view.*
import android.widget.*
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.*
import kotlinx.coroutines.*

/**
 * Portal VOD (movies) for one Stalker provider: categories and genres on the
 * left, a poster grid in the middle, and a detail pane whose Play hands the
 * resolved Watch to the shared player. The screen loads through the
 * repository itself; paging appends as the grid nears its end. Browse state
 * (category, genre, loaded pages, selection, grid scroll) is saved so
 * returning from the player lands where the user left off.
 */
internal class VodScreen(private val a: MainActivity, private val provider: Provider) : NativeScreen {
    private val m = a.model
    override val view = a.column()
    private val status = a.text("", 12f, MUTED)
    private val categories = recyclerView("vod-categories")
    private val genres = recyclerView("vod-genres")
    private val grid = recyclerView("vod-grid")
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
    private val detailHint = a.text("Select a movie to see details. Press OK again to play.", 13f, MUTED)
    private val playError = a.text("", 12f, 0xFFFFC4C4.toInt()).apply { visibility = View.GONE }
    private val play = a.action("Play", "Play movie", prominent = true) { selectedMovie?.let(::playMovie) }.apply { visibility = View.GONE }
    private var closed = false
    private var browseJob: Job? = null
    private var playJob: Job? = null
    private var generation = 0
    private var selectedCategory: VodCategory? = null
    private var selectedGenreId = "*"
    private var selectedMovie: VodMovie? = null
    private var genresFailed = false
    private val movies = mutableListOf<VodMovie>()
    private val byKey = HashMap<String, VodMovie>()
    private var page = 0
    private var total = 0
    private var pageSize = 0
    private var lastPageCount = 0
    private var loadingPage = false
    private var loadId = 0
    private var restoredCategoryId: String? = null
    private var restoredGenreId: String? = null
    private var restoredPages = 1
    private var restoredMovieId: String? = null
    private var restoredGridState: Parcelable? = null

    private val categoryAdapter = NativeAdapter<VodCategory>({ "cat:${it.id}" }, { _, _ -> navButton(-1) }, { v, item, _ ->
        (v as Button).apply {
            text = item.title; tag = "vod-category:${item.id}"; contentDescription = item.title
            isSelected = item.id == selectedCategory?.id
            setOnClickListener { selectCategory(item) }
        }
    })
    private val genreAdapter = NativeAdapter<VodCategory>({ "genre:${it.id}" }, { _, _ -> navButton(-2) }, { v, item, _ ->
        (v as Button).apply {
            text = item.title; tag = "vod-genre:${item.id}"; contentDescription = item.title
            isSelected = item.id == selectedGenreId
            setOnClickListener { selectGenre(item) }
        }
    })
    private val movieAdapter = NativeAdapter<VodMovie>({ it.id }, { parent, _ ->
        PosterCard(parent.context, a.artwork, m, 120, false)
    }, { v, movie, _ ->
        (v as PosterCard).bind(movie.asTitle()) { title ->
            byKey[title.key]?.let { if (it.id == selectedMovie?.id) playMovie(it) else selectMovie(it) }
        }
    }, recycle = { (it as PosterCard).release() })

    init {
        view.add(a.row().apply {
            addView(a.text("${provider.name} · VOD", 22f, bold = true).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(status)
        }); view.gap(14)
        val body = a.row().apply { gravity = Gravity.TOP }
        val categoryPane = a.column().apply {
            add(a.text("Categories", 11f, MUTED)); gap(12)
            categories.adapter = categoryAdapter; categories.layoutManager = LinearLayoutManager(a)
            addView(categories, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val browsePane = a.column().apply {
            genres.adapter = genreAdapter
            genres.layoutManager = LinearLayoutManager(a, RecyclerView.HORIZONTAL, false)
            addView(genres, LinearLayout.LayoutParams(-1, a.dp(46)))
            gap(8)
            empty.add(emptyProgress, width = a.dp(28), height = a.dp(28)); empty.gap(10)
            empty.add(emptyTitle); empty.gap(8); empty.add(emptyMessage); empty.gap(10); empty.add(emptyAction, width = -2)
            val lists = FrameLayout(a).apply {
                grid.adapter = movieAdapter
                grid.layoutManager = GridLayoutManager(a, 4)
                addView(grid, FrameLayout.LayoutParams(-1, -1))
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
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val manager = recyclerView.layoutManager as? GridLayoutManager ?: return
                if (manager.findLastVisibleItemPosition() >= movieAdapter.itemCount - 6) loadNextPage()
            }
        })
        loadCategories()
    }

    private fun recyclerView(tag: String) = RecyclerView(a).apply { this.tag = tag; tune(6) }
    /** Category/genre list button in the same style as the Live TV group list. */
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
        selectedCategory = category; selectedGenreId = "*"
        for (i in 0 until categories.childCount) (categories.getChildAt(i) as? Button)?.let {
            it.isSelected = it.tag == "vod-category:${category.id}"
        }
        val g = ++generation
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            var failed = false
            val fetched = try { m.repository.vodGenres(provider, category.id) } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true; emptyList() }
            ensureActive(); if (closed || g != generation) return@launch
            genresFailed = failed
            val all = listOf(VodCategory("*", "All genres")) + fetched.filter { it.id != "*" }
            if (restore) restoredGenreId?.takeIf { id -> all.any { it.id == id } }?.let { selectedGenreId = it }
            genreAdapter.submitList(all)
            if (restore) {
                val pages = restoredPages; val movieId = restoredMovieId; val gridState = restoredGridState
                restoredCategoryId = null; restoredGenreId = null; restoredMovieId = null; restoredGridState = null; restoredPages = 1
                restorePages(g, pages, movieId, gridState)
            } else loadFirstPage(g)
        }
    }
    private fun selectGenre(genre: VodCategory) {
        if (closed || genre.id == selectedGenreId) return
        selectedGenreId = genre.id
        for (i in 0 until genres.childCount) (genres.getChildAt(i) as? Button)?.let {
            it.isSelected = it.tag == "vod-genre:${genre.id}"
        }
        loadFirstPage(++generation)
    }
    private fun loadFirstPage(g: Int) {
        // Invalidate any in-flight page load so its completion cannot clear
        // the new load's flag or append stale rows.
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; lastPageCount = 0
        movieAdapter.submitList(emptyList())
        selectMovie(null)
        loadPage(1, g)
    }
    /** Reloads pages 1..upto in one job after a state restore, then re-applies scroll and selection. */
    private fun restorePages(g: Int, upto: Int, movieId: String?, gridState: Parcelable?) {
        val category = selectedCategory ?: return
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; lastPageCount = 0
        movieAdapter.submitList(emptyList())
        selectMovie(null)
        val id = ++loadId
        loadingPage = true
        showEmpty("Loading movies…", busy = true); status.text = "Loading…"
        browseJob?.cancel()
        browseJob = a.lifecycleScope.launch {
            try {
                for (n in 1..upto.coerceIn(1, 50)) {
                    val result = m.repository.vodMovies(provider, category.id, selectedGenreId, n)
                    ensureActive(); if (closed || g != generation) return@launch
                    applyPage(result, n)
                    if (result.movies.isEmpty()) break
                }
                gridState?.let { grid.layoutManager?.onRestoreInstanceState(it) }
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
                val result = m.repository.vodMovies(provider, category.id, selectedGenreId, next)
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
    private fun applyPage(result: VodPage, next: Int) {
        page = next; total = result.totalItems; pageSize = result.pageSize; lastPageCount = result.movies.size
        for (movie in result.movies) if (byKey.put(movie.asTitle().key, movie) == null) movies += movie
        movieAdapter.submitList(movies.toList())
        val count = when {
            total > movies.size -> "${movies.size} of $total movies"
            movies.isNotEmpty() -> "${movies.size} ${if (movies.size == 1) "movie" else "movies"}"
            else -> ""
        }
        status.text = if (next == 1 && genresFailed && count.isNotEmpty()) "Genres couldn't load · $count" else count
        if (movies.isEmpty()) showEmpty("No movies here", "This category has no movies to show.")
        else hideEmpty()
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
        detailMeta.text = listOf(movie.year, movie.rating.takeIf { it.isNotBlank() }?.let { "★ $it" }, movie.duration.takeIf { it.isNotBlank() }?.let { "$it min" })
            .filter { !it.isNullOrBlank() }.joinToString(" · ")
        detailGenres.text = movie.genres
        detailDescription.text = movie.description
        a.artwork.show(detailPoster, m.repository.artwork(movie.poster), a.dp(200), a.dp(250))
        play.visibility = View.VISIBLE; detailHint.visibility = View.GONE
    }
    private fun playMovie(movie: VodMovie) {
        if (playJob?.isActive == true) return
        playError.visibility = View.GONE
        playJob = a.lifecycleScope.launch {
            try {
                val watch = m.repository.vodWatch(provider, movie)
                ensureActive(); if (!closed) m.open(Route.Player(watch))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!closed) {
                    playError.text = (e as? UserMessage)?.message ?: "Couldn't play this movie. Try again."
                    playError.visibility = View.VISIBLE
                }
            }
        }
    }
    private fun showEmpty(title: String, message: String = "", action: String? = null, busy: Boolean = false, run: () -> Unit = {}) {
        empty.visibility = View.VISIBLE; grid.visibility = View.INVISIBLE
        emptyTitle.text = title; emptyMessage.text = message; emptyMessage.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        emptyProgress.visibility = if (busy) View.VISIBLE else View.GONE
        emptyAction.visibility = if (action == null) View.GONE else View.VISIBLE
        if (action != null) { emptyAction.text = action; emptyAction.contentDescription = action; emptyAction.setOnClickListener { run() } }
    }
    private fun hideEmpty() { empty.visibility = View.GONE; grid.visibility = View.VISIBLE }
    override fun update() {}
    override fun focusTarget(): View? {
        if (categoryAdapter.itemCount > 0) categories.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        if (movieAdapter.itemCount > 0) grid.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        return emptyAction.takeIf { it.isShown }
    }
    override fun restoreFocus(tag: String, parentTag: String?): Boolean {
        val list: RecyclerView
        val position: Int
        when {
            tag.startsWith("vod-category:") -> { list = categories; position = categoryAdapter.currentList.indexOfFirst { "vod-category:${it.id}" == tag } }
            tag.startsWith("vod-genre:") -> { list = genres; position = genreAdapter.currentList.indexOfFirst { "vod-genre:${it.id}" == tag } }
            tag.startsWith("title:") -> { list = grid; position = movieAdapter.currentList.indexOfFirst { "title:${it.asTitle().key}" == tag } }
            else -> return false
        }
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
    override fun saveState(): Parcelable = Bundle().apply {
        putString("category", selectedCategory?.id)
        putString("genre", selectedGenreId)
        putInt("pages", page.coerceAtLeast(1))
        putString("movie", selectedMovie?.id)
        putParcelable("grid", grid.layoutManager?.onSaveInstanceState())
    }
    @Suppress("DEPRECATION") override fun restoreState(state: Parcelable?) {
        if (state is Bundle) {
            restoredCategoryId = state.getString("category")
            restoredGenreId = state.getString("genre")
            restoredPages = state.getInt("pages", 1).coerceIn(1, 50)
            restoredMovieId = state.getString("movie")
            restoredGridState = state.getParcelable("grid")
        }
    }
    override fun close() {
        closed = true; generation++; browseJob?.cancel(); playJob?.cancel()
        categories.adapter = null; genres.adapter = null; grid.adapter = null
    }
}
