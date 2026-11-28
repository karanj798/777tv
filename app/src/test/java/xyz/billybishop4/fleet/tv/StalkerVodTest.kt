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
