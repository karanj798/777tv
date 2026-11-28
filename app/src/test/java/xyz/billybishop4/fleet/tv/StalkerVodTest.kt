package xyz.billybishop4.fleet.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure parsing tests for portal VOD lists; fixtures are synthetic, no portal is contacted. */
class StalkerVodTest {
    private val base = "http://portal.example/stalker_portal/"

    @Test fun categoriesParseIdAndTitle() {
        val rows = JSONArray("""[
            {"id":"3","title":"Action"},
            {"id":"7","title":"Drama"},
            {"id":"","title":"No id"},
            {"id":"3","title":"Action duplicate"},
            {"id":"9"}
        ]""")
        val categories = parseVodCategories(rows)
        assertEquals(listOf("3", "7", "9"), categories.map { it.id })
        assertEquals("Action", categories[0].title)
        assertEquals("Category 9", categories[2].title)
    }

    @Test fun categoriesDropPseudoAllRows() {
        val rows = JSONArray("""[
            {"id":"*","title":"All"},
            {"id":"0","title":"All"},
            {"id":"*","title":"Everything"},
            {"id":"0","title":"Everything"},
            {"id":"5","title":" all "},
            {"id":"6","name":"ALL"},
            {"id":"3","title":"Action"},
            {"id":"8","title":"All Movies"},
            {"id":"9","title":"Smallville"}
        ]""")
        val categories = parseVodCategories(rows, dropPseudoAll = true)
        // Wildcard ids and bare-"All" titles are gone; real categories whose
        // names merely contain "all" survive.
        assertEquals(listOf("3", "8", "9"), categories.map { it.id })
    }

    @Test fun genresParseKeepsPortalRowsUntouched() {
        // The genres call site parses without dropPseudoAll: VodScreen adds
        // its own scoped "All genres" entry and strips fetched "*" rows, so
        // the parse itself must not change genre behavior.
        val rows = JSONArray("""[
            {"id":"*","title":"All"},
            {"id":"0","title":"All"},
            {"id":"11","title":"Comedy"}
        ]""")
        assertEquals(listOf("*", "0", "11"), parseVodCategories(rows).map { it.id })
    }

    @Test fun genresParseEnvelopeRows() {
        val envelope = JSONObject("""{"data":[{"id":"11","title":"Comedy"},{"id":"12","name":"Thriller"}]}""")
        val genres = parseVodCategories(envelope)
        assertEquals(listOf(VodCategory("11", "Comedy"), VodCategory("12", "Thriller")), genres)
    }

    @Test fun pageParsesFullMovieRow() {
        val page = JSONObject("""{
            "total_items": 45, "max_page_items": 14,
            "data": [{
                "id": "101", "name": "A Movie", "cmd": "/media/101.mpg",
                "screenshot_uri": "/img/101.jpg", "year": "2021", "rating": "7.4",
                "description": "Something happens.", "time": "112", "genres_str": "Drama"
            }]
        }""")
        val result = parseVodPage(page, base)
        assertEquals(45, result.totalItems)
        assertEquals(14, result.pageSize)
        assertEquals(1, result.movies.size)
        val movie = result.movies.single()
        assertEquals("101", movie.id)
        assertEquals("A Movie", movie.name)
        assertEquals("/media/101.mpg", movie.command)
        assertEquals("http://portal.example/img/101.jpg", movie.poster)
        assertEquals("2021", movie.year)
        assertEquals("7.4", movie.rating)
        assertEquals("Something happens.", movie.description)
        assertEquals("112", movie.duration)
        assertEquals("Drama", movie.genres)
    }

