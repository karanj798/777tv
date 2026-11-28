package xyz.billybishop4.fleet.tv

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class SimpleVodView(
    private val a: MainActivity,
    private val provider: Provider,
    private val onBrowseChanged: () -> Unit,
    private val open: (CuratedVodEntry) -> Unit,
) : NativeScreen {
    override val view = a.column()
    private val repository = a.model.repository
    private val overrides = a.model.store.vodCategoryGroups()[provider.id].orEmpty()
    private var group = VodCategoryGroup.HINDI
    private var query = ""
    private var categories: List<VodCategory>? = null
    private var pager: CuratedVodPages? = null
    private val entries = ArrayList<CuratedVodEntry>()
    private var reads = 0
    private var job: Job? = null
    private var loading = true
    private var closed = false
    private var restoredReads = 1
    private var restoredList: Parcelable? = null
    private val focusRestore = BrowseFocusRestore(a, view)

    private val status = a.text("", 13f, MUTED).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val more = a.action("Load more") { loadMore() }.quiet().apply { visibility = View.GONE }
    private val retry = a.action("Try again") {
        if (categories == null) loadCategories() else if (pager != null) loadMore()
    }.quiet().apply { visibility = View.GONE }
    private val clear = a.action("Clear", "Clear VOD search") { clearSearch() }.quiet().apply {
        visibility = View.GONE
    }
    private val searchField = a.field("Search titles", "") { text ->
        clear.visibility = if (text.isNotEmpty() || query.isNotEmpty()) View.VISIBLE else View.GONE
    }
    private val input = (searchField.findTag("field:Search titles") as EditText).apply {
        id = View.generateViewId()
        hint = "Search titles"
        filters = arrayOf(InputFilter.LengthFilter(120))
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setOnKeyListener { _, key, event ->
            when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                        if (key == KeyEvent.KEYCODE_DPAD_CENTER) performClick() else submitSearch()
                    }
                    true
                }
                else -> false
            }
        }
        setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
            ) {
                submitSearch()
                true
            } else false
        }
    }
    private val languageButtons = VodCategoryGroup.visible.associateWith { language ->
        a.action(language.label) { selectLanguage(language) }.quiet().apply {
            tag = "simple-vod-language:${language.name}"
            nextFocusDownId = input.id
        }
    }
    private val adapter = NativeAdapter<CuratedVodEntry>({ it.movie.id }, { _, _ ->
        a.action("") {}.quiet().apply {
            layoutParams = RecyclerView.LayoutParams(-1, a.dp(52))
            textSize = 17f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
    }, { view, entry, _ ->
        val movie = entry.movie
        (view as Button).apply {
            text = listOf(movie.name, if (movie.isSeries) "Series" else "Movie", movie.year)
                .filter { it.isNotBlank() }.joinToString(" · ")
            contentDescription = text
            tag = rowTag(entry)
            setOnClickListener { open(entry) }
        }
    })
    private val list = RecyclerView(a).apply {
        tag = "simple-vod-titles"
        layoutManager = LinearLayoutManager(a)
        adapter = this@SimpleVodView.adapter
        tune()
    }

    init {
        view.add(a.text("Video on demand", 22f, bold = true))
        view.gap(6)
        view.add(a.row().apply {
            languageButtons.values.forEach { add(it, width = -2) }
        })
        view.gap(6)
        searchField.getChildAt(0).visibility = View.GONE
        searchField.getChildAt(1).visibility = View.GONE
        view.add(a.row().apply {
            addView(searchField, LinearLayout.LayoutParams(0, -2, 1f))
            add(clear, width = -2)
        })
        view.add(status)
        view.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        view.add(a.row().apply { add(more, width = -2); add(retry, width = -2) })
        view.post { if (!closed) loadCategories() }
    }

    private fun selectLanguage(language: VodCategoryGroup) {
        if (language == group) return
        group = language
        restart()
    }

    private fun submitSearch() {
        hideKeyboard()
        val entered = input.text.toString().trim()
        if (entered == query) return
        query = entered
        restart()
    }

    private fun clearSearch() {
        input.setText("")
        input.requestFocus()
        submitSearch()
    }

    private fun hideKeyboard() {
        (a.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun restart() {
        focusRestore.cancel()
        onBrowseChanged()
        restoredList = null
        restoredReads = 1
        begin(1)
    }

    private fun loadCategories() {
        job?.cancel()
        loading = true
        languageButtons.forEach { (value, button) -> button.isSelected = value == group }
        status.text = "Loading categories…"
        retry.visibility = View.GONE
        job = a.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                categories = repository.vodCategories(provider)
                ensureActive()
                job = null
                begin(restoredReads)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                loading = false
                showError("Couldn't load VOD categories.")
            }
        }
        job?.start()
    }

    private fun begin(restore: Int) {
        languageButtons.forEach { (value, button) -> button.isSelected = value == group }
        val available = categories ?: return
        job?.cancel()
        entries.clear()
        reads = 0
        adapter.submitList(emptyList())
        val scoped = curatedVodCategories(available, group, overrides)
        pager = CuratedVodPages(scoped, query)
        more.visibility = View.GONE
        retry.visibility = View.GONE
        if (scoped.isEmpty()) {
            loading = false
            status.text = "No categories assigned. Edit VOD categories in Settings."
            return
        }
        loadMore(restore)
    }

    private fun loadMore(batches: Int = 1) {
        val pages = pager ?: return
        if (!pages.hasMore) return
        job?.cancel()
        val firstNewRow = entries.size
        val moveFromFooter = more.hasFocus() || retry.hasFocus()
        val focusGeneration = a.focusInputGeneration
        val search = query
        loading = true
        status.text = if (search.isBlank()) "Loading titles…" else "Searching…"
        more.isEnabled = false
        retry.visibility = View.GONE
        job = a.lifecycleScope.launch {
            try {
                for (batch in 0 until batches) {
                    if (!pages.hasMore) break
                    val fetched = pages.next { category, page, request ->
                        repository.vodMovies(provider, category, "*", page, request)
                    }
                    ensureActive()
                    entries += fetched
                    reads++
                }
                more.visibility = if (pages.hasMore) View.VISIBLE else View.GONE
                status.text = when {
                    pages.limitedSearch && pages.hasMore -> "Search loaded titles. Load more to continue."
                    entries.isEmpty() && search.isNotEmpty() -> "No matching titles."
                    entries.isEmpty() -> "No titles in this language."
                    else -> ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showError("Couldn't load titles.")
            } finally {
                if (isActive && !closed && pager === pages) {
                    more.isEnabled = true
                    adapter.submitList(entries.toList()) {
                        if (closed || pager !== pages) return@submitList
                        loading = false
                        restoredList?.let { list.layoutManager?.onRestoreInstanceState(it) }
                        restoredList = null
                        if (moveFromFooter && a.focusInputGeneration == focusGeneration) {
                            if (firstNewRow < entries.size) {
                                list.scrollToPosition(firstNewRow)
                                focusRestore.start { list.findViewHolderForAdapterPosition(firstNewRow)?.itemView }
                            } else if (retry.isShown) retry.requestFocus()
                            else if (more.isShown) more.requestFocus()
                            else focusTarget()?.requestFocus()
                        }
                    }
                }
            }
        }
    }

    private fun showError(message: String) {
        status.text = message
        more.visibility = View.GONE
        retry.visibility = View.VISIBLE
    }

    private fun rowTag(entry: CuratedVodEntry) = "simple-vod-title:${entry.movie.id}"

    override fun focusTarget(): View? = languageButtons[group]

    override fun restoreFocus(tag: String, parentTag: String?): Boolean {
        if (!tag.startsWith("simple-vod-title:")) return false
        return focusRestore.start {
            val position = adapter.currentList.indexOfFirst { rowTag(it) == tag }
            if (position < 0) {
                if (loading) null else focusTarget()
            } else {
                list.findViewHolderForAdapterPosition(position)?.itemView ?: run {
                    list.scrollToPosition(position)
                    null
                }
            }
        }
    }

    override fun saveState(): Parcelable = Bundle().apply {
        putString("simpleGroup", group.name)
        putString("simpleQuery", query)
        putInt("simpleReads", reads.coerceAtLeast(1))
        putParcelable("simpleList", list.layoutManager?.onSaveInstanceState())
    }

    @Suppress("DEPRECATION")
    override fun restoreState(state: Parcelable?) {
        val saved = state as? Bundle ?: return
        group = VodCategoryGroup.decode(saved.getString("simpleGroup")).takeIf { it in VodCategoryGroup.visible }
            ?: VodCategoryGroup.HINDI
        query = saved.getString("simpleQuery").orEmpty()
        input.setText(query)
        restoredReads = saved.getInt("simpleReads", 1).coerceIn(1, 50)
        restoredList = saved.getParcelable("simpleList")
    }

    override fun update() {}

    override fun close() {
        closed = true
        job?.cancel()
        focusRestore.cancel()
        list.adapter = null
    }
}
