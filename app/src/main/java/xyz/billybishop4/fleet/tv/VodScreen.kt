package xyz.billybishop4.fleet.tv

import android.graphics.Color
import android.os.Bundle
import android.os.Parcelable
import android.view.*
import android.widget.*
import android.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Portal VOD for one Stalker provider: categories and genres on the left, a
 * poster grid in the middle, and a detail pane whose Play hands the
 * resolved Watch to the shared player. The grid mixes movies and shows the
 * way the portal's own list does; selecting a show walks the portal's
 * drill-down (season, then episode, then file — or a flat episode list
 * when the row carries one) before anything plays. The screen loads
 * through the repository itself; paging appends as the grid nears its end
 * and known page counts are prefetched ahead in the background. Browse
 * state (category, genre, loaded pages, selection, grid scroll) is saved
 * so returning from the player lands where the user left off.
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
    private val play = a.action("Play", "Play movie", prominent = true) { selectedMovie?.let(::startPlayback) }.apply { visibility = View.GONE }
    private var closed = false
    private var browseJob: Job? = null
    private var playJob: Job? = null
    private var prefetchJob: Job? = null
    private var pickerDialog: AlertDialog? = null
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
    private data class BrowseContext(val categoryId: String, val genreId: String)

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
        val card = v as PosterCard
        card.bind(movie.asTitle()) { title ->
            byKey[title.key]?.let { if (it.id == selectedMovie?.id) startPlayback(it) else selectMovie(it) }
        }
        // Shows are marked in the grid with a small tag under the name; the
        // tag view is created once per card and recycled with it. It stays
        // in the layout (invisible) for movies so every card in a grid row
        // keeps the same height.
        val tag = (0 until card.childCount).map { card.getChildAt(it) }.firstOrNull { it.tag == "vod-series-tag" } as? TextView
        val label = tag ?: a.text("SERIES", 10f, MUTED, bold = true).apply { this.tag = "vod-series-tag" }
        if (label.parent == null) card.addView(label)
        label.visibility = if (movie.isSeries) View.VISIBLE else View.INVISIBLE
    }, recycle = { (it as PosterCard).release() })

    private val simpleView = if (m.preferences.simpleVodLayout) {
        SimpleVodView(a, provider, onBrowseChanged = {
            playJob?.cancel()
            pickerDialog?.dismiss()
            playError.visibility = View.GONE
        }) { entry -> startPlayback(entry.movie, BrowseContext(entry.categoryId, "*")) }
    } else null

    init {
        if (simpleView == null) buildPosterView()
        else {
            view.addView(simpleView.view, LinearLayout.LayoutParams(-1, 0, 1f))
            view.add(playError)
        }
    }

    private fun buildPosterView() {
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
        // Genres and page 1 load side by side over the client's shared
        // session (one login for the whole switch): the grid renders the
        // moment page 1 lands, and the genre row fills in when its own
        // call returns, so a slow genres call never holds up the posters.
        prefetchJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; pageSize = 0; lastPageCount = 0; genresFailed = false
        movieAdapter.submitList(emptyList())
        selectMovie(null)
        showEmpty("Loading movies…", busy = true); status.text = "Loading…"
        browseJob?.cancel(); browseJob = a.lifecycleScope.launch {
            val genresResult = async {
                try { m.repository.vodGenres(provider, category) to false }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList<VodCategory>() to true }
            }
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
            val (fetched, failed) = genresResult.await()
            ensureActive(); if (closed || g != generation) return@launch
            genresFailed = failed
            val all = listOf(VodCategory("*", "All genres")) + fetched.filter { it.id != "*" }
            genreAdapter.submitList(all)
            if (failed && movies.isNotEmpty()) status.text = "Genres couldn't load · ${status.text}"
            if (restore) {
                val wantedGenre = restoredGenreId
                val pages = restoredPages; val movieId = restoredMovieId; val gridState = restoredGridState
                restoredCategoryId = null; restoredGenreId = null; restoredMovieId = null; restoredGridState = null; restoredPages = 1
                if (wantedGenre != null && wantedGenre != "*" && all.any { it.id == wantedGenre }) selectedGenreId = wantedGenre
                // Page 1 above came from this same fetch or the page cache;
                // restorePages re-reads it from the cache, no new portal call.
                restorePages(g, pages, movieId, gridState)
            }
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
        prefetchJob?.cancel()
        loadId++; loadingPage = false
        movies.clear(); byKey.clear(); page = 0; total = 0; lastPageCount = 0
        movieAdapter.submitList(emptyList())
        selectMovie(null)
        loadPage(1, g)
    }
    /** Reloads pages 1..upto in one job after a state restore, then re-applies scroll and selection. */
    private fun restorePages(g: Int, upto: Int, movieId: String?, gridState: Parcelable?) {
        val category = selectedCategory ?: return
        prefetchJob?.cancel()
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
                    applyPage(result, n, armPrefetch = false)
                    if (result.movies.isEmpty()) break
                }
                armPrefetch()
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
    private fun applyPage(result: VodPage, next: Int, armPrefetch: Boolean = true) {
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
        if (armPrefetch) armPrefetch()
    }
    /**
     * Warms the repository page cache ahead of the grid: a sliding window of
     * pages past the highest loaded one, at most [PREFETCH_CONCURRENCY] in
     * flight, only when the portal reported a usable total and page size.
     * Failures are silent (the page simply loads on demand later), and the
     * job is cancelled whenever the category or genre changes, so prefetch
     * never crosses categories.
     */
    private fun armPrefetch() {
        if (closed) return
        val category = selectedCategory ?: return
        val count = vodPageCount(total, pageSize) ?: return
        val highest = page
        if (highest >= count) return
        val last = minOf(count, highest + PREFETCH_AHEAD_PAGES)
        val genreId = selectedGenreId
        prefetchJob?.cancel()
        prefetchJob = a.lifecycleScope.launch {
            val gate = Semaphore(PREFETCH_CONCURRENCY)
            val jobs = (highest + 1..last).map { n ->
                async {
                    gate.withPermit {
                        try { m.repository.vodMovies(provider, category.id, genreId, n) }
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
    /**
     * Entry point for playing a grid row, following the same branches the
     * portal's own client takes: play in place, pick from the row's flat
     * episode list, or walk the drill-down the server returns for the show
     * (seasons when it has them, episodes directly when it does not).
     */
    private fun startPlayback(
        movie: VodMovie,
        context: BrowseContext? = selectedCategory?.let { BrowseContext(it.id, selectedGenreId) },
    ) {
        if (playJob?.isActive == true) return
        // A tap to play outranks background page warming.
        prefetchJob?.cancel()
        playError.visibility = View.GONE
        when (vodRowFlow(movie)) {
            VodRowFlow.PLAY -> playMovie(movie, 0)
            VodRowFlow.EPISODE_PICKER -> pickFlatEpisode(movie)
            VodRowFlow.DRILL -> if (context != null) drillInto(movie, context)
        }
    }
    /** Shows one picker dialog and tracks it so close() can dismiss it; its callback fires after the launching job has finished. */
    private fun showPicker(title: String, labels: List<String>, onPick: (Int) -> Unit) {
        if (closed) return
        pickerDialog = AlertDialog.Builder(a).setTitle(title)
            .setItems(labels.toTypedArray()) { _, which -> onPick(which) }
            .setNegativeButton("Cancel", null)
            .show()
    }
    /** The flat episode picker for a row that carries its episode numbers inline. */
    private fun pickFlatEpisode(movie: VodMovie) {
        val episodes = movie.series
        if (episodes.isEmpty()) { playMovie(movie, 0); return }
        showPicker(movie.name, episodes.map { "Episode $it" }) { which -> playMovie(movie, episodes[which]) }
    }
    private fun drillInto(movie: VodMovie, context: BrowseContext) {
        if (playJob?.isActive == true) return
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, context.categoryId, context.genreId, movie.id)
                ensureActive(); if (closed) return@launch
                val seasons = rows.filter { it.kind == VodDetailKind.SEASON }
                val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                when {
                    seasons.isNotEmpty() -> pickSeason(movie, seasons, context)
                    episodes.isNotEmpty() -> pickEpisode(movie, episodes, "0", context)
                    files.isNotEmpty() -> pickFileInJob(movie, files, episode = 0)
                    movie.series.isNotEmpty() -> pickFlatEpisode(movie)
                    else -> launchWatch(movie, 0)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showPlayError(e) }
        }
    }
    private fun pickSeason(movie: VodMovie, seasons: List<VodDetailRow>, context: BrowseContext) {
        showPicker(movie.name, seasons.map { it.name }) { which -> loadEpisodes(movie, seasons[which], context) }
    }
    private fun loadEpisodes(movie: VodMovie, season: VodDetailRow, context: BrowseContext) {
        if (closed || playJob?.isActive == true) return
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, context.categoryId, context.genreId, movie.id, seasonId = season.id)
                ensureActive(); if (closed) return@launch
                val episodes = rows.filter { it.kind == VodDetailKind.EPISODE }
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                when {
                    episodes.isNotEmpty() -> pickEpisode(movie, episodes, season.id, context)
                    files.isNotEmpty() -> pickFileInJob(movie, files, episode = 0)
                    else -> launchWatch(movie, 0)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showPlayError(e) }
        }
    }
    private fun pickEpisode(movie: VodMovie, episodes: List<VodDetailRow>, seasonId: String, context: BrowseContext) {
        showPicker(movie.name, episodes.map { it.name }) { which -> loadFiles(movie, episodes[which], seasonId, context) }
    }
    private fun loadFiles(movie: VodMovie, episode: VodDetailRow, seasonId: String, context: BrowseContext) {
        if (closed || playJob?.isActive == true) return
        playJob = a.lifecycleScope.launch {
            try {
                val rows = m.repository.vodSeriesDetail(provider, context.categoryId, context.genreId, movie.id, seasonId = seasonId, episodeId = episode.id)
                ensureActive(); if (closed) return@launch
                val files = rows.filter { it.kind == VodDetailKind.FILE }
                if (files.isNotEmpty()) pickFileInJob(movie, files, episode.seriesNumber)
                else launchWatch(movie, episode.seriesNumber)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showPlayError(e) }
        }
    }
    /**
     * File step reached from inside a play job: a single file plays at once
     * (the portal client does the same) through [launchWatch] directly —
     * re-entering the guarded [playMovie] from inside its own job would
     * silently do nothing. Several files get a picker whose callback runs
     * after this job, through the guarded entry. The file's own command is
     * what plays, with the episode number passed along for portals that
     * remap it.
     */
    private suspend fun pickFileInJob(movie: VodMovie, files: List<VodDetailRow>, episode: Int) {
        if (files.size == 1) {
            val file = files.single()
            launchWatch(movie.copy(id = file.id, command = file.command), episode)
            return
        }
        showPicker(movie.name, files.map { it.name }) { which ->
            val file = files[which]
            playMovie(movie.copy(id = file.id, command = file.command), episode)
        }
    }
    /** Guarded entry for plays started outside a play job (Play button, picker callbacks). Steps already inside a job call [launchWatch] instead. */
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
        empty.visibility = View.VISIBLE; grid.visibility = View.INVISIBLE
        emptyTitle.text = title; emptyMessage.text = message; emptyMessage.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        emptyProgress.visibility = if (busy) View.VISIBLE else View.GONE
        emptyAction.visibility = if (action == null) View.GONE else View.VISIBLE
        if (action != null) { emptyAction.text = action; emptyAction.contentDescription = action; emptyAction.setOnClickListener { run() } }
    }
    private fun hideEmpty() { empty.visibility = View.GONE; grid.visibility = View.VISIBLE }
    override fun update() {}
    override fun focusTarget(): View? {
        if (simpleView != null) return simpleView.focusTarget()
        if (categoryAdapter.itemCount > 0) categories.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        if (movieAdapter.itemCount > 0) grid.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { it.isShown }?.let { return it }
        return emptyAction.takeIf { it.isShown }
    }
    override fun restoreFocus(tag: String, parentTag: String?): Boolean {
        if (simpleView != null) return simpleView.restoreFocus(tag, parentTag)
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
    override fun saveState(): Parcelable = simpleView?.saveState() ?: Bundle().apply {
        putString("category", selectedCategory?.id)
        putString("genre", selectedGenreId)
        putInt("pages", page.coerceAtLeast(1))
        putString("movie", selectedMovie?.id)
        putParcelable("grid", grid.layoutManager?.onSaveInstanceState())
    }
    @Suppress("DEPRECATION") override fun restoreState(state: Parcelable?) {
        if (simpleView != null) {
            simpleView.restoreState(state)
            return
        }
        if (state is Bundle) {
            restoredCategoryId = state.getString("category")
            restoredGenreId = state.getString("genre")
            restoredPages = state.getInt("pages", 1).coerceIn(1, 50)
            restoredMovieId = state.getString("movie")
            restoredGridState = state.getParcelable("grid")
        }
    }
    override fun close() {
        closed = true; generation++; browseJob?.cancel(); playJob?.cancel(); prefetchJob?.cancel()
        pickerDialog?.dismiss(); pickerDialog = null
        simpleView?.close()
        categories.adapter = null; genres.adapter = null; grid.adapter = null
    }

    private companion object {
        /** Pages prefetched past the highest loaded page. */
        const val PREFETCH_AHEAD_PAGES = 8
        /** Portal-polite ceiling on simultaneous prefetch requests. */
        const val PREFETCH_CONCURRENCY = 2
    }
}