    @Test fun pageDefaultsMissingFieldsAndDropsUnusableRows() {
        val page = JSONObject("""{
            "total_items": 4, "max_page_items": 14,
            "data": [
                {"id": "102", "cmd": "ffmpeg /media/102.mpg", "rating_imdb": "6.1", "genres": ["Drama", "Comedy"]},
                {"id": "103", "name": "No command"},
                {"name": "No id", "cmd": "/media/104.mpg"},
                {"id": "105", "name": "Absolute poster", "cmd": "/media/105.mpg", "screenshot_uri": "https://cdn.example/p.jpg"}
            ]
        }""")
        val result = parseVodPage(page, base)
        assertEquals(listOf("102", "105"), result.movies.map { it.id })
        val sparse = result.movies.first()
        assertEquals("Movie 102", sparse.name)
        assertEquals("", sparse.poster)
        assertEquals("", sparse.year)
        assertEquals("", sparse.description)
        assertEquals("", sparse.duration)
        assertEquals("6.1", sparse.rating)
        assertEquals("Drama, Comedy", sparse.genres)
        assertEquals("https://cdn.example/p.jpg", result.movies[1].poster)
    }

    @Test fun emptyPageParsesToNoMovies() {
        val page = JSONObject("""{"total_items": 0, "max_page_items": 14, "data": []}""")
        val result = parseVodPage(page, base)
        assertTrue(result.movies.isEmpty())
        assertEquals(0, result.totalItems)
        assertEquals(14, result.pageSize)
    }

    @Test fun bareArrayPageReportsUnknownTotal() {
        val rows = JSONArray("""[{"id":"1","name":"Only","cmd":"/media/1.mpg"}]""")
        val result = parseVodPage(rows, base)
        assertEquals(1, result.movies.size)
        // No envelope: the total is unknown (-1), so paging falls back to the
        // full-page rule instead of stopping after page 1.
        assertEquals(-1, result.totalItems)
        assertEquals(0, result.pageSize)
    }

    @Test fun zeroTotalWithRowsIsTreatedAsUnknown() {
        val page = JSONObject("""{"total_items": 0, "max_page_items": 14, "data": [{"id":"1","name":"Only","cmd":"/media/1.mpg"}]}""")
        assertEquals(-1, parseVodPage(page, base).totalItems)
    }

    @Test fun categoriesParseAliasForGenreLookup() {
        val rows = JSONArray("""[
            {"id":"3","title":"Movies","alias":"movies"},
            {"id":"7","title":"Drama"}
        ]""")
        val categories = parseVodCategories(rows)
        assertEquals("movies", categories[0].alias)
        assertEquals("", categories[1].alias)
    }

    @Test fun browseParamsPinThePortalClientShape() {
        // The exact map the portal's own video-club client sends for a
        // top-level list: drill ids present and zeroed, default sort
        // "added", "*" for all genres.
        assertEquals(
            mapOf("movie_id" to "0", "season_id" to "0", "episode_id" to "0",
                "category" to "3", "genre" to "*", "sortby" to "added",
                "fav" to "0", "hd" to "0", "not_ended" to "0", "p" to "1"),
            vodBrowseParams("3", "*", page = 1))
        // A drill-down request is the same map with the level ids filled in.
        assertEquals(
            mapOf("movie_id" to "41", "season_id" to "51", "episode_id" to "0",
                "category" to "3", "genre" to "11", "sortby" to "added",
                "fav" to "0", "hd" to "0", "not_ended" to "0", "p" to "2"),
            vodBrowseParams("3", "11", movieId = "41", seasonId = "51", page = 2))
    }

    @Test fun pageCountMathCoversKnownAndUnknownTotals() {
        assertEquals(4, vodPageCount(45, 14))
        assertEquals(1, vodPageCount(14, 14))
        assertEquals(2, vodPageCount(15, 14))
        assertEquals(0, vodPageCount(0, 14))
        // Unknown total or page size: no count, so no prefetching.
        assertEquals(null, vodPageCount(-1, 14))
        assertEquals(null, vodPageCount(45, 0))
        assertEquals(null, vodPageCount(45, -1))
    }

