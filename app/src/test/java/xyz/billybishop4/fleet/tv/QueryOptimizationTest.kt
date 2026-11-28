package xyz.billybishop4.fleet.tv

import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Request-counting tests for the query-optimization bundle, over an
 * in-memory transport in the StalkerSessionTest FakePortal style: no
 * sockets, no MockWebServer. Fixtures are synthetic; no portal is contacted.
 */
class QueryOptimizationTest {
    private class FakePortal : Http() {
        var handshakes = 0
        /** When true, get_short_epg fails 404 so guide() takes the get_epg_info fallback. */
        var shortEpgMissing = false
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
            if (action == "get_short_epg" && shortEpgMissing) throw HttpFailure(404)
            val body = when (action) {
                "get_profile" -> """{"id":42,"status":0}"""
                "get_genres" -> """[{"id":"1","title":"News"}]"""
                "get_all_channels" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"9","name":"Fetched Nine","tv_genre_id":"1","cmd":"ffmpeg http://cdn.example/9.mpg"}]}"""
                "get_ordered_list" -> detailBody(params)
                "create_link" -> """{"cmd":"ffmpeg http://cdn.example/media.mpg"}"""
                "get_epg_info" -> """{"data":{"10":[{"name":"News A","start_timestamp":"1700000000","stop_timestamp":1700003600}],"20":[{"name":"Show B","start_timestamp":"1700000000","stop_timestamp":1700003600}]}}"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url

        private fun detailBody(params: Map<String, String>): String {
            val page = params["p"] ?: "1"
            return """{"total_items":2,"max_page_items":1,"data":[{"id":"ep-$page","name":"Episode $page","is_episode":1,"series_number":$page}]}"""
        }

        fun actions(): List<String?> = queries.map { it["action"] }
        fun count(action: String): Int = queries.count { it["action"] == action }
    }

    private fun provider() = Provider("p", "Test", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")

    /** A client on a fake clock, so throttle delays are recorded, not slept through. */
    private fun client(http: Http): StalkerClient {
        val now = AtomicLong(0)
        return StalkerClient(http, nowMs = { now.get() }, delayMs = { ms -> now.addAndGet(ms) })
    }

    private fun tempDir(): File = Files.createTempDirectory("query-opt-test").toFile()

    private fun diskChannel(id: String) = Channel(id, "Disk $id", "", "News", "", command = "ffmpeg http://cdn.example/$id.mpg", number = id)

    @Test fun `live watch refresh resolves from the disk catalog and issues only create link`() = runBlocking {
        val dir = tempDir(); val now = AtomicLong(50_000)
        val cache = StalkerCatalogFileCache(dir) { now.get() }
        val p = provider()
        val channel = diskChannel("9")
        cache.write(p, StalkerCatalog(mapOf("1" to "News"), listOf(channel)))
        val portal = FakePortal()
        val repo = Repository(emptyList(), portal, cache)
        // Warm the portal session (handshake + get_profile) so the retry
        // measurement below counts only the retry's own requests.
        repo.probe(p)
        portal.queries.clear()
        val watch = repo.liveWatch(p, channel, refresh = true)
        assertEquals(listOf("create_link"), portal.actions())
        assertEquals(0, portal.count("get_all_channels"))
        assertEquals(0, portal.count("get_ordered_list"))
        assertEquals("http://cdn.example/media.mpg", watch.stream.url)
        dir.deleteRecursively().let { }
    }

    @Test fun `live watch refresh with the channel absent from the disk cache fetches the catalog at most once`() = runBlocking {
        val dir = tempDir(); val now = AtomicLong(50_000)
        val cache = StalkerCatalogFileCache(dir) { now.get() }
        val p = provider()
        // The disk cache holds a different channel; id 9 exists only in the
        // fake portal's live catalog.
        cache.write(p, StalkerCatalog(mapOf("1" to "News"), listOf(diskChannel("5"))))
        val portal = FakePortal()
        val repo = Repository(emptyList(), portal, cache)
        repo.probe(p)
        portal.queries.clear()
        val watch = repo.liveWatch(p, diskChannel("9"), refresh = true)
        assertEquals(1, portal.count("get_all_channels"))
        assertEquals(1, portal.count("create_link"))
        assertEquals("9", watch.channel?.id)
        assertEquals("http://cdn.example/media.mpg", watch.stream.url)
        dir.deleteRecursively().let { }
    }

    @Test fun `live watch refresh throws when the channel is gone from the portal`() = runBlocking {
        val dir = tempDir(); val now = AtomicLong(50_000)
        val cache = StalkerCatalogFileCache(dir) { now.get() }
        val p = provider()
        cache.write(p, StalkerCatalog(mapOf("1" to "News"), listOf(diskChannel("5"))))
        val portal = FakePortal()
        val repo = Repository(emptyList(), portal, cache)
        repo.probe(p)
        portal.queries.clear()
        try { repo.liveWatch(p, diskChannel("77"), refresh = true); fail("Vanished channel accepted") }
        catch (e: UserMessage) { assertTrue(e.message!!.contains("no longer in the portal")) }
        // Exactly one forced catalog fetch was tried before giving up.
        assertEquals(1, portal.count("get_all_channels"))
        assertEquals(0, portal.count("create_link"))
        dir.deleteRecursively().let { }
    }

    @Test fun `probe authenticates once and a second probe reuses the session`() = runBlocking {
        val portal = FakePortal()
        val client = client(portal)
        client.probe(provider())
        assertEquals(listOf("handshake", "get_profile"), portal.actions())
        client.probe(provider())
        assertEquals(listOf("handshake", "get_profile"), portal.actions())
    }

    @Test fun `epg info fallback is fetched once per provider and parsed per channel`() = runBlocking {
        val portal = FakePortal()
        portal.shortEpgMissing = true
        val client = client(portal)
        val p = provider()
        val a = client.guide(p, Channel("10", "A", "", command = "ffmpeg http://cdn.example/a.mpg"))
        val b = client.guide(p, Channel("20", "B", "", command = "ffmpeg http://cdn.example/b.mpg"))
        assertEquals(listOf("News A"), a.map { it.name })
        assertEquals(listOf("Show B"), b.map { it.name })
        assertEquals(2, portal.count("get_short_epg"))
        assertEquals(1, portal.count("get_epg_info"))
    }

    @Test fun `vod series detail pages are cached for the session`() = runBlocking {
        val portal = FakePortal()
        val repo = Repository(emptyList(), portal)
        val p = provider()
        val first = repo.vodSeriesDetailPage(p, "3", "*", "41", page = 1)
        val again = repo.vodSeriesDetailPage(p, "3", "*", "41", page = 1)
        assertEquals(first, again)
        assertEquals(1, portal.count("get_ordered_list"))
        val second = repo.vodSeriesDetailPage(p, "3", "*", "41", page = 2)
        assertEquals(listOf("ep-2"), second.rows.map { it.id })
        assertEquals(2, portal.count("get_ordered_list"))
    }
}
