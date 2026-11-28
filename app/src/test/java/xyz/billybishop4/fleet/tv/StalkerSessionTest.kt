package xyz.billybishop4.fleet.tv

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Session-reuse behavior tests over an in-memory transport: no sockets, so
 * these run anywhere (the MockWebServer suites cover the same behavior
 * over real HTTP where the JVM allows it). Fixtures are synthetic; no
 * portal is contacted.
 */
class StalkerSessionTest {
    private class FakePortal : Http() {
        var handshakes = 0
        var handshakeAttempts = 0
        var expireNext = 0
        var rateLimitHandshake = false
        val queries = CopyOnWriteArrayList<Map<String, String>>()

        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            queries += params
            val action = params["action"]
            if (action == "handshake") {
                handshakeAttempts++
                if (rateLimitHandshake) throw HttpFailure(429)
                handshakes++
                return """{"js":{"token":"token-$handshakes"}}"""
            }
            if (expireNext > 0) { expireNext--; throw HttpFailure(401) }
            val body = when (action) {
                "get_profile" -> """{"id":42,"status":0}"""
                "get_categories" -> """[{"id":"3","title":"Movies","alias":"movies"}]"""
                "get_genres_by_category_alias" -> """[{"id":"*","title":"*"},{"id":"11","title":"Comedy"}]"""
                "get_genres_by_category" -> """[{"id":"11","title":"Comedy"}]"""
                "get_ordered_list" -> listBody(params)
                "create_link" -> """{"cmd":"ffmpeg http://cdn.example/media.mpg"}"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url

        private fun listBody(params: Map<String, String>): String {
            val movieId = params["movie_id"] ?: "0"
            val episodeId = params["episode_id"] ?: "0"
            val page = params["p"] ?: "1"
            return when {
                episodeId != "0" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"71","name":"Episode 1 file","is_file":1,"cmd":"/media/file_71.mpg"}]}"""
                movieId != "0" && page == "1" -> """{"total_items":2,"max_page_items":1,"data":[{"id":"51","name":"Season 1","is_season":1,"season_number":1}]}"""
                movieId != "0" -> """{"total_items":2,"max_page_items":1,"data":[{"id":"52","name":"Season 2","is_season":1,"season_number":2}]}"""
                else -> """{"total_items":2,"max_page_items":14,"data":[{"id":"7","name":"A Movie","is_movie":1,"has_files":"0","cmd":"/media/7.mpg"},{"id":"41","name":"A Show","is_movie":1,"is_series":1,"has_files":"1","series":[1,2],"cmd":"/media/41.mpg"}]}"""
            }
        }
    }

    private fun provider() = Provider("p", "Test", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")

    /** A client on a fake clock, so throttle delays are recorded, not slept through. */
    private fun client(http: Http): Pair<StalkerClient, CopyOnWriteArrayList<Long>> {
        val now = AtomicLong(0)
        val delays = CopyOnWriteArrayList<Long>()
        return StalkerClient(http, nowMs = { now.get() }, delayMs = { ms -> delays += ms; now.addAndGet(ms) }) to delays
    }

    @Test fun `vod operations reuse one authenticated session`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        assertEquals(listOf("*", "11"), client.vodGenres(p, VodCategory("3", "Movies", "movies")).map { it.id })
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        client.vodWatch(p, VodMovie("7", "A Movie", "/media/7.mpg"))
        assertEquals(1, portal.handshakes)
    }

    @Test fun `vod search stays in its category and does not replace the browse cache`() = runBlocking {
        val portal = FakePortal()
        val repository = Repository(emptyList(), portal)
        val p = provider()
        val search = "A & B + हिन्दी"
        repository.vodMovies(p, "3", "*", 1)
        repository.vodMovies(p, "3", "*", 1, search)
        repository.vodMovies(p, "3", "*", 1, search)
        repository.vodMovies(p, "3", "*", 1)
        val requests = portal.queries.filter { it["action"] == "get_ordered_list" }
        assertEquals(listOf(null, search), requests.map { it["search"] })
        assertTrue(requests.all { it["category"] == "3" && it["genre"] == "*" && it["movie_id"] == "0" })
    }

    @Test fun `expired session re-authenticates exactly once and is then reused`() = runBlocking {
        val portal = FakePortal()
        val (client, delays) = client(portal)
        portal.expireNext = 1
        assertEquals(2, client.vodList(provider(), "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
        assertTrue(delays.any { it >= StalkerClient.REAUTH_DELAY_MS })
        client.vodList(provider(), "3", "*", 1)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `persistent rejection stops after two handshakes`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        portal.expireNext = 99
        try { client.vodList(provider(), "3", "*", 1); fail("Rejected portal accepted") } catch (_: UserMessage) { }
        assertEquals(2, portal.handshakes)
    }

    @Test fun `a 429 handshake is never retried`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        portal.rateLimitHandshake = true
        try { client.vodList(provider(), "3", "*", 1); fail("Rate-limited portal accepted") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
        assertEquals(1, portal.handshakeAttempts)
    }

    @Test fun `a second provider gets its own session and a spaced handshake`() = runBlocking {
        val portal = FakePortal()
        val (client, delays) = client(portal)
        client.vodList(provider(), "3", "*", 1)
        client.vodList(provider(), "3", "*", 1)
        assertEquals(1, portal.handshakes)
        client.vodList(provider().copy(mac = "00:1A:79:00:00:02"), "3", "*", 1)
        assertEquals(2, portal.handshakes)
        assertEquals(listOf(StalkerClient.MIN_HANDSHAKE_INTERVAL_MS), delays.toList())
    }

    @Test fun `genres fall back to the id keyed call when the category has no alias`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val genres = client.vodGenres(provider(), VodCategory("3", "Movies", ""))
        assertEquals(listOf("11"), genres.map { it.id })
        val request = portal.queries.single { it["action"] == "get_genres_by_category" }
        assertEquals("3", request["cat_id"])
    }

    @Test fun `drill down follows paging within one session`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val seasons = client.vodSeriesDetail(provider(), "3", "*", "41")
        assertEquals(listOf("51", "52"), seasons.map { it.id })
        assertEquals(listOf(VodDetailKind.SEASON, VodDetailKind.SEASON), seasons.map { it.kind })
        // Exactly the two pages of the level were fetched, nothing more.
        assertEquals(2, portal.queries.count { it["action"] == "get_ordered_list" })
        val files = client.vodSeriesDetail(provider(), "3", "*", "41", seasonId = "51", episodeId = "61")
        assertEquals("/media/file_71.mpg", files.single().command)
        assertEquals(1, portal.handshakes)
    }

    @Test fun `vod watch sends the chosen episode to create link`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val show = VodMovie("41", "A Show", "/media/41.mpg", isSeries = true, series = listOf(1, 2), hasFiles = false)
        val watch = client.vodWatch(provider(), show, 3)
        val request = portal.queries.single { it["action"] == "create_link" }
        assertEquals("3", request["series"])
        assertEquals("/media/41.mpg", request["cmd"])
        assertEquals("p:41:3", watch.title.id)
        assertEquals("http://cdn.example/media.mpg", watch.stream.url)
    }
}