    @Test fun seriesRowsParseEpisodeListAndFlags() {
        val page = JSONObject("""{
            "total_items": 3, "max_page_items": 14,
            "data": [
                {"id": "41", "name": "A Show", "cmd": "/media/41.mpg", "is_movie": 1, "is_series": 1, "has_files": "1", "series": [1, 2, 3]},
                {"id": "42", "name": "Flat Show", "cmd": "/media/42.mpg", "is_movie": 1, "is_series": "1", "has_files": "0", "series": ["1", "2"]},
                {"id": "7", "name": "A Movie", "cmd": "/media/7.mpg", "is_movie": 1, "has_files": "0"}
            ]
        }""")
        val result = parseVodPage(page, base)
        val show = result.movies[0]
        assertTrue(show.isSeries)
        assertEquals(listOf(1, 2, 3), show.series)
        assertEquals(true, show.hasFiles)
        assertEquals(VodRowFlow.DRILL, vodRowFlow(show))
        val flat = result.movies[1]
        assertTrue(flat.isSeries)
        assertEquals(listOf(1, 2), flat.series)
        assertEquals(false, flat.hasFiles)
        assertEquals(VodRowFlow.EPISODE_PICKER, vodRowFlow(flat))
        val movie = result.movies[2]
        assertTrue(!movie.isSeries)
        assertEquals(false, movie.hasFiles)
        assertEquals(VodRowFlow.PLAY, vodRowFlow(movie))
    }

    @Test fun rowFlowDrillsWhenHasFilesIsUnreported() {
        // The portal client treats a missing has_files as "drill" too: only
        // an explicit off value plays in place.
        val page = JSONObject("""{"total_items": 1, "max_page_items": 14, "data": [{"id": "9", "name": "Mystery", "cmd": "/media/9.mpg", "is_series": 1, "series": [1]}]}""")
        val movie = parseVodPage(page, base).movies.single()
        assertEquals(null, movie.hasFiles)
        assertEquals(VodRowFlow.DRILL, vodRowFlow(movie))
    }

    @Test fun detailSeasonsParseFlagsAndFallbackNames() {
        val page = JSONObject("""{
            "total_items": 2, "max_page_items": 14,
            "data": [
                {"id": "51", "name": "Season 1", "is_season": 1, "season_number": 1},
                {"id": "52", "is_season": "1", "season_number": 2}
            ]
        }""")
        val result = parseVodDetail(page)
        assertEquals(2, result.totalItems)
        assertEquals(14, result.pageSize)
        assertEquals(listOf(VodDetailKind.SEASON, VodDetailKind.SEASON), result.rows.map { it.kind })
        assertEquals("Season 1", result.rows[0].name)
        assertEquals("Season 2", result.rows[1].name)
        assertEquals("", result.rows[0].command)
    }

    @Test fun detailEpisodesParseSeriesNumbers() {
        val page = JSONObject("""{
            "total_items": 3, "max_page_items": 14,
            "data": [
                {"id": "61", "name": "Episode 1", "is_episode": 1, "series_number": 1, "series": [1, 2, 3]},
                {"id": "62", "name": "Episode 2", "is_episode": 1, "series_number": "2"},
                {"id": "63", "name": "Episode 3", "is_episode": 1}
            ]
        }""")
        val rows = parseVodDetail(page).rows
        assertEquals(listOf(VodDetailKind.EPISODE, VodDetailKind.EPISODE, VodDetailKind.EPISODE), rows.map { it.kind })
        // series_number arrives as number or string; when absent it is
        // recovered from the "Episode N" name the portal gives the row.
        assertEquals(listOf(1, 2, 3), rows.map { it.seriesNumber })
    }

    @Test fun detailFilesParseCommandsAndUnflaggedRowsDrop() {
        val page = JSONObject("""{
            "total_items": 3, "max_page_items": 14,
            "data": [
                {"id": "71", "name": "Episode 1 file", "is_file": 1, "cmd": "/media/file_71.mpg"},
                {"id": "72", "name": "Unflagged", "cmd": "/media/72.mpg"},
                {"id": "73", "name": "No command file", "is_file": 1}
            ]
        }""")
        val rows = parseVodDetail(page).rows
        assertEquals(1, rows.size)
        assertEquals(VodDetailKind.FILE, rows[0].kind)
        assertEquals("/media/file_71.mpg", rows[0].command)
    }

