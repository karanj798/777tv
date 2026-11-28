package xyz.billybishop4.fleet.tv

import java.util.Locale

internal data class CuratedVodEntry(val categoryId: String, val movie: VodMovie)

/** Rotates through the selected language's categories, retaining each row's playback context. */
internal class CuratedVodPages(categories: List<VodCategory>, private val query: String) {
    private class Cursor(val categoryId: String) {
        var page = 1
        val seen = HashSet<String>()
        var acceptsSearch = true
    }

    private val pending = ArrayDeque(categories.distinctBy { it.id }.map { Cursor(it.id) })
    private val displayed = HashSet<String>()
    private val needle = normalized(query)
    val hasMore: Boolean get() = pending.isNotEmpty()
    var limitedSearch = false
        private set

    suspend fun next(fetch: suspend (categoryId: String, page: Int, query: String) -> VodPage): List<CuratedVodEntry> {
        // One pass around the categories per load, even when a portal ignores search.
        repeat(pending.size) {
            val cursor = pending.first()
            val page = try {
                fetch(cursor.categoryId, cursor.page, if (cursor.acceptsSearch) query else "")
            } catch (e: HttpFailure) {
                if (needle.isEmpty() || !cursor.acceptsSearch || e.status !in setOf(400, 404, 405, 501)) throw e
                cursor.acceptsSearch = false
                limitedSearch = true
                fetch(cursor.categoryId, cursor.page, "")
            }
            pending.removeFirst()
            val fresh = page.movies.filter { cursor.seen.add(it.id) }
            val mayHaveMore = when {
                page.totalItems >= 0 -> cursor.seen.size < page.totalItems
                page.pageSize > 0 -> page.movies.size >= page.pageSize
                else -> true
            }
            if (fresh.isNotEmpty() && mayHaveMore) {
                cursor.page++
                pending.addLast(cursor)
            }
            val results = fresh.mapNotNull { movie ->
                if (needle.isNotEmpty() && !normalized(movie.name).contains(needle)) {
                    limitedSearch = true
                    null
                } else if (displayed.add(movie.id)) CuratedVodEntry(cursor.categoryId, movie) else null
            }
            if (results.isNotEmpty()) return results
        }
        return emptyList()
    }

    private fun normalized(value: String) = value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
}
