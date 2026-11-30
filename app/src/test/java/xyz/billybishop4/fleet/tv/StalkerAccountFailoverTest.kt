package xyz.billybishop4.fleet.tv

import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Repository-level failover tests over a per-MAC in-memory portal:
 * behavior is keyed by the MAC in the Cookie header and handshakes are
 * counted per MAC. Repository runs StalkerClient on its real clock, so
 * handshake throttling and the re-auth pause cost a few real ~2 s waits
 * across this suite — the number of handshake-ful accounts per test is
 * kept small. Fixtures are synthetic; no portal is contacted.
 */
class StalkerAccountFailoverTest {
    private enum class Mode { HEALTHY, DENIED, AUTH_FAILED, RATE_LIMITED, NETWORK_DOWN }

    private class FakePortal : Http() {
        val modes = ConcurrentHashMap<String, Mode>()
        val handshakes = ConcurrentHashMap<String, Int>()
        val handshakeAttempts = ConcurrentHashMap<String, Int>()
        val createLinkCounts = ConcurrentHashMap<String, Int>()

        fun handshakes(mac: String) = handshakes[mac] ?: 0
        fun attempts(mac: String) = handshakeAttempts[mac] ?: 0
        fun createLinks(mac: String) = createLinkCounts[mac] ?: 0

        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            val mac = Regex("mac=([^;]+)").find(headers["Cookie"].orEmpty())?.groupValues?.get(1)
                ?.let { URLDecoder.decode(it, "UTF-8") } ?: error("No MAC cookie")
            val mode = modes[mac] ?: Mode.HEALTHY
            if (mode == Mode.NETWORK_DOWN) throw IOException("network down")
            val action = params["action"]
            if (action == "create_link") createLinkCounts.merge(mac, 1, Int::plus)
            if (action == "handshake") {
                handshakeAttempts.merge(mac, 1, Int::plus)
                if (mode == Mode.RATE_LIMITED) throw HttpFailure(429)
                handshakes.merge(mac, 1, Int::plus)
                return """{"js":{"token":"token-${handshakes[mac]}"}}"""
            }
            // Like the real portal's bare-text answers (HTTP 200, not JSON):
            // a denial is final, an authorization failure only heals via
            // the session's single re-authentication.
            if (mode == Mode.DENIED) return "Access denied."
            if (mode == Mode.AUTH_FAILED) return "Authorization failed."
            val body = when (action) {
                "get_profile" -> """{"id":42,"status":0}"""
                "get_genres" -> """[{"id":"1","title":"News"}]"""
                "get_all_channels" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"10","name":"Chan","cmd":"http://cdn.example/10.mpg","tv_genre_id":"1","number":"1"}]}"""
                "create_link" -> """{"cmd":"ffmpeg http://cdn.example/10.mpg"}"""
                "get_categories" -> """[{"id":"7","title":"Movies","alias":"movie"}]"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url
    }

    private class FailoverMemoryStore : ActiveAccountStore {
        var active: Map<String, String> = emptyMap()
        var usageMap: Map<String, AccountUsage> = emptyMap()
        override fun activeByHost(): Map<String, String> = active
        override fun setActiveByHost(value: Map<String, String>) { active = value }
        override fun usage(): Map<String, AccountUsage> = usageMap
        override fun setUsage(value: Map<String, AccountUsage>) { usageMap = value }
    }

    private fun account(id: String, mac: String, url: String = "http://portal.example/stalker_portal/c/") =
        Provider(id, id, url, mac = mac)

    private fun repository(portal: FakePortal, store: FailoverMemoryStore, providers: List<Provider>): Repository =
        Repository(emptyList(), http = portal, stalkerProviders = { providers }, accounts = StalkerAccounts(store))

    private val macA = "00:1A:79:00:00:01"
    private val macB = "00:1A:79:00:00:02"
    private val macC = "00:1A:79:00:00:03"
    private val macD = "00:1A:79:00:00:04"

    @Test fun `denied primary fails over to sibling which becomes active and sticks`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        val channels = repo.channels(a)
        assertEquals(listOf("10"), channels.map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["http://portal.example:80"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertTrue(store.usageMap["a"] == null)

        // A later call stays on the sibling: no new handshake anywhere
        // (the sibling's session is reused, the dead account untouched).
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(2L, store.usageMap["b"]?.count)
    }

    @Test fun `auth failure after reauth fails over to sibling`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        // The primary exhausted its single re-authentication first.
        assertEquals(2, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["http://portal.example:80"])
        assertEquals(1L, store.usageMap["b"]?.count)
    }

    @Test fun `failover tries the less used sibling before the most used`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        store.active = mapOf("http://portal.example:80" to "a")
        store.usageMap = mapOf("a" to AccountUsage(1, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(2, 100))
        val repo = repository(portal, store, listOf(a, b, c))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macC))
        // The most-used sibling was never attempted.
        assertEquals(0, portal.attempts(macB))
        assertEquals("c", store.active["http://portal.example:80"])
    }

    @Test fun `most used sibling serves as last resort when the less used also denies`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macC] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        store.active = mapOf("http://portal.example:80" to "a")
        store.usageMap = mapOf("a" to AccountUsage(1, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(2, 100))
        val repo = repository(portal, store, listOf(a, b, c))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macC))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["http://portal.example:80"])
    }

    @Test fun `all accounts denied surfaces the denial with one handshake per account`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macB] = Mode.DENIED
        portal.modes[macC] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        val repo = repository(portal, store, listOf(a, b, c))

        try { repo.channels(a); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(1, portal.handshakes(macC))
    }

    @Test fun `a denial outranks an authorization failure when every account fails`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        portal.modes[macB] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Failing portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(2, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
    }

    @Test fun `a different host profile is never attempted`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val other = account("d", macD, url = "http://other.example/stalker_portal/c/")
        val repo = repository(portal, store, listOf(a, b, other))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(0, portal.attempts(macD))
        assertEquals("b", store.active["http://portal.example:80"])
    }

    @Test fun `a 429 surfaces with no failover`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.RATE_LIMITED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Rate-limited portal accepted") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
        assertEquals(1, portal.attempts(macA))
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `a network failure surfaces with no failover`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.NETWORK_DOWN
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Down portal accepted") }
        catch (e: IOException) {
            assertTrue(e !is HttpFailure)
            assertEquals("network down", e.message)
        }
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `an operation that fails on every account changes no usage counts`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macB] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Denied portal accepted") } catch (_: UserMessage) { }
        assertTrue(store.usageMap.isEmpty())
    }

    @Test fun `the cold start pick sticks for the whole session even as its count passes a sibling`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        store.usageMap = mapOf("a" to AccountUsage(5, 100), "b" to AccountUsage(0, 0))
        val repo = repository(portal, store, listOf(a, b))
        repo.rotateAccountsForColdStart(listOf(a, b))
        assertEquals("b", store.active["http://portal.example:80"])

        // Seven serves take b's count (7) past a's (5); no mid-session re-pick happens.
        repeat(7) { assertEquals(listOf("10"), repo.channels(a).map { it.id }) }
        assertEquals(0, portal.attempts(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(7L, store.usageMap["b"]?.count)
        assertEquals(5L, store.usageMap["a"]?.count)
        assertEquals("b", store.active["http://portal.example:80"])
    }

    @Test fun `a single account host surfaces a denial directly with bare client handshake counts`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA)
        val repo = repository(portal, store, listOf(a))

        try { repo.channels(a); fail("Denied portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        // Same as the bare client: a denial is not an expiry, so exactly one handshake and no re-authentication.
        assertEquals(1, portal.handshakes(macA))
    }

    @Test fun `liveWatch fails over to the sibling and the dead account never sees create_link`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))
        val channel = Channel("10", "Chan", "", command = "http://cdn.example/10.mpg")

        val watch = repo.liveWatch(a, channel)
        assertEquals("b", watch.provider?.id)
        assertEquals("http://cdn.example/10.mpg", watch.stream.url)
        // The denied account failed at get_profile, before any create_link.
        assertEquals(0, portal.createLinks(macA))
        assertEquals(1, portal.createLinks(macB))
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["http://portal.example:80"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertTrue(store.usageMap["a"] == null)
    }

    @Test fun `vodCategories fails over to the sibling when the primary is denied`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        val categories = repo.vodCategories(a)
        assertEquals(listOf("7"), categories.map { it.id })
        assertEquals(listOf("Movies"), categories.map { it.title })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["http://portal.example:80"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertTrue(store.usageMap["a"] == null)
    }

    @Test fun `probe is not wrapped and never attempts a sibling or counts usage`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.probe(a); fail("Denied portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes(macA))
        // The sibling was never attempted: not even a handshake on its MAC.
        assertEquals(0, portal.attempts(macB))
        assertEquals(0, portal.handshakes(macB))
        assertTrue(store.usageMap.isEmpty())
        assertTrue(store.active.isEmpty())
    }
}