    private fun detailPage(total: Int, pageSize: Int, vararg ids: String) =
        VodDetailPage(ids.map { VodDetailRow(it, "Row $it", VodDetailKind.EPISODE) }, total, pageSize)

    @Test fun detailAccumulatorStopsOnARepeatedPage() {
        // A portal that ignores the page parameter returns page 1 again:
        // the sweep must stop there, keeping the first occurrences.
        val acc = VodDetailAccumulator()
        assertTrue(acc.add(detailPage(-1, 2, "1", "2")))
        assertTrue(!acc.add(detailPage(-1, 2, "1", "2")))
        assertEquals(listOf("1", "2"), acc.rows.map { it.id })
    }

    @Test fun detailAccumulatorStopsOnShortLastPageWithUnknownTotal() {
        val acc = VodDetailAccumulator()
        assertTrue(acc.add(detailPage(-1, 3, "1", "2", "3")))
        assertTrue(!acc.add(detailPage(-1, 3, "4")))
        assertEquals(listOf("1", "2", "3", "4"), acc.rows.map { it.id })
    }

    @Test fun detailAccumulatorAppendsInPortalOrderKeepingFirstOccurrence() {
        val acc = VodDetailAccumulator()
        assertTrue(acc.add(detailPage(-1, 2, "1", "2")))
        // Page 2 overlaps page 1 (id 2 renamed) and adds one new row; the
        // first occurrence of id 2 wins and paging continues.
        val overlap = VodDetailPage(
            listOf(VodDetailRow("2", "Renamed", VodDetailKind.EPISODE), VodDetailRow("3", "Row 3", VodDetailKind.EPISODE)),
            totalItems = -1, pageSize = 2,
        )
        assertTrue(acc.add(overlap))
        // Page 3 repeats page 2's tail: nothing new, paging stops.
        assertTrue(!acc.add(detailPage(-1, 2, "3")))
        assertEquals(listOf("1", "2", "3"), acc.rows.map { it.id })
        assertEquals("Row 2", acc.rows[1].name)
    }

    @Test fun detailAccumulatorStopsAtTheReportedTotal() {
        val acc = VodDetailAccumulator()
        assertTrue(!acc.add(detailPage(2, 14, "1", "2")))
        assertEquals(2, acc.rows.size)
    }

    @Test fun detailAccumulatorStopsOnAnEmptyPage() {
        val acc = VodDetailAccumulator()
        assertTrue(!acc.add(detailPage(-1, 0)))
        assertEquals(0, acc.rows.size)
    }

    @Test fun playableUrlExtractsAbsoluteUrl() {
        assertEquals("http://cdn.example/movie.mpg",
            playableUrl("ffmpeg http://cdn.example/movie.mpg", base, "http://portal.example/"))
    }

    @Test fun playableUrlResolvesRelativeCommand() {
        assertEquals("http://portal.example/media/1.mpg",
            playableUrl("/media/1.mpg", base, "http://portal.example/"))
    }

    @Test fun playableUrlRejectsLoopbackForRemotePortal() {
        assertEquals(null, playableUrl("http://127.0.0.1:8080/m.mpg", base, "http://portal.example/"))
        assertEquals(null, playableUrl("http://localhost/m.mpg", base, "http://portal.example/"))
    }

    @Test fun playableUrlAllowsLoopbackOnPortalOrigin() {
        assertEquals("http://127.0.0.1:8080/m.mpg",
            playableUrl("http://127.0.0.1:8080/m.mpg", "http://127.0.0.1:8080/stalker_portal/", "http://127.0.0.1:8080/"))
    }

    @Test fun playableUrlRejectsUnusableCommands() {
        assertEquals(null, playableUrl("", base, "http://portal.example/"))
        assertEquals(null, playableUrl("rtsp://cdn.example/m", base, "http://portal.example/"))
        assertEquals(null, playableUrl("not a url", base, "http://portal.example/"))
    }
}
