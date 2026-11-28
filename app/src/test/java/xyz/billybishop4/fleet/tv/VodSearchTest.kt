package xyz.billybishop4.fleet.tv

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Portal VOD search, pinned to the portal client's own mechanism
 * (vclub.js video_search: the browse get_ordered_list plus its
 * "search" entry, scoped to the current category). Fixtures are
 * synthetic; no portal is contacted.
 */
class VodSearchTest {
    private class FakePortal : Http() {
        var handshakes = 0
        val queries = CopyOnWriteArrayList<Map<String, String>>()

        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            queries += params
            val action = params["action"]
            if (action == "handshake") {
                handshakes++
                return """{"js":{"token":"token-$handshakes"}}"""
            }
            val body = when (action) {
                "get_profile" -> """{"id":42,"status":0}"""
                "get_ordered_list" -> listBody(params)
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url

        /** Three titles match any search, two per page; browse sees its own single title. */
        private fun listBody(params: Map<String, String>): String {
            val page = params["p"] ?: "1"
            return if (params.containsKey("search")) {
                val rows = if (page == "1")
                    """{"id":"s1","name":"Heat","cmd":"ffmpeg http://cdn.example/s1.mpg"},{"id":"s2","name":"Heatwave","cmd":"ffmpeg http://cdn.example/s2.mpg"}"""
                else
                    """{"id":"s3","name":"The Heat Is On","cmd":"ffmpeg http://cdn.example/s3.mpg"}"""
                """{"total_items":3,"max_page_items":2,"data":[$rows]}"""
            } else {
                """{"total_items":1,"max_page_items":14,"data":[{"id":"b1","name":"Browse One","cmd":"ffmpeg http://cdn.example/b1.mpg"}]}"""
            }
        }

        fun listCalls(): List<Map<String, String>> = queries.filter { it["action"] == "get_ordered_list" }
    }

    private fun provider() = Provider("p", "Test", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")

    @Test fun `browse params without a search are the unchanged browse map`() {
        val params = vodBrowseParams("3", "*", page = 1)
        assertEquals(
            linkedMapOf(
                "movie_id" to "0", "season_id" to "0", "episode_id" to "0",
                "category" to "3", "genre" to "*", "sortby" to "added",
                "fav" to "0", "hd" to "0", "not_ended" to "0", "p" to "1"),
            params)
        assertEquals(
            listOf("movie_id", "season_id", "episode_id", "category", "genre", "sortby", "fav", "hd", "not_ended", "p"),
            params.keys.toList())
        assertFalse(params.containsKey("search"))
    }

    @Test fun `browse params with a search add exactly the clients search entry`() {
        val params = vodBrowseParams("3", "*", page = 2, search = "heat")
        assertEquals("heat", params["search"])
        assertEquals(11, params.size)
        assertEquals("3", params["category"])
        assertEquals("*", params["genre"])
        assertEquals("added", params["sortby"])
        assertEquals("2", params["p"])
        assertEquals("0", params["movie_id"])
        // The search entry rides last, after the browse entries.
        assertEquals(
            listOf("movie_id", "season_id", "episode_id", "category", "genre", "sortby", "fav", "hd", "not_ended", "p", "search"),
            params.keys.toList())
    }

    @Test fun `drill params carry no search entry`() {
        val params = vodBrowseParams("3", "*", movieId = "41", seasonId = "7", page = 1)
        assertFalse(params.containsKey("search"))
        assertEquals("41", params["movie_id"])
        assertEquals("7", params["season_id"])
    }

    @Test fun `search pages carry the query end to end and cache per query`() = runBlocking {
        val portal = FakePortal()
        val repo = Repository(emptyList(), portal)
        val p = provider()

        val first = repo.vodMovies(p, "3", "*", 1, search = "heat")
        assertEquals(listOf("s1", "s2"), first.movies.map { it.id })
        assertEquals(3, first.totalItems)
        assertEquals(2, first.pageSize)
        assertEquals(1, portal.listCalls().size)
        val sent = portal.listCalls().single()
        assertEquals("vod", sent["type"])
        assertEquals("heat", sent["search"])
        assertEquals("3", sent["category"])
        assertEquals("*", sent["genre"])
        assertEquals("added", sent["sortby"])
        assertEquals("1", sent["p"])
        assertEquals("0", sent["movie_id"])

        val second = repo.vodMovies(p, "3", "*", 2, search = "heat")
        assertEquals(listOf("s3"), second.movies.map { it.id })
        assertEquals(2, portal.listCalls().size)
        assertEquals("2", portal.listCalls()[1]["p"])
        assertEquals("heat", portal.listCalls()[1]["search"])

        // Same query and page again: the page cache answers, no fetch.
        val again = repo.vodMovies(p, "3", "*", 1, search = "heat")
        assertEquals(first, again)
        assertEquals(2, portal.listCalls().size)

        // A different query is a different search: it fetches.
        repo.vodMovies(p, "3", "*", 1, search = "cold")
        assertEquals(3, portal.listCalls().size)
        assertEquals("cold", portal.listCalls()[2]["search"])

        // Plain browse stays keyless and does not collide with searches.
        val browse = repo.vodMovies(p, "3", "*", 1)
        assertEquals(listOf("b1"), browse.movies.map { it.id })
        assertEquals(4, portal.listCalls().size)
        assertFalse(portal.listCalls()[3].containsKey("search"))
    }

    @Test fun `search paging totals drive the same stop counts as browse`() {
        // A search response parses through the shared parseVodPage into
        // the same VodPage fields the screen's stop conditions read.
        val envelope = JSONObject("""{"total_items":3,"max_page_items":2,"data":[
            {"id":"s1","name":"Heat","cmd":"ffmpeg http://cdn.example/s1.mpg"},
            {"id":"s2","name":"Heatwave","cmd":"ffmpeg http://cdn.example/s2.mpg"}]}""")
        val page = parseVodPage(envelope, "http://portal.example/stalker_portal/")
        assertEquals(listOf("s1", "s2"), page.movies.map { it.id })
        assertEquals(3, page.totalItems)
        assertEquals(2, page.pageSize)
        // The screen stops paging from totalItems/pageSize via
        // vodPageCount; a search page reports them like any list page.
        assertEquals(2, vodPageCount(3, 2))
        assertEquals(1, vodPageCount(1, 14))
        assertTrue(vodPageCount(-1, 2) == null)
    }
}
